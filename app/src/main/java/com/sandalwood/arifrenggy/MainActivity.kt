package com.sandalwood.arifrenggy

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Identitas Fire Agent: kertas hangat, bara oranye, tinta cokelat
// hitam. Bukan kartu putih + aksen biru generik. Kontras Dim dan
// Accent >=4,5:1 di Bg/Bubble/CardWhite (dihitung WCAG).
val Bg = Color(0xFFFAF6F0)
val CardWhite = Color(0xFFFFFCF7)
val Bubble = Color(0xFFF0E7DA)
val Ink = Color(0xFF1C1917)
val Dim = Color(0xFF555550)
val Line = Color(0xFFE4D8C8)
val Accent = Color(0xFFB34718)
val DangerBg = Color(0xFFFFF0E0)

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
    Home("Pengaturan"), ProviderModel("Provider"),
    AgentConfig("Agent & konfigurasi"),
    Files("File workspace"), Logs("Log"),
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
        mutableStateOf(store.updateSessions { loaded ->
            // Always open on a real, saved session so the first message
            // has somewhere to persist.
            if (loaded.isEmpty()) mutableListOf(ChatSession(
                System.currentTimeMillis().toString(), "Chat baru"))
            else loaded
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
    fun newChat() {
        // Already on an untouched draft: stay there instead of stacking
        // empty sessions that bury the real chats in the drawer.
        val current = sessions.firstOrNull { it.id == currentId }
        if (current != null && current.messages.isEmpty()) { page = Page.Chat; return }
        val s = ChatSession(System.currentTimeMillis().toString(), "Chat baru")
        sessions = store.updateSessions { loaded ->
            Sessions.pruneEmpty(listOf(s) + loaded, s.id) }
        currentId = s.id
        page = Page.Chat
    }
    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet(drawerContainerColor = Bg, modifier = Modifier.width(320.dp)) {
                Column(Modifier.fillMaxSize().padding(20.dp)) {
                    Text("Fire Agent", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(24.dp))
                    Text("Halaman", color = Dim, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Obrolan tersimpan", color = Dim, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            newChat(); scope.launch { drawer.close() }
                        }) { Text("＋ Obrolan baru") }
                    }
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(search, { search = it },
                            placeholder = { Text("Cari judul atau isi pesan") }, singleLine = true,
                            shape = RoundedCornerShape(28.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Line, unfocusedBorderColor = Line,
                                focusedContainerColor = Bubble, unfocusedContainerColor = Bubble),
                            modifier = Modifier.weight(1f))
                    }
                }
            }
        }) {
        BackHandler(enabled = page != Page.Chat) {
            if (page == Page.Settings && settingsPage != SettingsPage.Home)
                settingsPage = SettingsPage.Home
            else page = Page.Chat
        }
        Box(Modifier.fillMaxSize()) {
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
                            sessions = store.updateSessions { loaded ->
                                loaded.firstOrNull { it.id == id }?.title = title
                                loaded } },
                        onDeleteSession = { id ->
                            sessions = store.updateSessions { loaded ->
                                val kept = loaded.filter { it.id != id }
                                    .toMutableList()
                                if (kept.isEmpty()) kept += ChatSession(
                                    System.currentTimeMillis().toString(),
                                    "Chat baru")
                                kept }
                            currentId = sessions.first().id })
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
        // Compact approval pop-up, global so a request is never missed
        // on Terminal/Settings, but not a modal dialog: the page behind
        // it stays readable and scrollable. In Chat it sits above the
        // model picker and composer.
        var approvalError by remember { mutableStateOf("") }
        var approvalSending by remember { mutableStateOf(false) }
        ChatRunState.approval?.let { (id, ap) ->
            val screenHeightDp =
                androidx.compose.ui.platform.LocalConfiguration.current
                    .screenHeightDp
            ApprovalPopup(
                approvalId = ap.id,
                command = ap.command,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(horizontal = 14.dp,
                        vertical = if (page == Page.Chat)
                            minOf(132, screenHeightDp / 4).dp else 24.dp),
                error = approvalError,
                sending = approvalSending,
                onDecide = { decision, reason ->
                    approvalSending = true; approvalError = ""
                    thread {
                        val result = Runtime.approve(ctx, id, ap.id, decision, reason)
                        scope.launch {
                            approvalSending = false
                            if (result.isSuccess) {
                                ChatRunState.lastDecidedApprovalId = ap.id
                                ChatRunState.approval = null
                                AgentService.clearApproval(ctx)
                            } else {
                                // U2: popup tetap tampil dengan pesan
                                // dan pilihan yang sama untuk coba lagi.
                                approvalError = "Keputusan gagal terkirim: " +
                                    (result.exceptionOrNull()?.message
                                        ?: "mesin tidak menjawab") +
                                    ". Coba lagi."
                            }
                        }
                    }
                })
        }
        }
    }
}

/** Small approval pop-up: one-or-two-line summary, Setujui/Tolak, and
 *  Detail for the full command or app_settings change. The signed
 *  decision path, queue, and timeout are unchanged. */
@Composable
fun ApprovalPopup(approvalId: String, command: String,
                  modifier: Modifier = Modifier,
                  error: String = "", sending: Boolean = false,
                  onDecide: (ApprovalDecision, String) -> Unit) {
    var detail by remember(approvalId) { mutableStateOf(false) }
    var tellOpen by remember(approvalId) { mutableStateOf(false) }
    var tellReason by remember(approvalId) { mutableStateOf("") }
    Card(modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = DangerBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)) {
        Column(Modifier.padding(14.dp)) {
            Box(Modifier.fillMaxWidth().height(3.dp)
                .clip(RoundedCornerShape(2.dp)).background(Accent))
            Spacer(Modifier.height(10.dp))
            Text("Agent minta izin", fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp)
            Spacer(Modifier.height(4.dp))
            Text(approvalSummary(command), color = Ink, fontSize = 13.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                fontFamily = FontFamily.Monospace)
            if (detail) {
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth().heightIn(max = 180.dp)
                    .clip(RoundedCornerShape(12.dp)).background(CardWhite)
                    .verticalScroll(rememberScrollState()).padding(10.dp)) {
                    SelectionContainer {
                        Text(command, fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace)
                    }
                }
            }
            if (error.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(error, color = Color(0xFFB3261E), fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { detail = !detail }) {
                    Text(if (detail) "Tutup detail" else "Detail")
                }
                Spacer(Modifier.weight(1f))
                OutlinedButton(onClick = { onDecide(ApprovalDecision.REJECT, "") },
                    enabled = !sending) { Text("Tolak") }
                TextButton(onClick = { tellOpen = !tellOpen },
                    enabled = !sending) {
                    Text(if (tellOpen) "Tutup alasan" else "+ alasan")
                }
            }
            if (tellOpen) {
                OutlinedTextField(tellReason, { tellReason = it },
                    label = { Text("Alasan penolakan untuk agent") },
                    placeholder = { Text("Mis. jangan hapus, pindahkan saja") },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                Button(
                    onClick = {
                        onDecide(ApprovalDecision.TELL, tellReason.trim())
                    },
                    enabled = !sending && tellReason.isNotBlank()) {
                    Text("Kirim penolakan + alasan")
                }
            }
            Spacer(Modifier.height(8.dp))
            // Izin 3 tingkat (keputusan Arif): sekali saja, selalu
            // untuk tindakan yang sama, total hanya sesi chat ini.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onDecide(ApprovalDecision.ONCE, "") },
                    enabled = !sending) { Text("Sekali saja") }
                OutlinedButton(onClick = { onDecide(ApprovalDecision.ALWAYS, "") },
                    enabled = !sending) { Text("Selalu") }
                OutlinedButton(
                    onClick = { onDecide(ApprovalDecision.SESSION_TOTAL, "") },
                    enabled = !sending) { Text("Total sesi ini") }
            }
            Text("Selalu: tindakan sama diingat. Total: sesi ini saja.",
                color = Dim, fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp))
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
    // Selesai/gagal sesaat sesudah run berakhir, lalu hilang.
    var lastStatus by mutableStateOf(AgentStatus.IDLE)
}

/** One chronological segment of a run: agent text or a tool call. */
data class TimelineItem(val id: String, val text: String = "",
                        val tool: Runtime.ToolCall? = null)

/** One tool call as a collapsible row, closed by default (Arif,
 *  2026-12-23, Base44 reference): the header shows status, name, and
 *  a one-line summary; tapping opens Command/Argumen (ringkasan) and Output (ringkasan)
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
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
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
            Text(call.name, fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace, color = Accent)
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
                        if (call.name == "terminal") "Command (ringkasan)" else "Argumen (ringkasan)",
                        call.summary) { copy("command", call.summary) }
                }
                when {
                    call.result.isNotBlank() -> {
                        Spacer(Modifier.height(8.dp))
                        ToolDetailBox("Output (ringkasan)", call.result) {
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

/** A file picked in chat, not yet copied into Ubuntu. Image
 *  attachments carry mime and pixel dimensions for the engine. */
data class PendingAttachment(val uri: Uri, val name: String, val size: Long,
                             val mime: String = "", val width: Int = 0,
                             val height: Int = 0) {
    val isImage: Boolean get() =
        Uploads.isImageMime(mime) || Uploads.isImageName(name)
    val isVisionImage: Boolean get() = Uploads.isVisionImageName(name)
}

fun queryAttachment(ctx: Context, uri: Uri): PendingAttachment {
    var name = uri.lastPathSegment ?: "file"
    var size = -1L
    runCatching {
        ctx.contentResolver.query(uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx))
                    name = cursor.getString(nameIdx)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx))
                    size = cursor.getLong(sizeIdx)
            }
        }
    }
    val safe = Uploads.safeName(name)
    val mime = runCatching { ctx.contentResolver.getType(uri) }
        .getOrNull()?.takeIf { it.isNotBlank() } ?: Uploads.mimeForName(safe)
    var width = 0
    var height = 0
    if (Uploads.isImageMime(mime) || Uploads.isImageName(safe)) {
        // Bounds only: no full decode just to learn the dimensions.
        runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                width = opts.outWidth; height = opts.outHeight
            }
        }
    }
    return PendingAttachment(uri, safe, size, mime, width, height)
}

/** Sampled thumbnail decode: bounds first, then the largest power
 *  of two that keeps both sides at or above the target, so a
 *  50 MP photo never lands in memory at full size for a chip. */
fun decodeThumbnail(open: () -> java.io.InputStream?,
                    targetPx: Int = 192): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        ?: return null
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= targetPx &&
           bounds.outHeight / (sample * 2) >= targetPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return open()?.use { BitmapFactory.decodeStream(it, null, opts) }
}

/** Attachment thumbnail, decoded off the main thread and keyed by
 *  [key] so scrolling a chat does not re-decode the same image. */
@Composable
fun AttachmentThumbnail(key: String, description: String,
                        modifier: Modifier = Modifier,
                        open: () -> java.io.InputStream?) {
    val bitmap by produceState<Bitmap?>(null, key) {
        value = withContext(Dispatchers.IO) {
            runCatching { decodeThumbnail(open) }.getOrNull()
        }
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(bmp.asImageBitmap(), contentDescription = description,
            contentScale = ContentScale.Crop,
            modifier = modifier.clip(RoundedCornerShape(10.dp)))
    } else {
        Box(modifier.clip(RoundedCornerShape(10.dp)).background(Line),
            contentAlignment = Alignment.Center) {
            Text("▤", color = Dim)
        }
    }
}

/** Copy picked files into /root/workspace/uploads/<session-id>/ inside
 *  Ubuntu. Any failure deletes partial copies and returns failure, so
 *  the message is held instead of claiming the file was sent. */
fun copyAttachmentsToUbuntu(ctx: Context, sessionId: String,
                            attachments: List<PendingAttachment>):
        Result<List<AttachmentMeta>> {
    if (!Engine.installed(ctx))
        return Result.failure(IllegalStateException(
            "Ubuntu belum terpasang, lampiran belum bisa disalin."))
    val dirName = Uploads.safeName(sessionId)
    val dir = File(Engine.rootfs(ctx), "root/workspace/uploads/$dirName")
    if (!dir.exists() && !dir.mkdirs())
        return Result.failure(IllegalStateException(
            "Folder lampiran di Ubuntu tidak bisa dibuat."))
    val used = (dir.list()?.toSet() ?: emptySet()).toMutableSet()
    val written = mutableListOf<File>()
    val copied = mutableListOf<AttachmentMeta>()
    try {
        for (attachment in attachments) {
            val name = Uploads.uniqueName(used, attachment.name)
            used += name
            val dest = File(dir, name)
            written += dest
            val input = ctx.contentResolver.openInputStream(attachment.uri)
                ?: throw IllegalStateException(
                    "File ${attachment.name} tidak bisa dibaca.")
            var total = 0L
            input.use { stream ->
                dest.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > Uploads.MAX_BYTES)
                            throw IllegalStateException(
                                "File ${attachment.name} lebih dari 25 MB.")
                        out.write(buffer, 0, read)
                    }
                }
            }
            copied += AttachmentMeta(
                name = name,
                path = "/root/workspace/uploads/$dirName/$name",
                mime = attachment.mime.ifBlank { Uploads.mimeForName(name) },
                size = total,
                width = attachment.width, height = attachment.height)
        }
        return Result.success(copied)
    } catch (e: Exception) {
        written.forEach { runCatching { it.delete() } }
        return Result.failure(e)
    }
}

/** Indikator status agent: logo api berputar saat bekerja dan
 *  teks status jujur; hilang saat selesai (selesai/gagal tampil
 *  sesaat lalu bersih). */
@Composable
fun AgentStatusRow(status: AgentStatus) {
    if (status == AgentStatus.IDLE) return
    val rotation = if (status.active) {
        val transition = rememberInfiniteTransition(label = "agent-status")
        transition.animateFloat(
            initialValue = 0f, targetValue = 360f,
            animationSpec = infiniteRepeatable(
                tween(1400, easing = LinearEasing), RepeatMode.Restart),
            label = "agent-logo").value
    } else 0f
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp)
        .semantics { contentDescription = "Status agent: ${status.label}" },
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.rotate(rotation)) { FireLogo(22.dp) }
        Spacer(Modifier.width(8.dp))
        Text(status.label, fontSize = 13.sp,
            color = if (status == AgentStatus.FAILED)
                Color(0xFFB3261E) else Dim,
            fontFamily = FontFamily.Monospace)
    }
}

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
    var attachments by remember { mutableStateOf<List<PendingAttachment>>(emptyList()) }
    // Antrean pesan (pola queue Hermes): teks + lampiran menunggu
    // run selesai, terkirim berurutan, bisa dibatalkan.
    var queued by remember {
        mutableStateOf<List<Pair<String, List<PendingAttachment>>>>(emptyList())
    }
    var queuedSessionId by remember { mutableStateOf<String?>(null) }
    var attachmentError by remember { mutableStateOf("") }
    var copyingAttachments by remember { mutableStateOf(false) }
    val attachLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val picked = uris.map { queryAttachment(ctx, it) }
            val merged = attachments + picked
            attachmentError = Uploads.validationError(
                merged.size, merged.map { it.size }) ?: ""
            attachments = merged.take(Uploads.MAX_FILES)
        }
    }
    val current = sessions.firstOrNull { it.id == currentId }
    LaunchedEffect(currentId) {
        attachments = emptyList(); attachmentError = ""
        if (queuedSessionId != null && queuedSessionId != currentId) {
            queued = emptyList(); queuedSessionId = null
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(current?.messages?.size, streaming, timeline.size) {
        val count = (current?.messages?.size ?: 0) + timeline.size
        if (count > 0) listState.animateScrollToItem(count - 1)
    }
    fun startRun(session: ChatSession, text: String,
                 pending: List<PendingAttachment>) {
        val background = store.backgroundMode
        Tts.stop(ctx)
        notes = emptyList(); toolCalls = emptyList(); streaming = ""
        timeline = emptyList()
        copyingAttachments = pending.isNotEmpty()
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
            // Copy attachments first. If copying fails the message is
            // held: input and chips stay, nothing is persisted as sent.
            val copied = if (pending.isEmpty())
                    Result.success(emptyList<AttachmentMeta>())
                else copyAttachmentsToUbuntu(ctx, session.id, pending)
            copyingAttachments = false
            if (copied.isFailure) {
                attachmentError = "Lampiran gagal disalin, pesan belum " +
                    "terkirim: ${copied.exceptionOrNull()?.message}"
                working = false
                ChatRunState.sessionId = null
                ChatRunState.backgroundWorking = false
                ChatRunState.backgroundSessionId = null
                return@thread
            }
            val sentText = Uploads.messageWithAttachmentMeta(
                text, copied.getOrThrow())
            if (input.trim() == text) input = ""
            if (attachments == pending) attachments = emptyList()
            attachmentError = ""
            // Persist by session id against a fresh read, so this run can
            // never overwrite sessions created while it is working.
            val history = store.appendMessage(
                session.id, ChatMessage("user", sentText))
            onSessionsChanged()
            val answer = StringBuilder()
            val collectedTools = mutableListOf<Runtime.ToolCall>()
            val segments = mutableListOf<TimelineItem>()
            var segmentSeq = 0
            fun publishSegments() { timeline = segments.toList() }
            // Persist in chronological order: text segments become
            // agent messages, tool segments tool messages, so a
            // reopened session interleaves exactly like the live run.
            // Segments carry run-scoped ids and are upserted, so
            // saving during the run (below) and again at the end
            // updates the same copies: if the app dies mid-run the
            // text and tool cards so far survive, and if it does
            // not, nothing is duplicated.
            fun persistSegment(segment: TimelineItem) {
                val tool = segment.tool
                if (tool != null) store.upsertMessage(session.id,
                    ChatMessage("tool",
                        Runtime.formatToolCalls(listOf(tool)),
                        id = segment.id))
                else if (segment.text.isNotBlank())
                    store.upsertMessage(session.id,
                        ChatMessage("agent", segment.text,
                            id = segment.id))
            }
            fun persistSegments(): Boolean {
                segments.forEach { persistSegment(it) }
                return segments.any {
                    it.tool == null && it.text.isNotBlank() }
            }
            var lastSegmentSaveAt = 0L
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
                            "$rid-text-${segmentSeq++}", text = delta)
                        publishSegments()
                        // Save the growing text about once a second,
                        // not per token: each save rewrites
                        // sessions.json, and a second of text is the
                        // most a mid-run death can now lose.
                        val now = System.currentTimeMillis()
                        if (now - lastSegmentSaveAt >= 1000) {
                            lastSegmentSaveAt = now
                            segments.lastOrNull()?.let { persistSegment(it) }
                        }
                        if (!background) streaming = answer.toString() },
                    onNote = { note -> notes = (notes + note).takeLast(6) },
                    onApproval = { id, ap ->
                        requestId = id; approval = id to ap
                        notes = (notes + "Menunggu persetujuanmu: ${ap.command}")
                            .takeLast(6)
                        AgentService.notifyApproval(ctx, id, ap.id, ap.command)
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
                        else {
                            // Flush the text before this card first,
                            // so the saved order matches the live one.
                            segments.lastOrNull()?.let { persistSegment(it) }
                            segments += TimelineItem(
                                "$rid-tool-${call.id}", tool = merged)
                        }
                        publishSegments()
                        // Save the card as it starts and again when
                        // it finishes, with its result.
                        segments.firstOrNull { it.tool?.id == call.id }
                            ?.let { persistSegment(it) }
                    })
                val failed = result.isFailure
                ChatRunState.lastStatus =
                    if (failed) AgentStatus.FAILED else AgentStatus.DONE
                val finalText = when {
                    failed -> RunOutcome.failureMessage(
                        result.exceptionOrNull()?.message)
                    answer.isNotBlank() -> answer.toString()
                    else -> "Agent selesai tanpa jawaban tertulis."
                }
                // Partial text and tool cards first, in chronological
                // order, then the failure itself: a run that dies
                // after some text appeared must not lose the reason.
                val wroteText = persistSegments()
                if (RunOutcome.shouldAppendFinal(wroteText, failed))
                    store.appendMessage(session.id,
                        ChatMessage("agent", finalText))
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (Tts.isEnabled(ctx)) Tts.speak(ctx, finalText)
                    else Tts.stop(ctx)
                }
                AgentService.notifyDone(ctx,
                    if (failed && answer.isNotBlank())
                        answer.toString() + "\n" + finalText
                    else finalText)
            } catch (e: Exception) {
                ChatRunState.lastStatus = AgentStatus.FAILED
                runCatching {
                    persistSegments()
                    store.appendMessage(session.id, ChatMessage("agent",
                        RunOutcome.failureMessage(e.message)))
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
                // Antrean berikutnya terkirim berurutan di sesi sama.
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    val step = MessageQueue.next(queued)
                    if (step != null && queuedSessionId == session.id &&
                            current?.id == session.id) {
                        queued = step.second
                        if (queued.isEmpty()) queuedSessionId = null
                        startRun(session, step.first.first, step.first.second)
                    }
                }
            }
        }
    }
    fun send() {
        val session = current ?: return
        val text = input.trim()
        val pending = attachments
        if (text.isEmpty() && pending.isEmpty()) return
        val invalid = Uploads.validationError(
            pending.size, pending.map { it.size })
        if (invalid != null) { attachmentError = invalid; return }
        if (working || copyingAttachments ||
                ChatRunState.backgroundWorking) {
            val next = MessageQueue.enqueue(queued, text to pending)
            if (next == null) {
                attachmentError = "Antrean penuh " +
                    "(${MessageQueue.MAX_QUEUED} pesan). Tunggu atau " +
                    "batalkan antrean dulu."
                return
            }
            queued = next; queuedSessionId = session.id
            if (input.trim() == text) input = ""
            if (attachments == pending) attachments = emptyList()
            attachmentError = ""
            return
        }
        startRun(session, text, pending)
    }

    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        CircleButton("☰", "Menu", onMenu)
        Spacer(Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            FireLogo(40.dp)
            Text("Fire Agent", fontSize = 13.sp, color = Dim)
            Text((if (HeartbeatState.healthy) "● " else "○ ") +
                "ubuntu · ${HeartbeatState.status.lowercase()}",
                fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                color = if (HeartbeatState.healthy) Color(0xFF2E7D32) else Dim)
        }
        Spacer(Modifier.weight(1f))
        var menuOpen by remember { mutableStateOf(false) }
        var sessionSettingsOpen by remember { mutableStateOf(false) }
        var confirmDeleteOpen by remember { mutableStateOf(false) }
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
                    enabled = current != null,
                    onClick = {
                        menuOpen = false
                        current?.let { open ->
                            // Ekspor lengkap: sesi segar dari disk
                            // plus segmen live yang belum tersimpan,
                            // sebagai file .md supaya aplikasi tujuan
                            // tidak memotong teks panjang.
                            val fresh = store.loadSessions()
                                .firstOrNull { it.id == open.id } ?: open
                            val live = timeline.map { item ->
                                item.tool?.let { call ->
                                    "Tool ${call.name}: " +
                                        "${call.summary}\n${call.output}"
                                } ?: item.text
                            } + listOf(streaming) + notes
                            val markdown = Sessions.exportMarkdown(
                                fresh, live)
                            val dir = File(ctx.cacheDir, "ekspor")
                                .apply { mkdirs() }
                            val safe = fresh.title.ifBlank { "obrolan" }
                                .replace(Regex("[^A-Za-z0-9 _-]"), "")
                                .trim().ifBlank { "obrolan" }
                            val file = File(dir, "$safe.md")
                            file.writeText(markdown)
                            val uri = androidx.core.content.FileProvider
                                .getUriForFile(ctx,
                                    ctx.packageName + ".files", file)
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/markdown"
                                putExtra(Intent.EXTRA_SUBJECT, fresh.title)
                                putExtra(Intent.EXTRA_STREAM, uri)
                                putExtra(Intent.EXTRA_TEXT, markdown)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            ctx.startActivity(Intent.createChooser(
                                send, "Ekspor obrolan"))
                        }
                    })
                DropdownMenuItem(
                    text = { Text("Hapus obrolan", color = Color(0xFFB3261E)) },
                    enabled = current != null && !working,
                    onClick = {
                        // Hapus obrolan wajib konfirmasi persetujuan
                        // dulu, tidak langsung terhapus (Arif).
                        menuOpen = false
                        confirmDeleteOpen = true
                    })
            }
        }
        if (confirmDeleteOpen && current != null) {
            AlertDialog(
                onDismissRequest = { confirmDeleteOpen = false },
                title = { Text("Hapus obrolan ini?") },
                text = { Text("\"${current.title}\" dan semua " +
                    "pesannya akan dihapus permanen. Tindakan ini " +
                    "tidak bisa dibatalkan.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDeleteOpen = false
                        onDeleteSession(current.id)
                    }) { Text("Hapus", color = Color(0xFFB3261E)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDeleteOpen = false }) {
                        Text("Batal") }
                })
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
            FireLogo(56.dp)
            Text("Belum ada obrolan", fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold)
            Text(if (engineReady)
                    "Ketuk ＋ Obrolan baru di menu ☰ untuk mulai."
                 else "Mesin sedang disiapkan lewat popup install.",
                color = Dim, fontSize = 14.sp, lineHeight = 20.sp)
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
                    val paths = Uploads.attachmentPathsInMessage(m.text)
                    Row(Modifier.fillMaxWidth(), Arrangement.End) {
                        Box(Modifier.fillMaxWidth(0.82f)
                            .clip(RoundedCornerShape(24.dp)).background(Bubble)
                            .padding(horizontal = 18.dp, vertical = 13.dp)) {
                            Column(verticalArrangement =
                                    Arrangement.spacedBy(8.dp)) {
                                val shown =
                                    Uploads.displayTextWithoutAttachments(m.text)
                                if (shown.isNotBlank())
                                    Text(shown, fontSize = 16.sp,
                                        lineHeight = 23.sp)
                                paths.forEach { path ->
                                    val name = path.substringAfterLast('/')
                                    if (Uploads.isImageName(name)) {
                                        AttachmentThumbnail(
                                            key = path,
                                            description =
                                                "Gambar terlampir $name",
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(180.dp)) {
                                            File(Engine.rootfs(ctx),
                                                path.removePrefix("/"))
                                                .takeIf { it.isFile }
                                                ?.inputStream()
                                        }
                                        Text(name, color = Dim,
                                            fontSize = 12.sp, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                    } else {
                                        Text("▤ $name", color = Dim,
                                            fontSize = 13.sp, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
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
                        if (store.showToolCalls) CollapsibleToolCallCard(tool)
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
    var pickerOpen by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { chatModel = store.model; chatProvider = store.provider }
    val connectedProviders = connectedChatProviders { store.hasKey(it) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (!engineReady) {
            TextButton(onClick = onOpenSettings) {
                Text("Mesin belum siap · lihat Pengaturan", color = Accent)
            }
        } else if (connectedProviders.isEmpty()) {
            TextButton(onClick = onOpenSettings) {
                Text("Belum ada provider terhubung · sambungkan di " +
                    "Pengaturan Provider", color = Accent)
            }
        } else {
            // Engine mengumumkan kunci model lewat catatan
            // "Model terkunci: <id>" (atau "Model aktif: <id>").
            // Kunci disimpan persisten: pindah chat dan restart
            // APK tetap menampilkan model terkunci yang sama,
            // tidak rolling tiap perintah.
            val announced = notes.lastOrNull {
                it.startsWith("Model terkunci:") ||
                    it.startsWith("Model aktif:") }
                ?.substringAfter(":")?.trim().orEmpty()
            if (announced.isNotBlank() &&
                    announced != store.lockedAutoModel)
                store.lockedAutoModel = announced
            val activeModel = announced.ifBlank { store.lockedAutoModel }
            val label = Provider.entries
                .firstOrNull { it.id == chatProvider }?.label ?: chatProvider
            val visionMarker = VisionModels.marker(chatProvider, chatModel)
            OutlinedButton(onClick = { pickerOpen = true },
                shape = RoundedCornerShape(20.dp)) {
                Text("▦ " + (when {
                        store.autoModel && activeModel.isNotBlank() ->
                            "Otomatis · terkunci: $activeModel"
                        store.autoModel -> "Otomatis"
                        chatModel.isBlank() -> "Pilih model"
                        else -> "$chatModel · $label" +
                            if (visionMarker.isBlank()) ""
                            else " · $visionMarker"
                    }) + "  ▾",
                    fontSize = 13.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            if (store.fallbackModel.isNotBlank())
                Text("cadangan: ${store.fallbackModel}", color = Dim,
                    fontSize = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 10.dp).weight(1f))
        }
    }
    if (pickerOpen) {
        ModelPickerSheet(store,
            onDismiss = { pickerOpen = false },
            onOpenProviderSettings = onOpenSettings,
            onChanged = {
                chatModel = store.model; chatProvider = store.provider
            })
    }
    if (attachments.isNotEmpty()) {
        Column(Modifier.fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            attachments.forEach { attachment ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(Bubble)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (attachment.isImage) {
                        AttachmentThumbnail(
                            key = attachment.uri.toString(),
                            description =
                                "Pratinjau gambar ${attachment.name}",
                            modifier = Modifier.size(48.dp)) {
                            ctx.contentResolver
                                .openInputStream(attachment.uri)
                        }
                    } else {
                        Text("▤", fontSize = 16.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(attachment.name, fontSize = 14.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Text(Uploads.formatSize(attachment.size) +
                                if (attachment.width > 0 &&
                                        attachment.height > 0)
                                    " · ${attachment.width}x${attachment.height}"
                                else "",
                            color = Dim, fontSize = 12.sp)
                    }
                    TextButton(onClick = {
                        attachments = attachments - attachment
                        attachmentError = Uploads.validationError(
                            attachments.size,
                            attachments.map { it.size }) ?: ""
                    }, enabled = !copyingAttachments) { Text("Hapus") }
                }
            }
            if (attachments.any { it.isVisionImage })
                VisionModels.imageWarning(chatProvider, chatModel)
                    ?.let { warning ->
                        Text("⚠ $warning", color = Accent,
                            fontSize = 12.sp, lineHeight = 17.sp)
                    }
            if (attachments.any { it.isImage && !it.isVisionImage })
                Text("⚠ Format gambar selain jpg, png, webp, gif " +
                    "tidak dikirim ke model sebagai gambar; file " +
                    "tetap disalin ke workspace.",
                    color = Accent, fontSize = 12.sp,
                    lineHeight = 17.sp)
            if (attachments.count { it.isVisionImage } > 4 ||
                    attachments.any { it.isVisionImage &&
                        it.size > 5L * 1024 * 1024 })
                Text("⚠ Ke model vision maksimal 4 gambar dan " +
                    "5 MB per gambar; sisanya tetap ada di workspace " +
                    "tapi tidak ikut terkirim ke model.",
                    color = Accent, fontSize = 12.sp,
                    lineHeight = 17.sp)
            Text("Lampiran disalin ke /root/workspace/uploads/ saat " +
                "pesan dikirim. Maksimal 10 file, 25 MB per file.",
                color = Dim, fontSize = 12.sp)
        }
    }
    if (attachmentError.isNotBlank())
        Text(attachmentError, color = Color(0xFFB3261E), fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp))
    AgentStatusRow(
        status = AgentStatusLogic.derive(
            working = working,
            backgroundWorking = ChatRunState.backgroundWorking,
            approvalPending = approval != null,
            toolRunning = toolCalls.any { it.running },
            copyingAttachments = copyingAttachments)
            .takeIf { it != AgentStatus.IDLE }
            ?: ChatRunState.lastStatus)
    LaunchedEffect(ChatRunState.lastStatus, working) {
        if (!working && ChatRunState.lastStatus != AgentStatus.IDLE) {
            kotlinx.coroutines.delay(3000)
            if (!working) ChatRunState.lastStatus = AgentStatus.IDLE
        }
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
    if (queued.isNotEmpty()) {
        Column(Modifier.fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Antrean pesan (${queued.size}) — terkirim berurutan " +
                "setelah agent selesai", color = Dim, fontSize = 12.sp)
            queued.forEachIndexed { index, item ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(Bubble)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}. " + item.first.ifBlank {
                            "(${item.second.size} lampiran)" } +
                        if (item.second.isNotEmpty() && item.first.isNotBlank())
                            " · ${item.second.size} lampiran" else "",
                        fontSize = 13.sp, maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        queued = MessageQueue.cancel(queued, index)
                        if (queued.isEmpty()) queuedSessionId = null
                    }) { Text("Batalkan") }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        CircleButton("＋", "Lampirkan file") {
            if (!copyingAttachments)
                attachLauncher.launch(arrayOf("*/*"))
        }
        Spacer(Modifier.width(10.dp))
        OutlinedTextField(input, { input = it },
            placeholder = { Text(if (working ||
                ChatRunState.backgroundWorking)
                "Antre pesan berikutnya" else "Kirim pesan") },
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
            if (input.isNotBlank() || attachments.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                Box(Modifier.size(52.dp).clip(CircleShape)
                    .background(Accent)
                    .clickable(enabled = current != null &&
                        !copyingAttachments) { send() }
                    .semantics { contentDescription = "Antrekan pesan" },
                    contentAlignment = Alignment.Center) {
                    Text("↑", fontSize = 22.sp, color = Color.White)
                }
            }
        } else {
            Box(Modifier.size(52.dp).clip(CircleShape)
                .background(if (input.isBlank() && attachments.isEmpty()) Bubble else Accent)
                .clickable(enabled = (input.isNotBlank() || attachments.isNotEmpty()) && current != null && !copyingAttachments) { send() }
                .semantics { contentDescription = "Kirim" },
                contentAlignment = Alignment.Center) {
                Text("↑", fontSize = 22.sp,
                    color = if (input.isBlank() && attachments.isEmpty()) Dim else Color.White)
            }
        }
    }
}

/** Model picker above the chat composer. Only connected providers are
 *  listed, then their models; the saved choice is used by the next
 *  message. Fallback is a separate section in the same picker. */
/** Label dukungan model: Tool, Vision, atau Chat saja. Data
 *  kemampuan engine dipakai bila ada; vision jatuh ke tebakan nama
 *  VisionModels. Tidak ada tulisan harga di picker. */
private fun modelCapabilityLabel(providerId: String,
                                 option: ModelOption): String {
    val vision = option.vision ?: when (
        VisionModels.support(providerId, option.id)) {
        VisionSupport.VISION -> true
        VisionSupport.TEXT_ONLY -> false
        VisionSupport.UNKNOWN -> false
    }
    val tools = option.tools ?: true
    return when {
        tools && vision -> "Tool · Vision"
        tools -> "Tool"
        vision -> "Vision"
        else -> "Chat saja"
    }
}

/** Picker hanya model chat/vision/tool (keputusan Arif): model
 *  audio, embedding, dan non-chat lain disembunyikan penuh. Data
 *  chat dari engine dipakai bila ada; sisanya pola nama. */
private fun isChatModel(option: ModelOption): Boolean {
    option.chat?.let { return it }
    val name = option.id.lowercase()
    val nonChat = listOf("embedding", "embed-", "tts", "whisper",
        "transcribe", "speech", "audio", "rerank", "moderation",
        "image-gen", "dall-e", "stable-diffusion", "sora", "veo",
        "music", "voice-clone")
    return nonChat.none { it in name }
}

/** Info limit dari engine anggota 1; tanpa data ditampilkan
 *  jujur, tidak mengarang angka. */
private fun modelLimitLabel(option: ModelOption): String = when {
    option.limitInfo.isNotBlank() -> option.limitInfo
    option.limited == true -> "sedang limit"
    option.limited == false -> "belum limit"
    else -> "limit belum ada data"
}

private fun modelLabel(providerId: String, option: ModelOption): String =
    "${option.id} · ${modelCapabilityLabel(providerId, option)}" +
        " · ${modelLimitLabel(option)}"

@Composable
private fun ModelOptionRow(providerId: String, option: ModelOption,
                          selected: Boolean, onClick: () -> Unit) {
    SettingsRow(if (selected) "●" else "○",
        modelLabel(providerId, option)) { onClick() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelPickerSheet(store: Store, onDismiss: () -> Unit,
                     onOpenProviderSettings: () -> Unit,
                     onChanged: () -> Unit) {
    val ctx = LocalContext.current
    val connected = connectedChatProviders { store.hasKey(it) }
    var fallbackMode by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var modelsByProvider by remember {
        mutableStateOf<Map<String, List<ModelOption>>>(emptyMap()) }
    var loadingProvider by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var manualModel by remember { mutableStateOf("") }

    fun loadModels(provider: Provider) {
        if (modelsByProvider.containsKey(provider.id)) return
        loadingProvider = provider.id; error = ""
        thread {
            val r = Runtime.fetchModels(ctx, provider.id, store.apiKey(provider.id))
            if (loadingProvider == provider.id) loadingProvider = null
            r.fold(
                { modelsByProvider = modelsByProvider + (provider.id to it) },
                { error = "Daftar model ${provider.label} gagal dimuat: " +
                    "${it.message}. Ketik nama model persisnya di bawah, " +
                    "atau periksa koneksi di Pengaturan > Provider." })
        }
    }

    fun choose(provider: Provider, model: String) {
        val chosen = model.trim()
        if (chosen.isEmpty()) return
        if (fallbackMode) {
            store.fallbackProvider = provider.id
            store.fallbackModel = chosen
        } else {
            store.provider = provider.id
            store.model = chosen
            store.autoModel = false
        }
        onChanged(); onDismiss()
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Bg) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 28.dp)
            .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Pilih model", fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.CenterHorizontally))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !fallbackMode,
                    onClick = { fallbackMode = false; query = "" },
                    label = { Text("Model utama") })
                FilterChip(selected = fallbackMode,
                    onClick = { fallbackMode = true; query = "" },
                    label = { Text("Model cadangan") })
            }
            Text(if (fallbackMode)
                    "Cadangan dipakai bila provider utama kena batas. " +
                        "Hanya provider terhubung yang tampil."
                 else "Hanya provider terhubung yang tampil. Pilihan " +
                        "tersimpan dan dipakai pesan berikutnya.",
                color = Dim, fontSize = 13.sp)
            if (!fallbackMode) {
                SettingsCard {
                    SettingsRow(
                        if (store.autoModel) "●" else "○",
                        "Mode Otomatis",
                        "Model diatur otomatis di belakang; bila " +
                            "satu model limit, ganti ke model lain " +
                            "yang belum limit dan pekerjaan berlanjut.") {
                        store.autoModel = true
                        onChanged(); onDismiss()
                    }
                }
            }
            if (connected.isEmpty()) {
                Text("Belum ada provider terhubung.",
                    fontWeight = FontWeight.SemiBold)
                Text("Sambungkan akun Groq, OpenRouter, atau OpenCode " +
                    "dulu di Pengaturan > Provider, lalu kembali ke sini " +
                    "untuk memilih model.", color = Dim)
                Button(onClick = { onDismiss(); onOpenProviderSettings() }) {
                    Text("Buka Pengaturan Provider")
                }
            } else {
                if (fallbackMode) {
                    SettingsCard {
                        SettingsRow(
                            if (store.fallbackProvider.isEmpty()) "●" else "○",
                            "Tanpa cadangan") {
                            store.fallbackProvider = ""
                            store.fallbackModel = ""
                            onChanged(); onDismiss()
                        }
                    }
                }
                OutlinedTextField(query, { query = it },
                    label = { Text("Cari model") }, singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth())
                connected.forEach { provider ->
                    val isCurrent = if (fallbackMode)
                        store.fallbackProvider == provider.id
                    else store.provider == provider.id
                    val currentModel = if (fallbackMode) store.fallbackModel
                        else store.model
                    SettingsCard {
                        SettingsRow(if (isCurrent) "●" else "○", provider.label,
                            if (isCurrent && currentModel.isNotBlank())
                                currentModel else "Terhubung · ketuk untuk model") {
                            expanded = if (expanded == provider.id) null
                                else provider.id
                            if (expanded == provider.id) loadModels(provider)
                        }
                        if (expanded == provider.id) {
                            if (loadingProvider == provider.id) {
                                Row(Modifier.padding(20.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(
                                        Modifier.size(18.dp), color = Dim,
                                        strokeWidth = 2.dp)
                                    Spacer(Modifier.width(10.dp))
                                    Text("Memuat model ${provider.label}…",
                                        color = Dim)
                                }
                            }
                            val models = (modelsByProvider[provider.id]
                                .orEmpty())
                                .filter { isChatModel(it) }
                                .filter { model ->
                                    query.isBlank() ||
                                        model.id.contains(query, true) ||
                                        modelLabel(provider.id, model).contains(query, true)
                                }
                                .sortedWith(compareBy(
                                    { if (it.free) 0 else 1 },
                                    { it.id.lowercase() }))
                            if (modelsByProvider.containsKey(provider.id) &&
                                    models.isEmpty() &&
                                    loadingProvider != provider.id)
                                Text("Tidak ada model yang cocok.",
                                    color = Dim,
                                    modifier = Modifier.padding(
                                        horizontal = 20.dp, vertical = 8.dp))
                            models.forEach { model ->
                                HorizontalDivider(color = Line,
                                    modifier = Modifier.padding(
                                        start = 58.dp))
                                ModelOptionRow(
                                    providerId = provider.id,
                                    option = model,
                                    selected = isCurrent &&
                                        model.id == currentModel) {
                                    choose(provider, model.id)
                                }
                            }
                            Column(Modifier.padding(horizontal = 16.dp,
                                vertical = 8.dp)) {
                                Text("Model manual tetap bisa dipakai.",
                                    color = Dim,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(
                                        horizontal = 16.dp, vertical = 4.dp))
                                OutlinedTextField(manualModel,
                                    { manualModel = it },
                                    label = { Text(
                                        "Atau ketik nama model ${provider.label}") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(18.dp),
                                    modifier = Modifier.fillMaxWidth())
                                TextButton(
                                    onClick = { choose(provider, manualModel) },
                                    enabled = manualModel.isNotBlank()) {
                                    Text("Pakai model ini")
                                }
                            }
                        }
                    }
                }
                if (error.isNotBlank())
                    Text(error, color = Color(0xFFB3261E), fontSize = 13.sp)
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
                SettingsRow("⚿", "Provider",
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
                val connectedCount = connectedChatProviders {
                    store.hasKey(it) }.size
                Text(if (connectedCount == 0) "Belum ada provider terhubung"
                     else "$connectedCount provider terhubung · model dipilih di Chat",
                    color = Dim, fontSize = 13.sp)
            }
            SettingsCard {
                SettingsRow("◉", "Nama", "Fire Agent")
                HorizontalDivider(color = Line,
                    modifier = Modifier.padding(start = 58.dp))
                SettingsRow("⚿", "Provider",
                    "Sambungkan akun · model dipilih di atas kolom chat") {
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
                SettingsRow("✦", "Agent & konfigurasi",
                    "Mode, timeout, cache, izin perintah, skill, config") {
                    onNavigate(SettingsPage.AgentConfig) }
            }
            Text("Kerja", color = Dim, fontSize = 13.sp,
                modifier = Modifier.padding(start = 24.dp, top = 10.dp))
            SettingsCard {
                SettingsRow("▤", "File workspace",
                    "Lihat file hasil kerja agent di /root/workspace") {
                    onNavigate(SettingsPage.Files) }
                HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
                SettingsRow("≣", "Log",
                    "Log agent dan log persetujuan") {
                    onNavigate(SettingsPage.Logs) }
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
    if (page == SettingsPage.Logs) {
        var logTab by remember { mutableStateOf(0) }
        Row(Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = logTab == 0, onClick = { logTab = 0 },
                label = { Text("Log agent") })
            FilterChip(selected = logTab == 1, onClick = { logTab = 1 },
                label = { Text("Log persetujuan") })
        }
        Box(Modifier.weight(1f)) {
            if (logTab == 0) AgentLogScreen()
            else AgentLogScreen("approvals.log", "Log persetujuan",
                "Setiap kartu persetujuan dicatat di sini: diminta, " +
                    "disetujui, ditolak, atau waktu habis. Secret disembunyikan.")
        }
        return
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
        .padding(bottom = 24.dp)) {
        when (page) {
            SettingsPage.ProviderModel -> ProviderSettings(store)
            SettingsPage.AgentConfig -> AgentConfigSettings(store)
            SettingsPage.Files, SettingsPage.Logs -> Unit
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
                    "akun provider disambungkan native di Pengaturan > Provider dan model dipilih di pemilih di atas kolom chat; " +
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
    var ttsEnabled by remember { mutableStateOf(Tts.isEnabled(ctx)) }
    var cacheTtl by remember { mutableStateOf(store.cacheTtlSeconds.toString()) }
    var allow by remember { mutableStateOf(store.allowCommands) }
    var deny by remember { mutableStateOf(store.denyCommands) }
    var pluginHashes by remember { mutableStateOf(store.pluginAllowHashes) }
    var domains by remember { mutableStateOf(store.allowedDomains) }
    var mcpJson by remember { mutableStateOf(store.mcpServers) }
    var phoneInfo by remember { mutableStateOf("Status HP: memeriksa…") }
    var scheduleInfo by remember { mutableStateOf("Jadwal: memeriksa…") }
    var memoryInfo by remember { mutableStateOf("Memory: memeriksa…") }
    var hermesInfo by remember { mutableStateOf("Proses/skill/todo: memeriksa…") }
    var status by remember { mutableStateOf("") }
    var devMode by remember { mutableStateOf(false) }
    var plugins by remember { mutableStateOf<List<String>>(emptyList()) }
    var catalog by remember {
        mutableStateOf<List<Runtime.CatalogPlugin>>(emptyList()) }
    var catalogInfo by remember {
        mutableStateOf("Katalog skill: memeriksa…") }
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
            catalogInfo = "Katalog skill bawaan (${it.size} skill). " +
                "Skill sistem aktif otomatis, tanpa pasang/hapus " +
                "manual. Menjalankannya tetap meminta persetujuan."
        }.onFailure {
            catalogInfo = "Katalog skill belum terbaca: ${it.message}. " +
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
        SettingsCard {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Bacakan jawaban", fontSize = 16.sp)
                    Text("Agent menyebut jawaban terakhir dengan suara bawaan " +
                        "Android (Indonesia kalau tersedia, kalau tidak suara " +
                        "sistem). Tidak ada audio atau teks yang dikirim ke " +
                        "luar. Matikan kalau tidak perlu.",
                        color = Dim, fontSize = 13.sp)
                }
                Switch(ttsEnabled, { ttsEnabled = it; Tts.setEnabled(ctx, it) })
            }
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
        Spacer(Modifier.height(10.dp))
        Text("Server MCP", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp))
        Text("Model Context Protocol: agent memanggil tool dari server " +
            "luar. JSON array, maksimal 5 server. Stdio: " +
            "{\"name\":\"x\",\"command\":\"npx\",\"args\":[\"-y\",\"server\"]}. " +
            "HTTP: {\"name\":\"y\",\"url\":\"https://...\"}. " +
            "Tanpa auth/OAuth; jangan taruh token di command.",
            color = Dim, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        field("Server MCP (JSON)", mcpJson, { mcpJson = it },
            singleLine = false,
            hint = "[] atau [{\"name\":\"x\",\"url\":\"https://...\"}]")()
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
        SettingsRow("✦", "Skill sistem",
            if (plugins.isEmpty()) "Aktif otomatis untuk sistem"
            else plugins.joinToString(", "))
        HorizontalDivider(color = Line, modifier = Modifier.padding(start = 58.dp))
        SettingsRow("⚿", "Akses agent ke pengaturan",
            "Agent membaca semua pengaturan dan mengubahnya hanya " +
                "sesudah kartu persetujuanmu. API key tidak pernah dibuka.")
    }
    SettingsCard {
        Spacer(Modifier.height(10.dp))
        Text("Katalog skill", fontWeight = FontWeight.SemiBold,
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
                    Text(item.description +
                        " Skill sistem · aktif otomatis.",
                        color = Dim, fontSize = 13.sp)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
    SettingsCard {
        Spacer(Modifier.height(10.dp))
        Text("Cache jawaban", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

        }
        Spacer(Modifier.height(10.dp))
    }
    SettingsCard {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Mode pengembang", fontWeight = FontWeight.SemiBold)
                Text("Menampilkan section Uji fitur", color = Dim, fontSize = 13.sp)
            }
            Switch(checked = devMode, onCheckedChange = { devMode = it })
        }
    }
    if (devMode) SettingsCard {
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

        }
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
            store.mcpServers = AgentSettings.validateMcp(mcpJson)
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
 * Provider settings only connect accounts and show connected status.
 * Model selection (primary and fallback) lives in the model picker
 * above the chat composer, from connected providers only. Tapping a
 * provider here never changes the active provider or model.
 */
@Composable
fun ProviderSettings(store: Store) {
    val ctx = LocalContext.current
    var selected by remember { mutableStateOf(
        Provider.entries.firstOrNull { it.id == store.provider && it.needsKey }?.id
            ?: Provider.Groq.id) }
    var keyText by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    val provider = Provider.entries.firstOrNull { it.id == selected } ?: Provider.Groq

    fun checkConnection(providerId: String) {
        val p = Provider.entries.firstOrNull { it.id == providerId } ?: return
        if (!p.needsKey) {
            loading = false; status = p.hint; return
        }
        if (store.apiKeyStatus(p.id) == ApiKeyStatus.UNREADABLE) {
            loading = false
            status = "API key ${p.label} tidak terbaca (rusak). " +
                "Isi ulang API key lalu simpan."
            return
        }
        if (!store.hasKey(p.id)) {
            loading = false
            status = "Belum terhubung. Tempel API key ${p.label} lalu simpan."
            return
        }
        loading = true
        status = "Memeriksa koneksi ${p.label}…"
        thread {
            val r = Runtime.fetchModels(ctx, p.id, store.apiKey(p.id))
            if (selected == p.id) {
                status = r.fold(
                    { "Terhubung ke ${p.label}. ${it.size} model tersedia " +
                        "di pemilih model di atas kolom chat." },
                    { "API key tersimpan, tetapi koneksi ${p.label} gagal: " +
                        "${it.message}" })
                loading = false
            }
        }
    }

    LaunchedEffect(selected) { checkConnection(selected) }
    Text("Sambungkan akun provider di sini. Model utama dan model " +
        "cadangan dipilih dari pemilih model di atas kolom chat.",
        color = Dim, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
    key(refresh) {
    SettingsCard {
        Provider.entries.forEachIndexed { i, p ->
            if (i > 0) HorizontalDivider(color = Line,
                modifier = Modifier.padding(start = 58.dp))
            SettingsRow(if (selected == p.id) "●" else "○", p.label,
                when {
                    !p.needsKey -> "Login lewat Terminal · bukan model chat"
                    store.apiKeyStatus(p.id) == ApiKeyStatus.UNREADABLE ->
                        "API key tidak terbaca · isi ulang"
                    store.hasKey(p.id) -> "Terhubung · API key tersimpan terenkripsi"
                    else -> "Belum terhubung"
                }) {
                if (selected != p.id) {
                    selected = p.id; keyText = ""
                }
            }
        }
    }
    }
    Text(provider.hint, color = Dim,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
    if (provider.needsKey) {
        OutlinedTextField(keyText, { keyText = it },
            label = { Text("API key ${provider.label}") },
            placeholder = { Text(if (store.hasKey(provider.id))
                "Sudah tersimpan, tempel untuk mengganti" else "Tempel API key") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true, shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                if (keyText.isNotBlank()) {
                    store.setApiKey(provider.id, keyText)
                    keyText = ""; refresh++
                }
                checkConnection(provider.id)
            }) { Text("Simpan & sambungkan") }
            // Koneksi diperiksa otomatis saat provider dipilih/disimpan.
            if (store.apiKeyStatus(provider.id) != ApiKeyStatus.MISSING) {
                Spacer(Modifier.width(10.dp))
                OutlinedButton(onClick = { confirmDisconnect = true }) {
                    Text("Putuskan")
                }
            }
            if (loading) {
                Spacer(Modifier.width(12.dp))
                CircularProgressIndicator(Modifier.size(18.dp), color = Dim,
                    strokeWidth = 2.dp)
            }
        }
    }
    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text("Putuskan ${provider.label}?") },
            text = { Text("API key ${provider.label} dihapus dari HP ini. " +
                "Model provider ini tidak bisa dipakai sampai API key " +
                "diisi lagi.") },
            confirmButton = {
                Button(onClick = {
                    store.clearApiKey(provider.id)
                    keyText = ""; confirmDisconnect = false; refresh++
                    status = "${provider.label} diputuskan. API key dihapus."
                }) { Text("Putuskan") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisconnect = false }) {
                    Text("Batal")
                }
            })
    }
    if (status.isNotBlank())
        Text(status, color = Dim,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
    Text("API key disimpan terenkripsi dengan Android Keystore dan hanya " +
        "diberikan ke mesin lokal saat chat berjalan. API key tidak " +
        "tampil di chat atau log.",
        color = Dim, fontSize = 13.sp, modifier = Modifier.padding(20.dp))
}

@Composable
fun TerminalScreen() {
    val ctx = LocalContext.current
    // Keyboard terbuka: terminal menyusut mengikuti IME supaya
    // baris command dan shortcut tidak tertutup keyboard.
    Column(Modifier.fillMaxSize().background(Color(0xFF141414))
        .imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("●", color = Accent, fontSize = 12.sp)
            Spacer(Modifier.width(8.dp))
            Text("ubuntu · /root", color = Color(0xFFD6CDBF),
                fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.weight(1f))
            // Sesi terminal: ketuk nomor untuk beralih, ＋ sesi baru.
            repeat(TerminalHost.sessionCount) { index ->
                val active = index == TerminalHost.activeIndex
                Box(Modifier.padding(horizontal = 2.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (active) Accent
                        else Color(0xFF2A2A2A))
                    .clickable { TerminalHost.switchTo(index) }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
                    .semantics { contentDescription =
                        "Sesi terminal ${index + 1}" }) {
                    Text("${index + 1}", color = Color(0xFFE8DFD0),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace)
                }
            }
            Box(Modifier.padding(horizontal = 2.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF2A2A2A))
                .clickable { TerminalHost.newSession(ctx) }
                .padding(horizontal = 10.dp, vertical = 5.dp)
                .semantics { contentDescription =
                    "Sesi terminal baru" }) {
                Text("＋", color = Color(0xFFE8DFD0), fontSize = 12.sp)
            }
        }
        key(TerminalHost.activeIndex) {
            AndroidView(factory = { TerminalHost.attach(ctx) },
                modifier = Modifier.weight(1f).fillMaxWidth())
        }
        TerminalShortcutBar()
    }
}

/** Shortcut terminal dua baris seperti Termux (screenshot Arif):
 *  atas ESC, menu, TAB, HOME, panah atas, END, PGUP; bawah
 *  keyboard, CTRL, ALT, panah kiri, bawah, kanan, PGDN. Menu
 *  membuka baris ekstra ^C/^D/^Z/^L/simbol. CTRL/ALT lengket
 *  satu tombol. Zoom cubit mengubah ukuran teks terminal. */
@Composable
fun TerminalShortcutBar() {
    val ctx = LocalContext.current
    var ctrl by remember { mutableStateOf(false) }
    var alt by remember { mutableStateOf(false) }
    var extra by remember { mutableStateOf(false) }
    fun send(text: String) { TerminalHost.send(text) }
    @Composable
    fun RowScope.Key(label: String, active: Boolean = false,
                     onClick: () -> Unit) {
        Box(Modifier.weight(1f).padding(horizontal = 2.dp, vertical = 3.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) Accent else Color(0xFF2A2A2A))
            .clickable { onClick() }
            .padding(vertical = 9.dp)
            .semantics { contentDescription = "Tombol terminal $label" },
            contentAlignment = Alignment.Center) {
            Text(label, color = Color(0xFFE8DFD0), fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, maxLines = 1)
        }
    }
    Column(Modifier.fillMaxWidth().background(Color(0xFF1C1C1C))) {
        Row(Modifier.fillMaxWidth()) {
            Key("ESC") { send("\u001B") }
            Key("☰", extra) { extra = !extra }
            Key("TAB") { send("\t") }
            Key("HOME") { send("\u001B[H") }
            Key("↑") { send("\u001B[A") }
            Key("END") { send("\u001B[F") }
            Key("PGUP") { send("\u001B[5~") }
        }
        Row(Modifier.fillMaxWidth()) {
            Key("⌨") { TerminalHost.toggleKeyboard(ctx) }
            Key("CTRL", ctrl) {
                ctrl = !ctrl; TerminalHost.ctrlSticky = ctrl }
            Key("ALT", alt) {
                alt = !alt; TerminalHost.altSticky = alt }
            Key("←") { send("\u001B[D") }
            Key("↓") { send("\u001B[B") }
            Key("→") { send("\u001B[C") }
            Key("PGDN") { send("\u001B[6~") }
        }
        if (extra) Row(Modifier.fillMaxWidth()) {
            Key("^C") { send("\u0003") }
            Key("^D") { send("\u0004") }
            Key("^Z") { send("\u001A") }
            Key("^L") { send("\u000C") }
            Key("DEL") { send("\u001B[3~") }
            Key("|") { send("|") }
            Key("~") { send("~") }
            Key("/") { send("/") }
            Key("-") { send("-") }
        }
    }
}
/** One shared PTY session for the whole app. Reopening the Terminal page
 *  attaches a fresh view to the same Ubuntu session instead of leaking a
 *  new PRoot process on every visit. */
class TerminalHost private constructor(private val ctx: Context) :
        TerminalViewClient, TerminalSessionClient {
    companion object {
        private val hosts = mutableListOf<TerminalHost>()
        var activeIndex by mutableStateOf(0)
        val sessionCount: Int get() = maxOf(hosts.size, 1)
        private val instance: TerminalHost?
            get() = hosts.getOrNull(activeIndex)
        fun newSession(context: Context) {
            hosts += TerminalHost(context.applicationContext)
            activeIndex = hosts.lastIndex
        }
        fun switchTo(index: Int) {
            if (index in hosts.indices) activeIndex = index
        }
        @Volatile var ctrlSticky = false
        @Volatile var altSticky = false
        fun send(text: String) { instance?.session?.write(text) }
        @Volatile var textSize = 24
        fun toggleKeyboard(context: Context) {
            val v = instance?.view ?: return
            v.requestFocus()
            (context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as InputMethodManager)
                .toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        }
        fun attach(context: Context): TerminalView {
            val app = context.applicationContext
            if (hosts.isEmpty()) hosts += TerminalHost(app)
            val host = hosts[activeIndex.coerceIn(hosts.indices)]
            val view = TerminalView(app, null)
            view.setTerminalViewClient(host)
            view.setTextSize(textSize)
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
        val shell = "/bin/bash"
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
    override fun onScale(scale: Float): Float {
        // Zoom cubit: ukuran teks terminal 12..48.
        val next = (textSize * scale).toInt().coerceIn(12, 48)
        if (next != textSize) {
            textSize = next
            view?.setTextSize(next)
        }
        return scale
    }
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
    override fun readControlKey() = ctrlSticky
    override fun readAltKey() = altSticky
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean {
        // CTRL/ALT lengket hanya untuk satu tombol berikutnya.
        ctrlSticky = false; altSticky = false
        return false
    }
    override fun onEmulatorSet() {}
    override fun onTextChanged(changedSession: TerminalSession?) { view?.onScreenUpdated() }
    override fun onTitleChanged(changedSession: TerminalSession?) {}
    override fun onSessionFinished(finishedSession: TerminalSession?) {
        // Shell sesi ini mati; sesi lain tetap jalan.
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

