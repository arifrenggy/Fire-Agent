package com.sandalwood.arifrenggy

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File
import org.json.JSONObject
import kotlin.concurrent.thread
import kotlinx.coroutines.launch

// Light, calm palette following the reference screenshots.
val Bg = Color(0xFFF7F7F5)
val CardWhite = Color(0xFFFFFFFF)
val Bubble = Color(0xFFECECEA)
val Ink = Color(0xFF171717)
val Dim = Color(0xFF6E6E6A)
val Line = Color(0xFFE3E3DF)
val Accent = Color(0xFF8A5A2B)
val DangerBg = Color(0xFFFFF3E2)

class MainActivity : ComponentActivity() {
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED)
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Ink, background = Bg, surface = CardWhite,
                onBackground = Ink, onSurface = Ink, onPrimary = Color.White)) {
                Surface(Modifier.fillMaxSize(), color = Bg) { App() }
            }
        }
    }
}

enum class Page(val label: String, val glyph: String) {
    Chat("Chat", "●"), Terminal("Terminal", "›_"), Settings("Pengaturan", "⚙")
}
enum class SettingsPage(val label: String) {
    Home("Pengaturan"), ProviderModel("Provider & Model"),
    AgentConfig("Agent & konfigurasi"),
    Files("File workspace"), AgentLog("Log agent"),
    ApprovalLog("Log persetujuan"),
    Engine("Mesin"), Permissions("Izin"), About("Tentang")
}

/** Fire Agent mark: flame with a terminal prompt, same vector as the
 *  launcher icon. Replaces the placeholder letter F. */
@Composable
fun FireLogo(size: androidx.compose.ui.unit.Dp) {
    Box(Modifier.size(size).clip(CircleShape).background(Ink)
        .semantics { contentDescription = "Logo Fire Agent" },
        contentAlignment = Alignment.Center) {
        Image(painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.size(size * 0.92f))
    }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    var loading by remember { mutableStateOf(true) }
    var loadingStatus by remember { mutableStateOf("Menyiapkan data…") }
    var page by remember { mutableStateOf(Page.Chat) }
    var settingsPage by remember { mutableStateOf(SettingsPage.Home) }
    var install by remember { mutableStateOf(Installer.restore(ctx)) }
    var engineReady by remember { mutableStateOf(Engine.engineReady(ctx)) }
    var showInstall by remember { mutableStateOf(false) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var sessions by remember {
        mutableStateOf(store.loadSessions().ifEmpty {
            // Always open on a real, saved session so the first message
            // has somewhere to persist.
            val first = ChatSession(System.currentTimeMillis().toString(), "Chat baru")
            mutableListOf(first).also { store.saveSessions(it) }
        })
    }
    var currentId by remember {
        mutableStateOf(sessions.firstOrNull { it.id == store.currentSessionId }?.id
            ?: sessions.firstOrNull()?.id)
    }
    LaunchedEffect(currentId) { currentId?.let { store.currentSessionId = it } }
    var search by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        Installer.listener = { install = it; engineReady = Engine.engineReady(ctx) }
        onDispose { Installer.listener = null }
    }
    LaunchedEffect(Unit) {
        // Preload and sync app data behind the loading screen, so the
        // first chat already sees saved sessions and Ubuntu already
        // holds the current config/session/cache files. Bounded: a
        // slow sync never traps the user on this screen — the
        // heartbeat monitor keeps retrying every 10 seconds.
        val startedAt = System.currentTimeMillis()
        loadingStatus = "Memuat obrolan tersimpan…"
        val loaded = kotlinx.coroutines.withContext(
            kotlinx.coroutines.Dispatchers.IO) { store.loadSessions() }
        if (loaded.isNotEmpty()) {
            sessions = loaded
            if (sessions.none { it.id == currentId })
                currentId = sessions.firstOrNull {
                    it.id == store.currentSessionId }?.id
                    ?: sessions.firstOrNull()?.id
        }
        var syncFailures: List<String> = emptyList()
        if (Engine.installed(ctx)) {
            loadingStatus = "Menyinkronkan pengaturan ke Ubuntu…"
            syncFailures = kotlinx.coroutines.withTimeoutOrNull(8000) {
                kotlinx.coroutines.withContext(
                    kotlinx.coroutines.Dispatchers.IO) {
                    Engine.syncAgentFiles(ctx)
                }
            } ?: listOf("sinkron melewati batas waktu")
        }
        loadingStatus = "Memeriksa mesin agent…"
        engineReady = kotlinx.coroutines.withContext(
            kotlinx.coroutines.Dispatchers.IO) { Engine.engineReady(ctx) }
        loadingStatus = when {
            syncFailures.isNotEmpty() ->
                "Sinkron belum lengkap, dicoba lagi otomatis…"
            engineReady -> "Mesin siap"
            else -> "Mesin perlu dipasang…"
        }
        // Keep the loading screen up briefly so the status is readable
        // and the transition does not flash.
        val elapsed = System.currentTimeMillis() - startedAt
        if (elapsed < 900) kotlinx.coroutines.delay(900 - elapsed)
        if (syncFailures.isNotEmpty()) kotlinx.coroutines.delay(600)
        loading = false
        if (!engineReady) {
            showInstall = true; Installer.start(ctx)
        } else AgentService.start(ctx)
    }
    if (loading) {
        Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
            FireLogo(72.dp)
            Spacer(Modifier.height(16.dp))
            Text("Fire Agent", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            CircularProgressIndicator(Modifier.size(22.dp), color = Dim, strokeWidth = 2.dp)
            Spacer(Modifier.height(12.dp))
            Text(loadingStatus, color = Dim, fontSize = 14.sp)
        }
        return
    }
    if (showInstall && (!install.done || install.error != null)) {
        InstallDialog(install,
            onCancel = { Installer.cancel() },
            onRetry = { Installer.start(ctx) },
            onClose = { showInstall = false })
    }
    // Approval is a global, non-dismissible dialog, not an inline card
    // inside ChatScreen: the inline card could sit below the keyboard
    // or on another page while the engine waits, so the user never
    // saw the app_settings approval request. This shows on any page.
    ChatRunState.approval?.let { (id, ap) ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Persetujuan diperlukan") },
            text = { Text(ap.command) },
            confirmButton = {
                Button(onClick = {
                    ChatRunState.lastDecidedApprovalId = ap.id
                    ChatRunState.approval = null
                    AgentService.clearApproval(ctx)
                    thread { Runtime.approve(ctx, id, ap.id, true) }
                }) { Text("Setujui") }
            },
            dismissButton = {
                OutlinedButton(onClick = {
                    ChatRunState.lastDecidedApprovalId = ap.id
                    ChatRunState.approval = null
                    AgentService.clearApproval(ctx)
                    thread { Runtime.approve(ctx, id, ap.id, false) }
                }) { Text("Tolak") }
            })
    }
    fun newChat() {
        // Already on an untouched draft: stay there instead of stacking
        // empty sessions that bury the real chats in the drawer.
        val current = sessions.firstOrNull { it.id == currentId }
        if (current != null && current.messages.isEmpty()) { page = Page.Chat; return }
        val s = ChatSession(System.currentTimeMillis().toString(), "Chat baru")
        sessions = Sessions.pruneEmpty(listOf(s) + sessions, s.id)
        currentId = s.id
        store.saveSessions(sessions); page = Page.Chat
    }
    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet(drawerContainerColor = Bg, modifier = Modifier.width(320.dp)) {
                Column(Modifier.fillMaxSize().padding(20.dp)) {
                    Text("Fire Agent", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(24.dp))
                    Text("HALAMAN", color = Dim, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    // Terminal lives only in the chat three-dot menu
                    // (Arif, 2026-12-23), not in the drawer.
                    Page.entries.filter { it != Page.Terminal }
                        .forEach { p ->
                            DrawerRow(p.glyph, p.label, page == p) {
                                page = p; scope.launch { drawer.close() }
                            }
                        }
                    Spacer(Modifier.height(20.dp))
                    Text("OBROLAN TERSIMPAN", color = Dim, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    val shown = sessions.filter { Sessions.matches(it, search) }
                    if (shown.isEmpty())
                        Text(if (search.isBlank()) "Belum ada obrolan tersimpan."
                            else "Tidak ada obrolan yang cocok dengan pencarian.",
                            color = Dim)
                    LazyColumn(Modifier.weight(1f)) {
                        items(shown, key = { it.id }) { s ->
                            DrawerRow("●", s.title, s.id == currentId,
                                subtitle = Sessions.snippet(s, search).ifBlank {
                                    if (s.messages.isEmpty()) "Belum ada pesan"
                                    else "${s.messages.size} pesan tersimpan" }) {
                                currentId = s.id; page = Page.Chat
                                scope.launch { drawer.close() }
                            }
                        }
                    }
                    val currentSession = sessions.firstOrNull { it.id == currentId }
                    TextButton(onClick = {
                        currentSession?.let { session ->
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/markdown"
                                putExtra(Intent.EXTRA_SUBJECT, session.title)
                                putExtra(Intent.EXTRA_TEXT,
                                    Sessions.exportMarkdown(session))
                            }
                            ctx.startActivity(Intent.createChooser(
                                send, "Ekspor obrolan"))
                        }
                    }, enabled = currentSession?.messages?.isNotEmpty() == true) {
                        Text("Ekspor obrolan ini (Markdown)")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircleButton("⚙", "Pengaturan") {
                            page = Page.Settings; settingsPage = SettingsPage.Home
                            scope.launch { drawer.close() }
                        }
                        Spacer(Modifier.width(10.dp))
                        OutlinedTextField(search, { search = it },
                            placeholder = { Text("Cari judul atau isi pesan") }, singleLine = true,
                            shape = RoundedCornerShape(28.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Line, unfocusedBorderColor = Line,
                                focusedContainerColor = Bubble, unfocusedContainerColor = Bubble),
                            modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(10.dp))
                        CircleButton("✎", "Obrolan baru") {
                            newChat(); scope.launch { drawer.close() }
                        }
                    }
                }
            }
        }) {
        BackHandler(enabled = page != Page.Chat) {
            if (page == Page.Settings && settingsPage != SettingsPage.Home)
                settingsPage = SettingsPage.Home
            else page = Page.Chat
        }
        Scaffold(containerColor = Bg) { pad ->
            Column(Modifier.fillMaxSize().padding(pad)) {
                when (page) {
                    Page.Chat -> ChatScreen(store, sessions, currentId, engineReady,
                        onMenu = { scope.launch { drawer.open() } },
                        onNewChat = { newChat() },
                        onOpenSettings = { page = Page.Settings; settingsPage = SettingsPage.ProviderModel },
                        onSessionsChanged = { sessions = store.loadSessions() },
                        onOpenTerminal = { page = Page.Terminal },
                        onOpenSettingsHome = { page = Page.Settings;
                            settingsPage = SettingsPage.Home },
                        onOpenAgentConfig = { page = Page.Settings
                            settingsPage = SettingsPage.AgentConfig },
                        onRenameSession = { id, title ->
                            sessions.firstOrNull { it.id == id }?.title = title
                            store.saveSessions(sessions)
                            sessions = store.loadSessions() },
                        onDeleteSession = { id ->
                            sessions = sessions.filter { it.id != id }
                                .toMutableList()
                            if (sessions.isEmpty()) {
                                val first = ChatSession(
                                    System.currentTimeMillis().toString(),
                                    "Chat baru")
                                sessions = mutableListOf(first)
                            }
                            currentId = sessions.first().id
                            store.saveSessions(sessions) })
                    Page.Terminal -> {
                        AppTopBar("Terminal", { scope.launch { drawer.open() } },
                            onBack = { page = Page.Chat })
                        if (Engine.installed(ctx)) TerminalScreen()
                        else EmptyState("Ubuntu belum terpasang.",
                            "Mesin dipasang otomatis dari popup saat aplikasi dibuka.")
                    }
                    Page.Settings -> SettingsScreen(store, settingsPage, engineReady,
                        onNavigate = { settingsPage = it },
                        onMenu = { scope.launch { drawer.open() } },
                        onBackToChat = { page = Page.Chat },
                        onReinstall = { showInstall = true; Installer.start(ctx) })
                }
            }
        }
    }
}

@Composable
fun CircleButton(glyph: String, label: String, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clip(CircleShape).background(Bubble)
        .clickable { onClick() }
        .semantics { contentDescription = label },
        contentAlignment = Alignment.Center) { Text(glyph, fontSize = 18.sp) }
}

@Composable
fun DrawerRow(glyph: String, label: String, selected: Boolean,
              subtitle: String = "", onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .background(if (selected) Bubble else Color.Transparent)
        .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(glyph, Modifier.width(34.dp), fontSize = 17.sp)
        Column {
            Text(label, fontSize = 17.sp, maxLines = 1)
            if (subtitle.isNotBlank())
                Text(subtitle, fontSize = 12.sp, color = Dim, maxLines = 1)
        }
    }
}

@Composable
fun AppTopBar(title: String, onMenu: () -> Unit,
              onBack: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) CircleButton("‹", "Kembali", onBack)
        else CircleButton("☰", "Menu", onMenu)
        Spacer(Modifier.weight(1f))
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.weight(1f))
        Spacer(Modifier.width(48.dp))
    }
}

@Composable
fun EmptyState(title: String, body: String) {
    Column(Modifier.fillMaxSize().padding(32.dp),
        Arrangement.Center, Alignment.CenterHorizontally) {
        Text(title, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text(body, color = Dim)
    }
}


/** Scrollable, selectable process log with a copy button. Shared by the
 *  machine install popup. */
@Composable
fun LogPanel(lines: List<String>, maxHeight: androidx.compose.ui.unit.Dp = 200.dp) {
    val ctx = LocalContext.current
    val scroll = rememberScrollState()
    LaunchedEffect(lines.size) { scroll.animateScrollTo(scroll.maxValue) }
    Column {
        Box(Modifier.fillMaxWidth().heightIn(max = maxHeight)
            .clip(RoundedCornerShape(16.dp)).background(Bubble)
            .verticalScroll(scroll).padding(14.dp)) {
            SelectionContainer {
                Text(if (lines.isEmpty()) "Log belum ada." else lines.joinToString("\n"),
                    color = Dim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            }
        }
        if (lines.isNotEmpty())
            TextButton(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("log", lines.joinToString("\n")))
            }) { Text("Salin log") }
    }
}

@Composable
fun InstallDialog(state: InstallState, onCancel: () -> Unit,
                  onRetry: () -> Unit, onClose: () -> Unit) {
    AlertDialog(onDismissRequest = { if (!state.running) onClose() },
        containerColor = CardWhite, shape = RoundedCornerShape(28.dp),
        title = { Text("Menyiapkan mesin", fontWeight = FontWeight.SemiBold) },
        text = {
            var showLog by remember { mutableStateOf(false) }
            Column {
                Text("Ubuntu diunduh sekitar 30 MB, lalu paket dasar dan " +
                    "mesin agent dipasang otomatis di HP ini, sekali saja.", color = Dim)
                Spacer(Modifier.height(16.dp))
                state.steps.forEach { step ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(when (step.state) {
                            "selesai" -> "✓"; "berjalan" -> "…"; "gagal" -> "✕"; else -> "○"
                        }, Modifier.width(30.dp), fontSize = 17.sp,
                            color = if (step.state == "gagal") Color(0xFFB3261E) else Ink)
                        Text(step.label, Modifier.weight(1f))
                        if (step.state == "berjalan")
                            CircularProgressIndicator(Modifier.size(16.dp),
                                color = Dim, strokeWidth = 2.dp)
                        if (step.state == "berjalan") {
                            if (state.percent in 0..100) Text("${state.percent}%", color = Dim)
                            else state.downloadText?.let { Text(it, color = Dim) }
                        }
                    }
                }
                if (state.running) {
                    Spacer(Modifier.height(10.dp))
                    val current = state.steps.firstOrNull { it.state == "berjalan" }
                    if (current != null)
                        Text("Sedang berjalan: ${current.label}", color = Dim, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    if (state.percent in 0..100 && state.steps.firstOrNull()?.state == "berjalan")
                        LinearProgressIndicator(progress = { state.percent / 100f },
                            modifier = Modifier.fillMaxWidth(), color = Ink, trackColor = Bubble)
                    else
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Ink, trackColor = Bubble)
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { showLog = !showLog }) {
                    Text(if (showLog) "Sembunyikan log" else "Lihat log")
                }
                if (showLog) LogPanel(state.log)
                state.error?.let {
                    Spacer(Modifier.height(12.dp))
                    Text(it, color = Color(0xFFB3261E))
                }
            }
        },
        confirmButton = {
            if (state.error != null && !state.running)
                Button(onClick = onRetry) { Text("Coba lagi") }
        },
        dismissButton = {
            if (state.running) TextButton(onClick = onCancel) { Text("Batal") }
            else TextButton(onClick = onClose) { Text("Tutup") }
        })
}

/**
 * The active chat run lives at app level, not inside ChatScreen
 * (audit high 4): leaving for Terminal/Pengaturan used to throw away
 * the working flag, the streaming text, and a pending approval card
 * the engine waits up to 10 minutes on, and allowed a second
 * concurrent run. One run at a time, visible again on return.
 */
object ChatRunState {
    var working by mutableStateOf(false)
    var streaming by mutableStateOf("")
    var notes by mutableStateOf<List<String>>(emptyList())
    var toolCalls by mutableStateOf<List<Runtime.ToolCall>>(emptyList())
    // Chronological text/tool segments of the active run, so tool
    // cards interleave with the agent's text instead of bunching
    // above or below it (Arif, 2026-12-23).
    var timeline by mutableStateOf<List<TimelineItem>>(emptyList())
    var approval by mutableStateOf<Pair<String, Runtime.Approval>?>(null)
    // Id the user just answered: the engine poll must not resurrect
    // that dialog in the gap before the engine unregisters it.
    @Volatile var lastDecidedApprovalId: String = ""
    var requestId by mutableStateOf("")
    var sessionId by mutableStateOf<String?>(null)
    var backgroundWorking by mutableStateOf(false)
    var backgroundSessionId by mutableStateOf<String?>(null)
}

/** One chronological segment of a run: agent text or a tool call. */
data class TimelineItem(val id: String, val text: String = "",
                        val tool: Runtime.ToolCall? = null)

/** One tool call as a collapsible row, closed by default (Arif,
 *  2026-12-23, Base44 reference): the header shows status, name, and
 *  a one-line summary; tapping opens Command/Argumen and Output
 *  boxes with copy buttons. Applies live and to saved sessions. */
@Composable
fun CollapsibleToolCallCard(call: Runtime.ToolCall) {
    var expanded by remember(call.id) { mutableStateOf(false) }
    val ctx = LocalContext.current
    fun copy(label: String, value: String) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(label, value))
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(CardWhite).padding(horizontal = 14.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable { expanded = !expanded }
                .semantics {
                    contentDescription = (if (expanded) "Tutup" else "Buka") +
                        " detail tool ${call.name}"
                }) {
            if (call.running) {
                CircularProgressIndicator(Modifier.size(14.dp), color = Accent,
                    strokeWidth = 2.dp)
            } else {
                Text(if (call.ok) "✓" else "✗", fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (call.ok) Color(0xFF2E7D32)
                        else Color(0xFFB3261E))
            }
            Spacer(Modifier.width(8.dp))
            Text("⚙ ${call.name}", fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold)
            if (call.summary.isNotBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(call.summary, fontSize = 12.sp, color = Dim,
                    fontFamily = FontFamily.Monospace, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
            } else Spacer(Modifier.weight(1f))
            if (!call.running && call.durationMs > 0) {
                Spacer(Modifier.width(8.dp))
                Text("${call.durationMs} ms", fontSize = 11.sp, color = Dim)
            }
            Spacer(Modifier.width(6.dp))
            Text(if (expanded) "▾" else "▸", fontSize = 14.sp, color = Dim)
        }
        AnimatedVisibility(expanded) {
            Column(Modifier.padding(bottom = 10.dp)) {
                if (call.summary.isNotBlank()) {
                    ToolDetailBox(
                        if (call.name == "terminal") "Command" else "Argumen",
                        call.summary) { copy("command", call.summary) }
                }
                when {
                    call.result.isNotBlank() -> {
                        Spacer(Modifier.height(8.dp))
                        ToolDetailBox("Output", call.result) {
                            copy("output", call.result)
                        }
                    }
                    call.running -> {
                        Spacer(Modifier.height(4.dp))
                        Text("Berjalan…", fontSize = 12.sp, color = Dim)
                    }
                }
            }
        }
    }
}

@Composable
fun ToolDetailBox(label: String, value: String, onCopy: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 12.sp, color = Dim,
            modifier = Modifier.weight(1f))
        TextButton(onClick = onCopy,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
            Text("⧉ Salin", fontSize = 12.sp)
        }
    }
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .background(Bubble).padding(horizontal = 12.dp, vertical = 10.dp)) {
        SelectionContainer {
            Text(value, fontSize = 12.sp, lineHeight = 17.sp,
                fontFamily = FontFamily.Monospace, color = Ink)
        }
    }
}

/** Persisted tool-call record: one collapsible row per call. */
@Composable
fun ToolCallsCard(text: String) {
    val calls = remember(text) { Runtime.parseToolCalls(text) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        calls.forEach { CollapsibleToolCallCard(it) }
    }
}

/** One live tool call while the agent works: same collapsible row. */
@Composable
fun LiveToolCallCard(call: Runtime.ToolCall) = CollapsibleToolCallCard(call)

@Composable
fun ColumnScope.ChatScreen(store: Store, sessions: List<ChatSession>, currentId: String?,
               engineReady: Boolean, onMenu: () -> Unit, onNewChat: () -> Unit,
               onOpenSettings: () -> Unit, onSessionsChanged: () -> Unit,
               onOpenTerminal: () -> Unit = {}, onOpenSettingsHome: () -> Unit = {},
               onOpenAgentConfig: () -> Unit = {},
               onRenameSession: (String, String) -> Unit = { _, _ -> },
               onDeleteSession: (String) -> Unit = {}) {
    val ctx = LocalContext.current
    var input by remember { mutableStateOf("") }
    var working by ChatRunState::working
    var streaming by ChatRunState::streaming
    var notes by ChatRunState::notes
    var toolCalls by ChatRunState::toolCalls
    var timeline by ChatRunState::timeline
    var approval by ChatRunState::approval
    var requestId by ChatRunState::requestId
    val current = sessions.firstOrNull { it.id == currentId }
    val listState = rememberLazyListState()
    LaunchedEffect(current?.messages?.size, streaming, timeline.size) {
        val count = (current?.messages?.size ?: 0) + timeline.size
        if (count > 0) listState.animateScrollToItem(count - 1)
    }
    fun send() {
        val session = current ?: return
        val text = input.trim()
        if (text.isEmpty() || working || ChatRunState.backgroundWorking) return
        val background = store.backgroundMode
        input = ""; notes = emptyList(); toolCalls = emptyList(); streaming = ""
        timeline = emptyList()
        // Persist by session id against a fresh read, so this run can
        // never overwrite sessions created while it is working.
        val history = store.appendMessage(session.id, ChatMessage("user", text))
        onSessionsChanged()
        if (background) {
            ChatRunState.backgroundWorking = true
            ChatRunState.backgroundSessionId = session.id
            notes = listOf("Tugas latar belakang berjalan; " +
                "kamu bisa pindah halaman, kabar datang saat selesai.")
        } else {
            working = true
            ChatRunState.sessionId = session.id
        }
        val rid = java.util.UUID.randomUUID().toString()
        requestId = rid
        thread {
            val answer = StringBuilder()
            val collectedTools = mutableListOf<Runtime.ToolCall>()
            val segments = mutableListOf<TimelineItem>()
            var segmentSeq = 0
            var segmentsPersisted = false
            fun publishSegments() { timeline = segments.toList() }
            // Persist in chronological order: text segments become
            // agent messages, tool segments tool messages, so a
            // reopened session interleaves exactly like the live run.
            fun persistSegments(): Boolean {
                if (segmentsPersisted) return segments.any {
                    it.tool == null && it.text.isNotBlank() }
                segmentsPersisted = true
                var wroteText = false
                for (segment in segments) {
                    val tool = segment.tool
                    if (tool != null) store.appendMessage(session.id,
                        ChatMessage("tool",
                            Runtime.formatToolCalls(listOf(tool))))
                    else if (segment.text.isNotBlank()) {
                        wroteText = true
                        store.appendMessage(session.id,
                            ChatMessage("agent", segment.text))
                    }
                }
                return wroteText
            }
            try {
                AgentService.start(ctx)
                val result = Runtime.chat(ctx, store, history, rid,
                    sessionId = session.id,
                    onDelta = { delta ->
                        answer.append(delta)
                        val last = segments.lastOrNull()
                        if (last != null && last.tool == null)
                            segments[segments.lastIndex] =
                                last.copy(text = last.text + delta)
                        else segments += TimelineItem(
                            "text-${segmentSeq++}", text = delta)
                        publishSegments()
                        if (!background) streaming = answer.toString() },
                    onNote = { note -> notes = (notes + note).takeLast(6) },
                    onApproval = { id, ap ->
                        requestId = id; approval = id to ap
                        notes = (notes + "Menunggu persetujuanmu: ${ap.command}")
                            .takeLast(6)
                        AgentService.notifyApproval(ctx, ap.id, ap.command)
                    },
                    onSettingsChange = { key, value ->
                        val applied = runCatching {
                            store.applyAgentSetting(key, value)
                        }.getOrElse { "Pengaturan ditolak aplikasi: ${it.message}" }
                        notes = (notes + applied).takeLast(6)
                        thread { Runtime.reloadConfig(ctx) }
                    },
                    onNotify = { title, text ->
                        AgentService.notifyAgent(ctx, title, text)
                        notes = (notes + "Notifikasi: $title — $text")
                            .takeLast(6)
                    },
                    onTool = { call ->
                        val existing = collectedTools.indexOfFirst {
                            it.id == call.id }
                        if (existing >= 0) {
                            val old = collectedTools[existing]
                            collectedTools[existing] = old.copy(
                                running = call.running, ok = call.ok,
                                result = call.result,
                                durationMs = call.durationMs)
                        } else collectedTools += call
                        toolCalls = collectedTools.toList()
                        val merged = collectedTools.first { it.id == call.id }
                        val at = segments.indexOfFirst {
                            it.tool?.id == call.id }
                        if (at >= 0) segments[at] =
                            segments[at].copy(tool = merged)
                        else segments += TimelineItem(
                            "tool-${call.id}", tool = merged)
                        publishSegments()
                    })
                val finalText = when {
                    answer.isNotBlank() -> answer.toString()
                    result.isFailure -> "Gagal: ${result.exceptionOrNull()?.message}"
                    else -> "Agent selesai tanpa jawaban tertulis."
                }
                if (!persistSegments())
                    store.appendMessage(session.id,
                        ChatMessage("agent", finalText))
                AgentService.notifyDone(ctx, finalText)
            } catch (e: Exception) {
                runCatching {
                    if (!persistSegments())
                        store.appendMessage(session.id,
                            ChatMessage("agent", "Gagal: ${e.message}"))
                }
            } finally {
                // The send button always comes back, whatever happened.
                // Any approval notification left is stale once the run
                // ends, decided or not.
                AgentService.clearApproval(ctx)
                streaming = ""; working = false; approval = null
                ChatRunState.sessionId = null
                ChatRunState.backgroundWorking = false
                ChatRunState.backgroundSessionId = null
                onSessionsChanged()
                // Persisted segments now live in the session itself.
                toolCalls = emptyList(); timeline = emptyList()
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        CircleButton("☰", "Menu", onMenu)
        Spacer(Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            FireLogo(40.dp)
            Text("Fire Agent", fontSize = 13.sp, color = Dim)
            Text((if (HeartbeatState.healthy) "● " else "○ ") +
                "Mesin ${HeartbeatState.status}",
                fontSize = 11.sp,
                color = if (HeartbeatState.healthy) Color(0xFF2E7D32) else Dim)
        }
        Spacer(Modifier.weight(1f))
        var menuOpen by remember { mutableStateOf(false) }
        var sessionSettingsOpen by remember { mutableStateOf(false) }
        Box {
            CircleButton("⋯", "Menu obrolan") { menuOpen = true }
            DropdownMenu(expanded = menuOpen,
                onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(text = { Text("Pengaturan sesi") },
                    onClick = { menuOpen = false; sessionSettingsOpen = true })
                DropdownMenuItem(text = { Text("Terminal") },
                    onClick = { menuOpen = false; onOpenTerminal() })
                DropdownMenuItem(text = { Text("Pengaturan") },
                    onClick = { menuOpen = false; onOpenSettingsHome() })
                DropdownMenuItem(text = { Text("Obrolan baru") },
                    onClick = { menuOpen = false; onNewChat() })
                DropdownMenuItem(text = { Text("Ekspor obrolan") },
                    enabled = current?.messages?.isNotEmpty() == true,
                    onClick = {
                        menuOpen = false
                        current?.let { session ->
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/markdown"
                                putExtra(Intent.EXTRA_SUBJECT, session.title)
                                putExtra(Intent.EXTRA_TEXT,
                                    Sessions.exportMarkdown(session))
                            }
                            ctx.startActivity(Intent.createChooser(
                                send, "Ekspor obrolan"))
                        }
                    })
                DropdownMenuItem(
                    text = { Text("Hapus obrolan", color = Color(0xFFB3261E)) },
                    enabled = current != null && !working,
                    onClick = {
                        menuOpen = false
                        current?.let { onDeleteSession(it.id) }
                    })
            }
        }
        if (sessionSettingsOpen && current != null) {
            SessionSettingsSheet(store, current,
                onDismiss = { sessionSettingsOpen = false },
                onRename = { onRenameSession(current.id, it) },
                onOpenWorkspace = { sessionSettingsOpen = false
                    onOpenAgentConfig() },
                onOpenProfile = { sessionSettingsOpen = false
                    onOpenSettings() })
        }
    }
    if (current == null) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Contoh tampilan", color = Dim, fontSize = 12.sp)
            Row(Modifier.fillMaxWidth(), Arrangement.End) {
                Box(Modifier.fillMaxWidth(0.82f).clip(RoundedCornerShape(24.dp))
                    .background(Bubble).padding(horizontal = 18.dp, vertical = 13.dp)) {
                    Text("Buatkan catatan hasil kerja hari ini.", fontSize = 16.sp)
                }
            }
            Text("Siap. Saya kerjakan di Ubuntu dan kabari saat selesai.",
                fontSize = 16.sp, lineHeight = 24.sp)
            Text(if (engineReady) "Ketuk tombol obrolan baru untuk mulai."
                 else "Mesin sedang disiapkan lewat popup install.",
                color = Dim, fontSize = 13.sp)
        }
    } else {
        LazyColumn(state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth()
                .padding(horizontal = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(vertical = 12.dp)) {
            if (current.messages.isEmpty() && !working) item {
                Text("Obrolan baru. Tulis pesan di bawah untuk mulai; " +
                    "obrolan sebelumnya ada di menu ☰, bagian Obrolan tersimpan.",
                    color = Dim, fontSize = 14.sp, lineHeight = 20.sp)
            }
            itemsIndexed(current.messages,
                key = { index, m -> "${current.id}-$index-${m.time}" }) { _, m ->
                if (m.role == "tool") {
                    if (store.showToolCalls) ToolCallsCard(m.text)
                } else if (m.role == "user") {
                    Row(Modifier.fillMaxWidth(), Arrangement.End) {
                        Box(Modifier.fillMaxWidth(0.82f)
                            .clip(RoundedCornerShape(24.dp)).background(Bubble)
                            .padding(horizontal = 18.dp, vertical = 13.dp)) {
                            Text(m.text, fontSize = 16.sp, lineHeight = 23.sp)
                        }
                    }
                } else {
                    AgentMessage(m.text)
                }
            }
            if (ChatRunState.sessionId == current.id ||
                    ChatRunState.backgroundSessionId == current.id) {
                items(timeline, key = { it.id }) { segment ->
                    val tool = segment.tool
                    if (tool != null) {
                        if (store.showToolCalls) LiveToolCallCard(tool)
                    } else if (segment.text.isNotBlank()) {
                        MarkdownText(segment.text)
                    }
                }
            }
            if (working && timeline.isEmpty() &&
                    ChatRunState.sessionId == current.id) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = Dim, strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Agent bekerja…", color = Dim)
                }
            }
            items(if (ChatRunState.sessionId == current.id &&
                    store.showToolCalls &&
                    (!store.foldFinishedTurns || working ||
                        ChatRunState.backgroundWorking)) notes
                else emptyList()) { note -> Text(note, color = Dim, fontSize = 13.sp) }
        }
    }
    var chatModel by remember { mutableStateOf(store.model) }
    var chatProvider by remember { mutableStateOf(store.provider) }
    LaunchedEffect(Unit) { chatModel = store.model; chatProvider = store.provider }
    if (!engineReady || chatModel.isBlank()) {
        TextButton(onClick = onOpenSettings,
            modifier = Modifier.padding(horizontal = 12.dp)) {
            Text(if (!engineReady) "Mesin belum siap · lihat Pengaturan"
                 else "Pilih provider dan model dulu di Pengaturan", color = Accent)
        }
    } else {
        val label = Provider.entries.firstOrNull { it.id == chatProvider }?.label ?: chatProvider
        Text("Model: $chatModel · $label", color = Dim, fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 22.dp))
    }
    if (ChatRunState.backgroundWorking) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp),
            verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(14.dp), color = Dim,
                strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text("Tugas latar belakang berjalan", color = Dim, fontSize = 12.sp,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { thread { Runtime.stop(ctx, requestId) } }) {
                Text("Berhenti") }
        }
    }
    Row(Modifier.fillMaxWidth().padding(14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(input, { input = it },
            placeholder = { Text("Kirim pesan") },
            shape = RoundedCornerShape(30.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Line, unfocusedBorderColor = Line,
                focusedContainerColor = Bubble, unfocusedContainerColor = Bubble),
            modifier = Modifier.weight(1f))
        Spacer(Modifier.width(10.dp))
        if (working) {
            CircleButton("■", "Berhenti") {
                thread { Runtime.stop(ctx, requestId) }
            }
        } else {
            Box(Modifier.size(52.dp).clip(CircleShape)
                .background(if (input.isBlank()) Bubble else Ink)
                .clickable(enabled = input.isNotBlank() && current != null) { send() }
                .semantics { contentDescription = "Kirim" },
                contentAlignment = Alignment.Center) {
                Text("↑", fontSize = 22.sp,
                    color = if (input.isBlank()) Dim else Color.White)
            }
        }
    }
}

/** Hermes-style session settings sheet: title, workspace, profile,
 *  and display toggles that really control the chat notes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionSettingsSheet(store: Store, session: ChatSession,
                         onDismiss: () -> Unit, onRename: (String) -> Unit,
                         onOpenWorkspace: () -> Unit,
                         onOpenProfile: () -> Unit) {
    var title by remember(session.id) { mutableStateOf(session.title) }
    var showTools by remember { mutableStateOf(store.showToolCalls) }
    var fold by remember { mutableStateOf(store.foldFinishedTurns) }
    val providerLabel = Provider.entries
        .firstOrNull { it.id == store.provider }?.label ?: store.provider
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Bg) {
        Column(Modifier.padding(horizontal = 16.dp)
            .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Pengaturan sesi", fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.CenterHorizontally))
            SettingsCard {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                    Text("Judul", color = Dim, fontSize = 13.sp)
                    OutlinedTextField(title, { title = it },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = {
                        if (title.isNotBlank()) onRename(title.trim())
                    }) { Text("Simpan judul") }
                }
                HorizontalDivider(color = Line,
                    modifier = Modifier.padding(start = 58.dp))
                SettingsRow("⌂", "Workspace", store.workingDirectory) {
                    onOpenWorkspace() }
                HorizontalDivider(color = Line,
                    modifier = Modifier.padding(start = 58.dp))
                SettingsRow("◉", "Profil",
                    providerLabel + " · " +
                        store.model.ifBlank { "model belum dipilih" }) {
                    onOpenProfile() }
            }
            Text("Tampilkan di obrolan ini", color = Dim, fontSize = 13.sp,
                modifier = Modifier.padding(start = 8.dp))
            SettingsCard {
                Row(Modifier.fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Tool calls", fontSize = 16.sp)
                        Text("Kartu tool yang benar-benar dipakai agent, terlihat di chat dan tersimpan di sesi.",
                            color = Dim, fontSize = 13.sp)
                    }
                    Switch(checked = showTools, onCheckedChange = {
                        showTools = it; store.showToolCalls = it })
                }
                HorizontalDivider(color = Line,
                    modifier = Modifier.padding(start = 58.dp))
                Row(Modifier.fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Lipat giliran selesai", fontSize = 16.sp)
                        Text("Catatan kecil disembunyikan sesudah agent menjawab; kartu tool tetap terlihat.",
                            color = Dim, fontSize = 13.sp)
                    }
                    Switch(checked = fold, onCheckedChange = {
                        fold = it; store.foldFinishedTurns = it })
                }
            }
        }
    }
}

@Composable
fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = CardWhite),
        shape = RoundedCornerShape(26.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp)) {
        Column(content = content)
    }
}

@Composable
fun SettingsRow(glyph: String, label: String, value: String = "", onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth()
        .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
        .padding(horizontal = 20.dp, vertical = 17.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(glyph, Modifier.width(38.dp), fontSize = 18.sp)
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 16.sp)
            if (value.isNotBlank()) Text(value, color = Dim, fontSize = 13.sp)
        }
        if (onClick != null) Text("›", color = Dim, fontSize = 22.sp)
    }
}

@Composable
fun ColumnScope.SettingsScreen(store: Store, page: SettingsPage, engineReady: Boolean,
                   onNavigate: (SettingsPage) -> Unit, onMenu: () -> Unit,
                   onBackToChat: () -> Unit = {},
                   onReinstall: () -> Unit) {
    val ctx = LocalContext.current
    if (page == SettingsPage.Home) {
        AppTopBar("Pengaturan", onMenu, onBack = onBackToChat)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.fillMaxWidth().padding(vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                FireLogo(76.dp)
                Spacer(Modifier.height(10.dp))
                Text("Fire Agent", fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold)
                Text((Provider.entries.firstOrNull { it.id == store.provider }
                    ?.label ?: store.provider) + " · " +
                    store.model.ifBlank { "model belum dipilih" },
                    color = Dim, fontSize = 13.sp)
            }
            SettingsCard {
                SettingsRow("◉", "Nama", "Fire Agent")
                HorizontalDivider(color = Line,
                    modifier = Modifier.padding(start = 58.dp))
                SettingsRow("▦", "Model",
                    store.model.ifBlank { "belum dipilih" }) {
                    onNavigate(SettingsPage.ProviderModel) }
                HorizontalDivider(color = Line,
                    modifier = Modifier.padding(start = 58.dp))
                SettingsRow("⚿", "Providers",
                    Provider.entries.firstOrNull { it.id == store.provider }
                        ?.label ?: store.provider) {
                    onNavigate(SettingsPage.ProviderModel) }
            }
            Text("Integrasi", color = Dim, fontSize = 13.sp,
                modifier = Modifier.padding(start = 24.dp, top = 10.dp))
            SettingsCard {
                SettingsRow(if (HeartbeatState.healthy) "●" else "○", "Mesin agent",
                    when {
                        HeartbeatState.healthy ->
                            "Jalan · heartbeat aktif · versi ${HeartbeatState.version}"
                        engineReady -> "Terpasang · ${HeartbeatState.status}"
                        else -> "Belum terpasang lengkap"
                    })
            }
            SettingsCard {
                val providerLabel = Provider.entries
                    .firstOrNull { it.id == store.provider }?.label ?: store.provider
                SettingsRow("⚿", "Provider & Model",
                    providerLabel + " · " + store.model.ifBlank { "model belum dipilih" }) {
                    onNavigate(SettingsPage.ProviderModel) }
            }
            SettingsCard {
                SettingsRow("✦", "Agent & konfigurasi",
                    "Mode, timeout, cache, izin perintah, plugin, config") {
                    onNavigate(SettingsPage.AgentConfig) }
            }
            Text("Kerja", color = Dim, fontSize = 13.sp,
                modifier = Modifier.padding(start = 24.dp, top = 10.dp))
            SettingsCard {
                SettingsRow("▤", "File workspace",
                    "Lihat file hasil kerja agent di /root/workspace") {
                    onNavigate(SettingsPage.Files) }
                HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                SettingsRow("≣", "Log agent",
                    "Catatan mesin di /root/.fire-agent/agent.log") {
                    onNavigate(SettingsPage.AgentLog) }
                HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                SettingsRow("✓", "Log persetujuan",
                    "Diminta, disetujui, ditolak, waktu habis") {
                    onNavigate(SettingsPage.ApprovalLog) }
            }
            Text("Agent", color = Dim, fontSize = 13.sp,
                modifier = Modifier.padding(start = 24.dp, top = 10.dp))
            SettingsCard {
                SettingsRow("▣", "Mesin", "Ubuntu, status, pasang ulang") {
                    onNavigate(SettingsPage.Engine) }
                HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                SettingsRow("✋", "Izin", "Penyimpanan, baterai, notifikasi") {
                    onNavigate(SettingsPage.Permissions) }
            }
            SettingsCard {
                SettingsRow("ⓘ", "Tentang", "Versi dan lisensi") {
                    onNavigate(SettingsPage.About) }
            }
            Spacer(Modifier.height(20.dp))
        }
        return
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        CircleButton("‹", "Kembali") { onNavigate(SettingsPage.Home) }
        Spacer(Modifier.weight(1f))
        Text(page.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.weight(1f)); Spacer(Modifier.width(48.dp))
    }
    if (page == SettingsPage.Files) {
        Box(Modifier.weight(1f)) { WorkspaceExplorer() }; return
    }
    if (page == SettingsPage.AgentLog) {
        Box(Modifier.weight(1f)) { AgentLogScreen() }; return
    }
    if (page == SettingsPage.ApprovalLog) {
        Box(Modifier.weight(1f)) {
            AgentLogScreen("approvals.log", "Log persetujuan",
                "Setiap kartu persetujuan dicatat di sini: diminta, " +
                    "disetujui, ditolak, atau waktu habis. Secret disembunyikan.")
        }
        return
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
        .padding(bottom = 24.dp)) {
        when (page) {
            SettingsPage.ProviderModel -> ProviderModelSettings(store)
            SettingsPage.AgentConfig -> AgentConfigSettings(store)
            SettingsPage.Files, SettingsPage.AgentLog,
            SettingsPage.ApprovalLog -> Unit
            SettingsPage.Engine -> {
                SettingsCard {
                    SettingsRow(if (HeartbeatState.healthy) "●" else "○", "Status mesin",
                        when {
                            HeartbeatState.healthy ->
                                "Jalan · versi ${HeartbeatState.version} · " +
                                "hidup ${HeartbeatState.uptimeSeconds / 60} menit · " +
                                "${HeartbeatState.activeRuns} tugas aktif"
                            engineReady -> HeartbeatState.status
                            else -> "Belum lengkap"
                        })
                    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                    SettingsRow("♥", "Heartbeat",
                        "Diperiksa tiap 10 detik; restart otomatis bila crash" +
                        if (HeartbeatState.restarts > 0)
                            " · ${HeartbeatState.restarts} kali restart sesi ini" else "")
                    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                    SettingsRow("▣", "Ubuntu",
                        if (Engine.installed(ctx)) "Terpasang, terpisah dari RailHost"
                        else "Belum terpasang")
                    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                    SettingsRow("↻", "Pasang / periksa ulang mesin",
                        "Popup install berjalan otomatis") { onReinstall() }
                }
                Text("Satu proses mesin di latar belakang. Provider dan " +
                    "model diatur native di halaman Provider & Model; " +
                    "tidak ada gateway terpisah yang dipasang atau dijalankan.",
                    color = Dim, modifier = Modifier.padding(20.dp))
            }
            SettingsPage.Permissions -> {
                SettingsCard {
                    SettingsRow("▤", "Penyimpanan HP",
                        "Agent membaca dan menulis di /root/phone") {
                        if (Build.VERSION.SDK_INT >= 30)
                            ctx.startActivity(Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:${ctx.packageName}")))
                    }
                    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                    SettingsRow("▭", "Pengecualian baterai",
                        "Supaya tugas latar belakang tidak cepat dihentikan") {
                        ctx.startActivity(Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${ctx.packageName}")))
                    }
                    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                    SettingsRow("♪", "Notifikasi", "Kabar saat agent selesai") {
                        ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
                    }
                }
                Text("Android tetap bisa menghentikan kerja latar belakang. " +
                    "Force Stop menghentikan semuanya sampai aplikasi dibuka lagi.",
                    color = Dim, modifier = Modifier.padding(20.dp))
            }
            SettingsPage.About -> {
                SettingsCard {
                    SettingsRow("◉", "Fire Agent", "Versi ${BuildConfig.VERSION_NAME}")
                    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                    SettingsRow("⚖", "Lisensi",
                        "GPL-3.0. Mesin agent berdasarkan jalur inti Hermes " +
                        "(MIT, Nous Research) dengan modul gateway dari logika 9Router " +
                        "(MIT, decolua). Atribusi lengkap di repo.")
                }
            }
            SettingsPage.Home -> Unit
        }
    }
}


/**
 * Agent & konfigurasi: everything the in-app agent asked for, in one
 * place. Saving rewrites /root/.fire-agent/config.yaml and reloads the
 * engine with SIGUSR1, no restart. The agent reads these settings with
 * its app_settings tool and may change them only through the signed
 * approval card; API keys are never shown to it.
 */
@Composable
fun AgentConfigSettings(store: Store) {
    val ctx = LocalContext.current
    var background by remember { mutableStateOf(store.backgroundMode) }
    var workdir by remember { mutableStateOf(store.workingDirectory) }
    var toolTimeout by remember { mutableStateOf(store.toolTimeoutSeconds.toString()) }
    var approvalTimeout by remember {
        mutableStateOf(store.approvalTimeoutSeconds.toString()) }
    var providerTimeout by remember {
        mutableStateOf(store.providerTimeoutSeconds.toString()) }
    var maxSteps by remember { mutableStateOf(store.maxSteps.toString()) }
    var cache by remember { mutableStateOf(store.cacheEnabled) }
    var autoMemory by remember { mutableStateOf(store.autoMemory) }
    var cacheTtl by remember { mutableStateOf(store.cacheTtlSeconds.toString()) }
    var allow by remember { mutableStateOf(store.allowCommands) }
    var deny by remember { mutableStateOf(store.denyCommands) }
    var pluginHashes by remember { mutableStateOf(store.pluginAllowHashes) }
    var domains by remember { mutableStateOf(store.allowedDomains) }
    var phoneInfo by remember { mutableStateOf("Status HP: memeriksa…") }
    var scheduleInfo by remember { mutableStateOf("Jadwal: memeriksa…") }
    var memoryInfo by remember { mutableStateOf("Memory: memeriksa…") }
    var hermesInfo by remember { mutableStateOf("Proses/skill/todo: memeriksa…") }
    var status by remember { mutableStateOf("") }
    var plugins by remember { mutableStateOf<List<String>>(emptyList()) }
    var catalog by remember {
        mutableStateOf<List<Runtime.CatalogPlugin>>(emptyList()) }
    var catalogInfo by remember {
        mutableStateOf("Katalog plugin: memeriksa…") }
    var androidUiInfo by remember {
        mutableStateOf("Layar HP: memeriksa…") }
    var cacheInfo by remember { mutableStateOf("Cache: memeriksa…") }
    val scope = rememberCoroutineScope()
    fun readCacheInfo(): String {
        val file = File(Engine.rootfs(ctx), "root/.fire-agent/cache.json")
        if (!file.exists()) return "Cache: belum ada file cache.json"
        val count = runCatching {
            JSONObject(file.readText()).length() }.getOrDefault(0)
        return "Cache: $count jawaban tersimpan · " +
            "${file.length() / 1024} KB di cache.json"
    }
    fun readPlugins(): List<String> {
        val dir = File(Engine.rootfs(ctx), "root/.fire-agent/plugins")
        return (dir.listFiles()?.filter {
            it.isFile && (it.name.endsWith(".py") || it.name.endsWith(".sh"))
        }?.map { it.name }?.sorted()) ?: emptyList()
    }
    LaunchedEffect(Unit) {
        val loaded = kotlinx.coroutines.withContext(
            kotlinx.coroutines.Dispatchers.IO) {
            Engine.syncAgentFiles(ctx)
            val home = File(Engine.rootfs(ctx), "root/.fire-agent")
            val schedules = runCatching {
                org.json.JSONArray(
                    File(home, "schedules.json").readText())
            }.getOrNull()
            val scheduleText = if (schedules == null ||
                schedules.length() == 0) "Jadwal: belum ada. Agent " +
                "membuatnya lewat tool schedule sesudah persetujuanmu."
            else "Jadwal: " + (0 until schedules.length()).joinToString(
                "; ") { i ->
                val s = schedules.optJSONObject(i)
                val whenText = if (s != null && !s.isNull("dailyTime"))
                    "tiap hari ${s.optString("dailyTime")}"
                else "tiap ${s?.optInt("intervalMinutes")} menit"
                "${s?.optString("title")} ($whenText" +
                    (if (s?.optBoolean("enabled") == true) "" else ", mati") +
                    ")"
            }
            val memory = runCatching {
                JSONObject(File(home, "memory.json").readText())
            }.getOrNull()
            val memoryText = if (memory == null) "Memory: belum ada."
            else "Memory: tugas \"" +
                memory.optString("currentTask").ifBlank { "-" } +
                "\", langkah \"" +
                memory.optString("step").ifBlank { "-" } + "\", " +
                (memory.optJSONArray("notes")?.length() ?: 0) + " catatan."
            Triple(readPlugins() to readCacheInfo(),
                PhoneStatus.summary(ctx), scheduleText to memoryText)
        }
        plugins = loaded.first.first; cacheInfo = loaded.first.second
        phoneInfo = loaded.second
        scheduleInfo = loaded.third.first; memoryInfo = loaded.third.second
        hermesInfo = kotlinx.coroutines.withContext(
            kotlinx.coroutines.Dispatchers.IO) {
            val home = File(Engine.rootfs(ctx), "root/.fire-agent")
            val processes = runCatching {
                org.json.JSONArray(File(home, "processes.json").readText())
            }.getOrNull()
            val running = if (processes == null) 0 else
                (0 until processes.length()).count {
                    processes.optJSONObject(it)
                        ?.optString("status") == "jalan" }
            val skills = File(home, "skills").listFiles()
                ?.count { it.isDirectory && !it.name.startsWith(".") } ?: 0
            val todos = runCatching {
                org.json.JSONArray(File(home, "todo.json").readText())
            }.getOrNull()
            val openTodos = if (todos == null) 0 else
                (0 until todos.length()).count {
                    todos.optJSONObject(it)?.optString("status") != "done" }
            "Proses latar jalan: $running · skill tersimpan: $skills · " +
                "todo terbuka: $openTodos. Agent mengelolanya lewat " +
                "tool process, skill, dan todo."
        }
        androidUiInfo = if (AndroidUiBridge.enabledInSettings(ctx))
            "Layanan aksesibilitas Fire Agent UI menyala. Agent bisa " +
                "screenshot, membaca isi layar, mengetuk, dan mengetik " +
                "hanya sesudah kartu persetujuanmu untuk tiap aksi."
        else "Layanan aksesibilitas Fire Agent UI belum menyala. " +
            "Nyalakan sendiri di Pengaturan Android > Aksesibilitas " +
            "supaya agent bisa melihat/mengoperasikan layar sesudah " +
            "persetujuanmu."
        val catalogResult = kotlinx.coroutines.withContext(
            kotlinx.coroutines.Dispatchers.IO) { Runtime.pluginCatalog(ctx) }
        catalogResult.onSuccess {
            catalog = it
            catalogInfo = "Katalog plugin bawaan (${it.size} plugin). " +
                "Pasang/hapus dari sini, atau minta agent lewat tool " +
                "plugin_catalog (meminta persetujuanmu). Menjalankan " +
                "plugin tetap meminta persetujuan."
        }.onFailure {
            catalogInfo = "Katalog plugin belum terbaca: ${it.message}. " +
                "Pastikan mesin jalan, lalu buka halaman ini lagi."
        }
    }
    fun field(label: String, value: String, onChange: (String) -> Unit,
              singleLine: Boolean = true, hint: String = ""): @Composable () -> Unit = {
        OutlinedTextField(value, onChange, label = { Text(label) },
            placeholder = { if (hint.isNotBlank()) Text(hint) },
            singleLine = singleLine,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp))
    }
    SettingsCard {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Mode latar belakang", fontSize = 16.sp)
                Text("Tugas jalan di latar belakang; kamu bisa pindah " +
                    "halaman dan dikabari saat selesai. Mati = mode chat.",
                    color = Dim, fontSize = 13.sp)
            }
            Switch(background, { background = it })
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Cache jawaban model", fontSize = 16.sp)
                Text("Pertanyaan dan model yang sama dijawab dari cache " +
                    "lokal, hemat data. Jawaban dengan tool tidak di-cache.",
                    color = Dim, fontSize = 13.sp)
            }
            Switch(cache, { cache = it })
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Memory otomatis", fontSize = 16.sp)
                Text("Sesudah tiap obrolan selesai, mesin menyimpan " +
                    "fakta penting ke MEMORY.md, USER.md, dan tugas " +
                    "berjalan di latar belakang. Giliran sepele " +
                    "dilewati; secret tidak pernah disimpan.",
                    color = Dim, fontSize = 13.sp)
            }
            Switch(autoMemory, { autoMemory = it })
        }
    }
    SettingsCard {
        Spacer(Modifier.height(10.dp))
        field("Folder kerja", workdir, { workdir = it },
            hint = "/root/workspace")()
        field("Timeout perintah (detik)", toolTimeout, { toolTimeout = it })()
        field("Timeout persetujuan (detik)", approvalTimeout,
            { approvalTimeout = it })()
        field("Timeout provider (detik)", providerTimeout,
            { providerTimeout = it })()
        field("Batas langkah agent", maxSteps, { maxSteps = it })()
        field("Umur cache (detik)", cacheTtl, { cacheTtl = it })()
        Spacer(Modifier.height(10.dp))
    }
    SettingsCard {
        Spacer(Modifier.height(10.dp))
        Text("Izin perintah granular", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp))
        Text("Satu pola regex per baris. Daftar larangan selalu menang " +
            "dan perintahnya tidak dijalankan. Daftar izin melewati kartu " +
            "persetujuan hanya untuk perintah yang kamu tulis di sini.",
            color = Dim, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        field("Daftar larangan (deny)", deny, { deny = it },
            singleLine = false, hint = "contoh: ^rm\\s")()
        field("Daftar izin (allow)", allow, { allow = it },
            singleLine = false, hint = "contoh: ^git status$")()
        field("SHA-256 plugin yang boleh jalan tanpa persetujuan",
            pluginHashes, { pluginHashes = it }, singleLine = false)()
        Text("Domain jaringan permanen", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        Text("Satu domain per baris, contoh github.com atau " +
            "*.openrouter.ai. Perintah unduh/unggah curl, wget, git, " +
            "dan pip yang semua alamatnya ke domain ini jalan tanpa " +
            "kartu persetujuan tiap kali. Domain lain tetap meminta " +
            "persetujuan.", color = Dim, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        field("Domain yang diizinkan permanen", domains,
            { domains = it }, singleLine = false,
            hint = "contoh: github.com")()
        Spacer(Modifier.height(10.dp))
    }
    SettingsCard {
        SettingsRow("▦", "Status HP", phoneInfo)
        HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
        SettingsRow("◷", "Jadwal berulang", scheduleInfo)
        HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
        SettingsRow("✎", "Memory lintas sesi", memoryInfo)
        HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
        SettingsRow("⚙", "Proses, skill, todo", hermesInfo)
    }
    SettingsCard {
        SettingsRow("▤", "Config agent",
            "/root/.fire-agent/config.yaml dan config.json")
        HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
        SettingsRow("◷", "Sesi tersimpan",
            "/root/.fire-agent/session/<id>.json")
        HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
        SettingsRow("✦", "Plugin",
            if (plugins.isEmpty())
                "Belum ada. Taruh .py/.sh di /root/.fire-agent/plugins"
            else plugins.joinToString(", "))
        HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
        SettingsRow("⚿", "Akses agent ke pengaturan",
            "Agent membaca semua pengaturan dan mengubahnya hanya " +
                "sesudah kartu persetujuanmu. API key tidak pernah dibuka.")
    }
    SettingsCard {
        Spacer(Modifier.height(10.dp))
        Text("Katalog plugin", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp))
        Text(catalogInfo, color = Dim, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        catalog.forEach { item ->
            Row(Modifier.fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${item.name} · ${item.file}",
                        fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text(item.description + when {
                        item.installed && item.matchesCatalog ->
                            " Terpasang."
                        item.installed ->
                            " File ada dengan isi berbeda dari katalog."
                        else -> " Belum terpasang."
                    }, color = Dim, fontSize = 13.sp)
                }
                Spacer(Modifier.width(10.dp))
                if (item.installed && item.matchesCatalog) {
                    OutlinedButton(onClick = {
                        status = "Menghapus plugin katalog ${item.name}…"
                        scope.launch {
                            val result = kotlinx.coroutines.withContext(
                                kotlinx.coroutines.Dispatchers.IO) {
                                Runtime.pluginCatalogChange(
                                    ctx, "remove", item.name)
                            }
                            result.onSuccess { status = it }
                                .onFailure {
                                    status = "Gagal: ${it.message}" }
                            kotlinx.coroutines.withContext(
                                kotlinx.coroutines.Dispatchers.IO) {
                                Runtime.pluginCatalog(ctx)
                            }.onSuccess { catalog = it }
                            plugins = readPlugins()
                        }
                    }) { Text("Hapus") }
                } else if (!item.installed) {
                    OutlinedButton(onClick = {
                        status = "Memasang plugin katalog ${item.name}…"
                        scope.launch {
                            val result = kotlinx.coroutines.withContext(
                                kotlinx.coroutines.Dispatchers.IO) {
                                Runtime.pluginCatalogChange(
                                    ctx, "install", item.name)
                            }
                            result.onSuccess { status = it }
                                .onFailure {
                                    status = "Gagal: ${it.message}" }
                            kotlinx.coroutines.withContext(
                                kotlinx.coroutines.Dispatchers.IO) {
                                Runtime.pluginCatalog(ctx)
                            }.onSuccess { catalog = it }
                            plugins = readPlugins()
                        }
                    }) { Text("Pasang") }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
    SettingsCard {
        Spacer(Modifier.height(10.dp))
        Text("Layar HP (screenshot & otomasi UI)",
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp))
        Text(androidUiInfo, color = Dim, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        Text("Screenshot tersimpan di /root/workspace/screenshots. " +
            "Kolom password tidak dibaca dan tidak diketik agent.",
            color = Dim, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                AndroidUiBridge.openAccessibilitySettings(ctx)
                status = "Pengaturan Android dibuka. Cari Aksesibilitas " +
                    "> Fire Agent UI, lalu nyalakan. Kembali ke sini " +
                    "untuk melihat statusnya."
            }) { Text("Buka Aksesibilitas") }
            OutlinedButton(onClick = {
                status = "Mengambil screenshot uji…"
                scope.launch {
                    val result = kotlinx.coroutines.withContext(
                        kotlinx.coroutines.Dispatchers.IO) {
                        AndroidUiBridge.execute(
                            ctx, "screenshot", JSONObject())
                    }
                    status = result
                    androidUiInfo = if (
                        AndroidUiBridge.enabledInSettings(ctx))
                        "Layanan aksesibilitas Fire Agent UI menyala."
                    else "Layanan aksesibilitas Fire Agent UI belum menyala."
                }
            }) { Text("Uji screenshot") }
        }
        Spacer(Modifier.height(10.dp))
    }
    SettingsCard {
        Spacer(Modifier.height(10.dp))
        Text("Uji fitur", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp))
        Text("Plugin contoh halo.py dan waktu.sh terpasang sekali dan " +
            "tetap meminta persetujuanmu sebelum jalan. Mode latar " +
            "belakang: nyalakan, kirim tugas di Chat, lalu pindah " +
            "halaman; kabar datang saat selesai. Ubah pengaturan: " +
            "salin perintah uji, tempel di Chat, lalu setujui kartu " +
            "persetujuannya.",
            color = Dim, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                status = "Memasang ulang plugin contoh…"
                scope.launch {
                    val result = kotlinx.coroutines.withContext(
                        kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            val home = File(Engine.rootfs(ctx),
                                "root/.fire-agent")
                            Engine.installExamplePlugins(home, force = true)
                        }
                    }
                    result.onSuccess {
                        plugins = it
                        status = "Plugin contoh terpasang: " +
                            it.joinToString(", ") +
                            ". Minta agent menjalankan plugin_halo."
                    }.onFailure {
                        status = "Plugin contoh gagal dipasang: ${it.message}"
                    }
                }
            }) { Text("Pasang contoh plugin") }
            OutlinedButton(onClick = {
                val next = !background
                background = next
                store.backgroundMode = next
                status = if (next)
                    "Mode latar belakang nyala untuk tes. Kirim tugas " +
                        "di Chat, lalu pindah halaman."
                else "Mode latar belakang mati; kembali ke mode chat."
                thread { Runtime.reloadConfig(ctx) }
            }) { Text(if (background) "Matikan mode latar" else "Tes mode latar") }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                status = "Memuat ulang plugin…"
                scope.launch {
                    val result = kotlinx.coroutines.withContext(
                        kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            Engine.syncAgentFiles(ctx)
                            val failures = Runtime.reloadConfig(ctx)
                            readPlugins() to failures
                        }
                    }
                    result.onSuccess { (names, failures) ->
                        plugins = names
                        status = if (failures.isEmpty())
                            "Plugin dimuat ulang tanpa restart: " +
                                if (names.isEmpty()) "belum ada plugin."
                                else names.joinToString(", ") + "."
                        else "Plugin terbaca (${names.joinToString(", ")}), " +
                            "tetapi reload mesin gagal: " +
                            failures.joinToString("; ")
                    }.onFailure {
                        status = "Muat ulang plugin gagal: ${it.message}"
                    }
                }
            }) { Text("Muat ulang plugin") }
            OutlinedButton(onClick = {
                scope.launch {
                    val result = kotlinx.coroutines.withContext(
                        kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            val file = File(Engine.rootfs(ctx),
                                "root/.fire-agent/cache.json")
                            file.parentFile?.mkdirs()
                            file.writeText("{}\n")
                            readCacheInfo()
                        }
                    }
                    result.onSuccess {
                        cacheInfo = it
                        status = "Cache jawaban dibersihkan."
                    }.onFailure {
                        status = "Cache gagal dibersihkan: ${it.message}"
                    }
                }
            }) { Text("Bersihkan cache") }
        }
        Text(cacheInfo, color = Dim, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        OutlinedButton(onClick = {
            val perintah = "Uji tiga fitur ini satu per satu dan " +
                "laporkan buktinya: (1) jalankan tool plugin_halo " +
                "dengan input {\"nama\":\"Arif\"}; (2) jalankan tool " +
                "plugin_waktu; (3) lewat tool app_settings ubah " +
                "cacheTtlSeconds menjadi 3600, lalu baca lagi " +
                "pengaturannya untuk membuktikan nilainya."
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(
                "Perintah uji Fire Agent", perintah))
            status = "Perintah uji tersalin. Tempel di Chat dan " +
                "setujui kartu persetujuannya."
        }, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
            Text("Salin perintah uji untuk agent")
        }
        OutlinedButton(onClick = {
            status = "Meminta mesin membuat persetujuan uji…"
            scope.launch {
                val result = kotlinx.coroutines.withContext(
                    kotlinx.coroutines.Dispatchers.IO) {
                    Runtime.testApproval(ctx)
                }
                status = if (result.isSuccess)
                    "Persetujuan uji dibuat. Dialog persetujuan harus " +
                        "muncul di tengah layar; pilih Setujui atau Tolak."
                else "Uji persetujuan gagal: " +
                    "${result.exceptionOrNull()?.message}"
            }
        }, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
            Text("Uji kartu persetujuan")
        }
        OutlinedButton(onClick = {
            status = "Menguji tool file & terminal di mesin…"
            scope.launch {
                val result = kotlinx.coroutines.withContext(
                    kotlinx.coroutines.Dispatchers.IO) {
                    Runtime.testTools(ctx)
                }
                status = result.getOrElse {
                    "Uji tool gagal: ${it.message}"
                }
            }
        }, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
            Text("Uji tool file & terminal")
        }
        Spacer(Modifier.height(6.dp))
    }
    if (status.isNotBlank())
        Text(status, color = Dim,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
    Button(onClick = {
        status = runCatching {
            store.backgroundMode = background
            store.workingDirectory =
                AgentSettings.validate("workingDirectory", workdir)
            store.toolTimeoutSeconds =
                AgentSettings.validate("toolTimeoutSeconds", toolTimeout).toInt()
            store.approvalTimeoutSeconds = AgentSettings.validate(
                "approvalTimeoutSeconds", approvalTimeout).toInt()
            store.providerTimeoutSeconds = AgentSettings.validate(
                "providerTimeoutSeconds", providerTimeout).toInt()
            store.maxSteps =
                AgentSettings.validate("maxSteps", maxSteps).toInt()
            store.cacheEnabled = cache
            store.autoMemory = autoMemory
            store.cacheTtlSeconds =
                AgentSettings.validate("cacheTtlSeconds", cacheTtl).toInt()
            store.allowCommands =
                AgentSettings.validate("allowCommands", allow)
            store.denyCommands =
                AgentSettings.validate("denyCommands", deny)
            store.pluginAllowHashes =
                AgentSettings.validate("pluginAllowHashes", pluginHashes)
            store.allowedDomains =
                AgentSettings.validate("allowedDomains", domains)
            // Report the real sync result instead of claiming the
            // config was written when the write may have failed.
            thread {
                val failures = Runtime.reloadConfig(ctx)
                status = if (failures.isEmpty())
                    "Tersimpan. config.yaml ditulis ulang dan mesin " +
                        "memuatnya tanpa restart (SIGUSR1)."
                else
                    "Tersimpan di aplikasi, tetapi sinkron ke Ubuntu " +
                        "gagal: " + failures.joinToString("; ") +
                        ". Dicoba lagi otomatis tiap 10 detik."
            }
            "Menyimpan dan menyinkronkan ke Ubuntu…"
        }.getOrElse { "Tidak tersimpan: ${it.message}" }
    }, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
        Text("Simpan konfigurasi")
    }
}

/**
 * Provider and model on one page, status loaded automatically: opening
 * the page (or switching provider, or saving a key) checks the
 * connection and reads the model list without a separate test/read
 * button. Tapping a provider or a model saves it at once. The
 * provider/model behaviour is imitated natively; no separate gateway
 * process is installed or started.
 */
@Composable
fun ProviderModelSettings(store: Store) {
    val ctx = LocalContext.current
    var selected by remember { mutableStateOf(store.provider) }
    var keyText by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(store.model) }
    var fallbackProvider by remember { mutableStateOf(store.fallbackProvider) }
    var fallbackModel by remember { mutableStateOf(store.fallbackModel) }
    var models by remember { mutableStateOf<List<String>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    val provider = Provider.entries.firstOrNull { it.id == selected } ?: Provider.Groq

    fun autoLoad(providerId: String) {
        val p = Provider.entries.firstOrNull { it.id == providerId } ?: return
        if (!p.needsKey) {
            models = emptyList(); loading = false
            status = p.hint
            return
        }
        if (!store.hasKey(p.id)) {
            models = emptyList(); loading = false
            status = "Belum ada API key ${p.label}. Tempel lalu simpan; " +
                "status dan daftar model dimuat otomatis."
            return
        }
        loading = true
        status = "Memuat status ${p.label}…"
        thread {
            val r = Runtime.fetchModels(ctx, p.id, store.apiKey(p.id))
            // A slow answer for a provider the user already left must
            // not overwrite the current provider's status.
            if (selected == p.id) {
                models = r.getOrDefault(emptyList())
                status = r.fold(
                    { "Tersambung ke ${p.label}. ${it.size} model terbaca; ketuk untuk memilih." },
                    { "Gagal tersambung ke ${p.label}: ${it.message}" })
                loading = false
            }
        }
    }

    LaunchedEffect(selected) { autoLoad(selected) }
    Text("Provider", fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
    SettingsCard {
        Provider.entries.forEachIndexed { i, p ->
            if (i > 0) HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
            SettingsRow(if (selected == p.id) "●" else "○", p.label,
                when {
                    !p.needsKey -> "Login lewat Terminal"
                    store.hasKey(p.id) -> "API key tersimpan terenkripsi"
                    else -> "Belum ada API key"
                }) {
                if (selected != p.id) {
                    selected = p.id; keyText = ""; query = ""
                    // Tapping a provider saves it at once; a model from
                    // the old provider must not ride along.
                    if (store.provider != p.id) { store.provider = p.id; model = ""; store.model = "" }
                }
            }
        }
    }
    Text(provider.hint, color = Dim,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
    if (provider.needsKey) {
        OutlinedTextField(keyText, { keyText = it },
            label = { Text("API key ${provider.label}") },
            placeholder = { Text(if (store.hasKey(provider.id)) "Sudah tersimpan, tempel untuk mengganti" else "Tempel API key") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                if (keyText.isNotBlank()) store.setApiKey(provider.id, keyText)
                store.provider = provider.id; keyText = ""
                autoLoad(provider.id)
            }) { Text("Simpan API key") }
            Spacer(Modifier.width(10.dp))
            OutlinedButton(onClick = { autoLoad(provider.id) }) {
                Text("Muat ulang status")
            }
            if (loading) {
                Spacer(Modifier.width(12.dp))
                CircularProgressIndicator(Modifier.size(18.dp), color = Dim, strokeWidth = 2.dp)
            }
        }
    }
    if (status.isNotBlank())
        Text(status, color = Dim, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))

    if (provider.needsKey) {
        Text("Model ${provider.label}", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
        OutlinedTextField(model, { model = it },
            label = { Text("Model terpilih") },
            placeholder = { Text("Ketuk model di bawah, atau ketik nama persisnya") },
            singleLine = true, shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Button(onClick = {
                store.provider = provider.id; store.model = model.trim()
                store.fallbackProvider = fallbackProvider
                store.fallbackModel = fallbackModel.trim()
                status = "Model disimpan: ${model.trim()} · ${provider.label}. " +
                    "Langsung dipakai di Chat."
            }) { Text("Simpan model") }
        }
        if (models.isNotEmpty()) {
            OutlinedTextField(query, { query = it },
                label = { Text("Cari model") }, singleLine = true,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
            val shown = models.filter { query.isBlank() || it.contains(query, true) }
            Text("${shown.size} dari ${models.size} model" +
                if (shown.size > 60) ", menampilkan 60 pertama" else "",
                color = Dim, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
            SettingsCard {
                shown.take(60).forEachIndexed { i, m ->
                    if (i > 0) HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                    SettingsRow(if (m == model) "●" else "○", m) {
                        model = m
                        store.provider = provider.id; store.model = m
                        status = "Model dipilih dan tersimpan: $m · ${provider.label}. " +
                            "Langsung dipakai di Chat."
                    }
                }
            }
        }
        Text("Cadangan bila provider utama kena batas", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
        SettingsCard {
            SettingsRow(if (fallbackProvider.isEmpty()) "●" else "○", "Tanpa cadangan") {
                fallbackProvider = ""; fallbackModel = ""
                store.fallbackProvider = ""; store.fallbackModel = ""
                status = "Cadangan dimatikan dan tersimpan."
            }
            Provider.entries.filter { it.needsKey }.forEach { p ->
                HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                SettingsRow(if (fallbackProvider == p.id) "●" else "○", p.label) {
                    fallbackProvider = p.id; store.fallbackProvider = p.id
                    status = "Provider cadangan ${p.label} tersimpan. " +
                        "Isi model cadangan lalu ketuk Simpan model."
                }
            }
        }
        if (fallbackProvider.isNotEmpty())
            OutlinedTextField(fallbackModel, { fallbackModel = it },
                label = { Text("Model cadangan") }, singleLine = true,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
    }

    Text("API key disimpan terenkripsi dengan Android Keystore dan hanya " +
        "diberikan ke mesin lokal saat chat berjalan.",
        color = Dim, fontSize = 13.sp, modifier = Modifier.padding(20.dp))
}

@Composable
fun TerminalScreen() {
    val ctx = LocalContext.current
    AndroidView(factory = { TerminalHost.attach(ctx) }, modifier = Modifier.fillMaxSize())
}
/** One shared PTY session for the whole app. Reopening the Terminal page
 *  attaches a fresh view to the same Ubuntu session instead of leaking a
 *  new PRoot process on every visit. */
class TerminalHost private constructor(private val ctx: Context) :
        TerminalViewClient, TerminalSessionClient {
    companion object {
        @Volatile private var instance: TerminalHost? = null
        @Volatile private var sessionDead = false
        fun attach(context: Context): TerminalView {
            val app = context.applicationContext
            var host = instance
            if (host == null || sessionDead) {
                host = TerminalHost(app); instance = host; sessionDead = false
            }
            val view = TerminalView(app, null)
            view.setTerminalViewClient(host)
            view.setTextSize(24)
            view.setBackgroundColor(0xFF141414.toInt())
            view.attachSession(host.session)
            view.isFocusable = true; view.isFocusableInTouchMode = true
            host.view = view
            view.post {
                view.requestFocus()
                (app.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
            }
            return view
        }
    }
    @Volatile var view: TerminalView? = null
    val session: TerminalSession
    init {
        Engine.prepareRootfs(ctx)
        val proot = File(Engine.nativeDir(ctx), "libproot.so").absolutePath
        val root = Engine.rootfs(ctx).absolutePath
        val shell = if (File(root, "usr/bin/fish").exists()) "/usr/bin/fish" else "/bin/bash"
        val binds = mutableListOf("-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${File(ctx.filesDir, "tmp").absolutePath}:/tmp")
        val phone = Environment.getExternalStorageDirectory()
        if (phone.canRead()) { binds += listOf("-b", "${phone.absolutePath}:/root/phone") }
        val argv = (listOf(proot, "--link2symlink", "--kill-on-exit", "-r", root, "-0") +
            binds + listOf("-w", "/root/workspace", shell, "-l")).toTypedArray()
        val store = Store(ctx)
        Engine.syncAgentFiles(ctx)
        val env = arrayOf(
            "PROOT_LOADER=${File(Engine.nativeDir(ctx), "libproot-loader.so").absolutePath}",
            "PROOT_TMP_DIR=${Engine.prootTmpDir(ctx).absolutePath}",
            "HOME=/root", "USER=root", "LOGNAME=root", "HOSTNAME=sandalwood",
            "TERM=xterm-256color", "COLORTERM=truecolor", "TMPDIR=/tmp",
            "FIRE_AGENT_VERSION=${Engine.ENGINE_VERSION}",
            "FIRE_AGENT_MODE=${if (store.backgroundMode) "background" else "chat"}",
            "FIRE_AGENT_WORKSPACE=${store.workingDirectory}",
            "FIRE_AGENT_CONFIG=/root/.fire-agent/config.yaml",
            "FIRE_AGENT_SESSION_DIR=/root/.fire-agent/session",
            "FIRE_AGENT_PLUGINS_DIR=/root/.fire-agent/plugins",
            "FIRE_AGENT_LOG=/root/.fire-agent/agent.log",
            "FIRE_AGENT_TOOL_TIMEOUT=${store.toolTimeoutSeconds}",
            "FIRE_AGENT_APPROVAL_TIMEOUT=${store.approvalTimeoutSeconds}",
            "FIRE_AGENT_PROVIDER_TIMEOUT=${store.providerTimeoutSeconds}",
            "FIRE_AGENT_MAX_STEPS=${store.maxSteps}",
            "FIRE_AGENT_CACHE_ENABLED=${store.cacheEnabled}",
            "FIRE_AGENT_CACHE_TTL=${store.cacheTtlSeconds}",
            "PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        session = TerminalSession(proot, ctx.filesDir.absolutePath, argv, env, 2000, this)
    }
    override fun onScale(scale: Float) = scale
    override fun onSingleTapUp(e: MotionEvent?) {
        val v = view ?: return
        v.requestFocus()
        (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
    }
    override fun shouldBackButtonBeMappedToEscape() = false
    override fun shouldEnforceCharBasedInput() = true
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(copyMode: Boolean) {}
    override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?) = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false
    override fun onLongPress(event: MotionEvent?) = false
    override fun readControlKey() = false
    override fun readAltKey() = false
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?) = false
    override fun onEmulatorSet() {}
    override fun onTextChanged(changedSession: TerminalSession?) { view?.onScreenUpdated() }
    override fun onTitleChanged(changedSession: TerminalSession?) {}
    override fun onSessionFinished(finishedSession: TerminalSession?) {
        // The Ubuntu shell died; the next visit starts a fresh session.
        sessionDead = true
    }
    override fun onCopyTextToClipboard(session: TerminalSession?, text: String?) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("terminal", text))
    }
    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val text = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()
        if (!text.isNullOrEmpty()) session?.write(text)
    }
    override fun onBell(session: TerminalSession?) {}
    override fun onColorsChanged(session: TerminalSession?) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int? = null
    override fun logError(tag: String?, message: String?) {}
    override fun logWarn(tag: String?, message: String?) {}
    override fun logInfo(tag: String?, message: String?) {}
    override fun logDebug(tag: String?, message: String?) {}
    override fun logVerbose(tag: String?, message: String?) {}
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
    override fun logStackTrace(tag: String?, e: Exception?) {}
}

