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
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File
import kotlin.concurrent.thread

val Bg = Color(0xFF101410); val Panel = Color(0xFF1A201A); val Accent = Color(0xFFC8A165)
val TextMain = Color(0xFFF0EBDD); val TextDim = Color(0xFFB8B2A0)

class MainActivity : ComponentActivity() {
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Accent, background = Bg, surface = Panel,
                onBackground = TextMain, onSurface = TextMain, onPrimary = Bg)) {
                Surface(Modifier.fillMaxSize(), color = Bg) { App() }
            }
        }
    }
}

enum class Tab(val label: String) { Chat("Chat"), Agent("Agent"), Router("9Router"), Terminal("Terminal") }

@Composable
fun App() {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    var tab by remember { mutableStateOf(Tab.Chat) }
    var ubuntu by remember { mutableStateOf(Engine.installed(ctx)) }
    var log by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun append(line: String) { log = (log + "\n" + line).takeLast(12000) }
    fun runJob(block: () -> Unit) {
        if (busy) return; busy = true
        thread { try { block() } catch (e: Exception) { append("Error: ${e.message}") }
            busy = false; ubuntu = Engine.installed(ctx) }
    }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(16.dp)) {
            Text("Sandalwood Agent", style = MaterialTheme.typography.headlineMedium, color = Accent)
            Text(
                when {
                    !ubuntu -> "Ubuntu belum terpasang. Pasang dulu, sekitar 30 MB plus paket dasar."
                    Runtime.routerUp() -> "Ubuntu siap · 9Router jalan · agent: ${store.activeAgent}"
                    else -> "Ubuntu siap · 9Router belum jalan"
                }, color = TextDim)
            if (!ubuntu) {
                Spacer(Modifier.height(10.dp))
                Button(enabled = !busy, onClick = {
                    runJob {
                        val r = Engine.installUbuntu(ctx) { append(it) }
                        append(r.fold({ "Ubuntu selesai. Lanjut pasang 9Router dan Hermes di tab Agent." },
                            { "Gagal: ${it.message}" }))
                    }
                }) { Text(if (busy) "Memasang…" else "Pasang Ubuntu") }
            }
            if (log.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(log, fontFamily = FontFamily.Monospace, color = TextDim,
                    modifier = Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()))
            }
        }
        TabRow(selectedTabIndex = tab.ordinal, containerColor = Panel) {
            Tab.entries.forEach { t ->
                Tab(selected = tab == t, onClick = { tab = t }, text = { Text(t.label) })
            }
        }
        Box(Modifier.weight(1f)) {
            when (tab) {
                Tab.Chat -> ChatScreen(store, ubuntu, ::append)
                Tab.Agent -> AgentScreen(store, ubuntu, busy, ::append) { runJob(it) }
                Tab.Router -> RouterScreen(store, ubuntu, ::append) { runJob(it) }
                Tab.Terminal -> if (ubuntu) TerminalScreen() else EmptyText("Pasang Ubuntu dulu.")
            }
        }
    }
}

@Composable fun EmptyText(t: String) { Text(t, color = TextDim, modifier = Modifier.padding(16.dp)) }

@Composable
fun AgentScreen(store: Store, ubuntu: Boolean, busy: Boolean, append: (String) -> Unit, runJob: (() -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var model by remember { mutableStateOf(store.model) }
    var models by remember { mutableStateOf<List<String>>(emptyList()) }
    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
        Text("Agent", style = MaterialTheme.typography.titleLarge)
        Text("Satu agent aktif pada satu waktu. Hermes dan Antigravity CLI diunduh saat pertama dipilih, lalu otomatis diarahkan ke 9Router lokal.", color = TextDim)
        Spacer(Modifier.height(12.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Text("Hermes", style = MaterialTheme.typography.titleMedium)
                Text(if (Runtime.hermesInstalled(ctx)) "Terpasang" else "Belum terpasang", color = TextDim)
                Row {
                    Button(enabled = ubuntu && !busy, onClick = {
                        runJob {
                            if (Runtime.installRouter(ctx, append)) {
                                Runtime.startRouter(ctx, append)
                                if (Runtime.installHermes(ctx, append)) {
                                    Runtime.configureHermes(ctx, store.model, store.routerKey)
                                    store.activeAgent = "hermes"
                                    AgentService.start(ctx)
                                    append("Hermes aktif dan terkonfigurasi ke 9Router.")
                                } else append("Hermes gagal dipasang. Lihat log di atas.")
                            }
                        }
                    }) { Text("Pasang & aktifkan Hermes") }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Text("Antigravity CLI", style = MaterialTheme.typography.titleMedium)
                Text("Belum terbukti bisa diarahkan ke endpoint 9Router lokal. Pasang dan login dari Terminal, lalu aktifkan di sini; chat aplikasi tetap memakai Hermes sampai jalurnya terbukti.", color = TextDim)
                Button(enabled = ubuntu, onClick = { store.activeAgent = "antigravity"; append("Antigravity dipilih. Buka Terminal dan jalankan: agy") }) {
                    Text("Pilih Antigravity CLI")
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("Model", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(model, { model = it }, label = { Text("Model dari 9Router, contoh oc/...-free") },
            modifier = Modifier.fillMaxWidth())
        Row {
            Button(onClick = {
                store.model = model
                if (Runtime.hermesInstalled(ctx)) Runtime.configureHermes(ctx, model, store.routerKey)
                append("Model disimpan: $model")
            }) { Text("Simpan model") }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { thread { models = Runtime.fetchModels(); append("${models.size} model terbaca dari 9Router") } }) {
                Text("Baca dari 9Router")
            }
        }
        models.take(40).forEach { m ->
            Text(m, color = if (m == model) Accent else TextMain,
                modifier = Modifier.fillMaxWidth().clickable { model = m }.padding(vertical = 6.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text("Izin", style = MaterialTheme.typography.titleLarge)
        Text("Agent bisa mengakses penyimpanan HP di /root/phone setelah izin diberikan. 9Router hanya lokal, jangan di-tunnel ke publik.", color = TextDim)
        Row {
            OutlinedButton(onClick = {
                if (Build.VERSION.SDK_INT >= 30)
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${ctx.packageName}")))
            }) { Text("Izin penyimpanan") }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${ctx.packageName}")))
            }) { Text("Pengecualian baterai") }
        }
        Spacer(Modifier.height(8.dp))
        Button(enabled = ubuntu, onClick = { AgentService.start(ctx); append("Layanan latar belakang jalan") }) {
            Text("Jalankan di latar belakang")
        }
    }
}

@Composable
fun RouterScreen(store: Store, ubuntu: Boolean, append: (String) -> Unit, runJob: (() -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var up by remember { mutableStateOf(Runtime.routerUp()) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(12.dp)) {
            Button(enabled = ubuntu, onClick = {
                runJob {
                    if (Runtime.installRouter(ctx, append)) {
                        up = Runtime.startRouter(ctx, append)
                        AgentService.start(ctx)
                    }
                }
            }) { Text(if (up) "9Router jalan" else "Pasang & jalankan 9Router") }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { up = Runtime.routerUp() }) { Text("Cek ulang") }
        }
        Text("Sambungkan provider dan masukkan API key di dashboard ini. Key tidak lewat chat.",
            color = TextDim, modifier = Modifier.padding(horizontal = 12.dp))
        if (up) {
            AndroidView(factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = WebViewClient()
                    loadUrl("http://127.0.0.1:20128/dashboard")
                }
            }, modifier = Modifier.fillMaxSize())
        } else EmptyText("Dashboard muncul setelah 9Router jalan di port lokal 20128.")
    }
}

@Composable
fun ChatScreen(store: Store, ubuntu: Boolean, append: (String) -> Unit) {
    val ctx = LocalContext.current
    var sessions by remember { mutableStateOf(store.loadSessions()) }
    var currentId by remember { mutableStateOf(sessions.firstOrNull()?.id) }
    var input by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var pendingApproval by remember { mutableStateOf<String?>(null) }
    val current = sessions.firstOrNull { it.id == currentId }
    fun persist() { store.saveSessions(sessions); sessions = sessions.toList().toMutableList() }
    fun send(text: String, approve: Boolean) {
        val session = current ?: return
        if (!approve) {
            session.messages += ChatMessage("user", text)
            if (session.title == "Chat baru") session.title = text.take(40)
            persist()
        }
        working = true
        thread {
            AgentService.start(ctx)
            if (!Runtime.routerUp()) Runtime.startRouter(ctx, append)
            Runtime.configureHermes(ctx, store.model, store.routerKey)
            val history = session.messages.joinToString("\n\n") {
                (if (it.role == "user") "Pengguna: " else "Agent: ") + it.text
            }
            val prompt = "Kamu agent di Ubuntu di HP pengguna. Folder kerja /root/workspace. " +
                "Penyimpanan HP ada di /root/phone bila izin diberikan. " +
                "Perintah berbahaya butuh persetujuan pengguna; jangan jalankan tanpa izin.\n\n$history"
            val answer = Runtime.askHermes(ctx, prompt, approve) { }
            val needsApproval = !approve && (answer.contains("approval", true) ||
                answer.contains("denied", true) || answer.contains("persetujuan", true))
            session.messages += ChatMessage("agent",
                answer.ifBlank { "Agent tidak memberi jawaban. Cek 9Router, model, dan provider di tab 9Router." })
            store.saveSessions(sessions)
            working = false
            sessions = store.loadSessions()
            if (needsApproval) pendingApproval = text
            AgentService.notifyDone(ctx, answer.ifBlank { "Selesai tanpa jawaban" })
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(12.dp)) {
            Button(onClick = {
                val s = ChatSession(System.currentTimeMillis().toString(), "Chat baru")
                sessions = (listOf(s) + sessions).toMutableList(); currentId = s.id; persist()
            }) { Text("Chat baru") }
            Spacer(Modifier.width(8.dp))
            Text("Model: ${store.model.ifBlank { "belum dipilih" }}", color = TextDim)
        }
        LazyColumn(Modifier.heightIn(max = 110.dp).padding(horizontal = 12.dp)) {
            items(sessions, key = { it.id }) { s ->
                Text(s.title, color = if (s.id == currentId) Accent else TextMain,
                    modifier = Modifier.fillMaxWidth().clickable { currentId = s.id }.padding(vertical = 5.dp))
            }
        }
        if (current == null) {
            EmptyText(if (ubuntu) "Buat chat baru. Pastikan Hermes terpasang dan model dipilih di tab Agent."
                      else "Pasang Ubuntu dulu, lalu Hermes di tab Agent.")
        } else {
            LazyColumn(Modifier.weight(1f).padding(12.dp)) {
                items(current.messages) { m ->
                    Card(colors = CardDefaults.cardColors(
                        containerColor = if (m.role == "user") Color(0xFF2A3324) else Panel),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(if (m.role == "user") "Kamu" else "Agent", color = Accent)
                            Text(m.text)
                        }
                    }
                }
                if (working) item { Text("Agent bekerja…", color = TextDim) }
            }
            pendingApproval?.let { req ->
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3A2A1A)),
                    modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Perintah berbahaya tertahan", color = Accent)
                        Text("Agent meminta menjalankan perintah yang butuh persetujuan untuk permintaan ini:\n$req")
                        Row {
                            Button(onClick = { pendingApproval = null; send(req, true) }) { Text("Setujui") }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(onClick = { pendingApproval = null }) { Text("Tolak") }
                        }
                    }
                }
            }
            Row(Modifier.padding(12.dp)) {
                OutlinedTextField(input, { input = it }, placeholder = { Text("Tulis tugas untuk agent…") },
                    modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Button(enabled = ubuntu && !working && input.isNotBlank(),
                    onClick = { val t = input; input = ""; send(t, false) }) { Text("Kirim") }
            }
        }
    }
}

class TerminalHost(private val ctx: Context) : TerminalViewClient, TerminalSessionClient {
    val view = TerminalView(ctx, null)
    private val session: TerminalSession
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
        val env = arrayOf(
            "PROOT_LOADER=${File(Engine.nativeDir(ctx), "libproot-loader.so").absolutePath}",
            "PROOT_TMP_DIR=${Engine.prootTmpDir(ctx).absolutePath}",
            "HOME=/root", "USER=root", "LOGNAME=root", "HOSTNAME=sandalwood",
            "TERM=xterm-256color", "COLORTERM=truecolor", "TMPDIR=/tmp",
            "PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        session = TerminalSession(proot, ctx.filesDir.absolutePath, argv, env, 2000, this)
        view.setTerminalViewClient(this)
        view.setTextSize(24)
        view.setBackgroundColor(0xFF101410.toInt())
        view.attachSession(session)
        view.isFocusable = true; view.isFocusableInTouchMode = true
        view.post {
            view.requestFocus()
            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }
    override fun onScale(scale: Float) = scale
    override fun onSingleTapUp(e: MotionEvent?) {
        view.requestFocus()
        (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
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
    override fun onTextChanged(changedSession: TerminalSession?) { view.onScreenUpdated() }
    override fun onTitleChanged(changedSession: TerminalSession?) {}
    override fun onSessionFinished(finishedSession: TerminalSession?) {}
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

@Composable
fun TerminalScreen() {
    AndroidView(factory = { TerminalHost(it).view }, modifier = Modifier.fillMaxSize())
}
