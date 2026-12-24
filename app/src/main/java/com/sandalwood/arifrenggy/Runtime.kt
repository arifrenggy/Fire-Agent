package com.sandalwood.arifrenggy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class InstallStep(val label: String, var state: String = "menunggu")
/** Kemampuan model dari engine anggota 1 bila tersedia:
 *  tools/vision null = engine belum mengirim, UI memakai tebakan
 *  nama VisionModels untuk vision. free hanya untuk urutan,
 *  tidak pernah ditampilkan sebagai tulisan. */
data class ModelOption(val id: String, val free: Boolean,
                       val tools: Boolean? = null,
                       val vision: Boolean? = null,
                       val chat: Boolean? = null,
                       val limited: Boolean? = null,
                       val limitInfo: String = "")
data class InstallState(
    val running: Boolean = false,
    val steps: List<InstallStep> = defaultSteps(),
    val percent: Int = -1,
    val downloadText: String? = null,
    val error: String? = null,
    val done: Boolean = false,
    val log: List<String> = emptyList(),
) {
    fun toJson(): String = JSONObject()
        .put("stepStates", JSONArray(steps.map { it.state }))
        .put("percent", percent)
        .put("downloadText", downloadText ?: "")
        .put("error", error ?: "")
        .put("done", done)
        .put("log", JSONArray(log.takeLast(80))).toString()

    companion object {
        fun defaultSteps() = listOf(
            InstallStep("Mengunduh Ubuntu"),
            InstallStep("Memasang paket dasar"),
            InstallStep("Memasang mesin agent"),
            InstallStep("Memeriksa mesin"),
        )
        fun fromJson(text: String): InstallState = runCatching {
            val o = JSONObject(text)
            val states = o.getJSONArray("stepStates")
            // Versions up to 0.2.7 persisted five steps; the removed
            // gateway step sat at index 3, so the check step moves up.
            val mapped = if (states.length() == 5)
                listOf(0, 1, 2, 4).map { states.getString(it) }
            else List(states.length()) { states.getString(it) }
            val steps = defaultSteps().mapIndexed { i, st ->
                if (i < mapped.size) st.copy(state = mapped[i]) else st }
            InstallState(steps = steps, percent = o.optInt("percent", -1),
                downloadText = o.optString("downloadText").ifBlank { null },
                error = o.optString("error").ifBlank { null },
                done = o.optBoolean("done", false),
                log = o.optJSONArray("log")?.let { a ->
                    List(a.length()) { a.optString(it) } } ?: emptyList())
        }.getOrElse { InstallState() }
    }
}

/** Install orchestration for the popup. State survives leaving the screen
 *  and an app kill: progress is persisted to disk and the download resumes. */
object Installer {
    @Volatile var state = InstallState()
    @Volatile private var thread: Thread? = null
    @Volatile private var appCtx: Context? = null
    var listener: ((InstallState) -> Unit)? = null

    private fun persist() {
        val c = appCtx ?: return
        runCatching { File(c.filesDir, "install-state.json").writeText(state.toJson()) }
    }
    private fun update(s: InstallState) { state = s; persist(); listener?.invoke(s) }

    /** One install log line, kept in state so the popup's Lihat log button
     *  shows the real process output and it survives an app kill. */
    fun log(line: String) {
        val clean = line.trim().take(240)
        if (clean.isBlank() || state.log.lastOrNull() == clean) return
        update(state.copy(log = (state.log + clean).takeLast(80)))
    }

    /** Last persisted progress, so reopening shows where the install stood. */
    fun restore(c: Context): InstallState {
        appCtx = c.applicationContext
        if (thread == null) {
            val f = File(c.filesDir, "install-state.json")
            if (f.exists()) state = InstallState.fromJson(f.readText())
        }
        return state
    }
    private fun step(index: Int, value: String, percent: Int = state.percent,
                     downloadText: String? = state.downloadText) {
        val steps = state.steps.mapIndexed { i, st ->
            if (i == index) st.copy(state = value) else st }
        update(state.copy(steps = steps, percent = percent, downloadText = downloadText))
    }

    fun start(c: Context) {
        if (state.running) return
        appCtx = c.applicationContext
        AgentService.start(c)
        // Start from fresh steps: each one is re-checked against the disk, so
        // ticks from an earlier run are never shown before they are verified.
        update(InstallState(running = true))
        thread = Thread {
            try {
                if (!Engine.installed(c)) {
                    step(0, "berjalan", 0)
                    AgentService.notifyProgress(c, "Mengunduh Ubuntu…", 0)
                    val result = Engine.installUbuntu(c, { line ->
                        log(line)
                        if (line.contains("paket dasar")) step(1, "berjalan")
                    }, { done, total, pct ->
                        val mbText = if (pct >= 0) null
                            else String.format("%.1f MB", done / 1048576.0)
                        step(0, "berjalan", pct, mbText)
                        AgentService.notifyProgress(c,
                            if (pct >= 0) "Mengunduh Ubuntu… $pct%"
                            else "Mengunduh Ubuntu… $mbText", pct)
                    })
                    result.getOrThrow()
                    step(0, "selesai", 100); step(1, "selesai")
                } else {
                    step(0, "selesai", 100)
                    if (!Engine.basePackagesReady(c)) {
                        step(1, "berjalan")
                        check(Engine.ensureBasePackages(c) { log(it) }) {
                            "Paket dasar gagal dipasang. Periksa koneksi lalu coba lagi." }
                    }
                    step(1, "selesai")
                }
                step(2, "berjalan")
                AgentService.notifyProgress(c, "Memasang mesin agent…", -1)
                check(Engine.installEngine(c) { log(it) }) { "Mesin agent gagal dipasang." }
                step(2, "selesai")
                step(3, "berjalan")
                check(Runtime.startEngine(c) { log(it) }) { "Mesin terpasang tetapi belum menjawab." }
                step(3, "selesai")
                log("Mesin siap")
                update(state.copy(running = false, done = true, error = null))
                // The ongoing progress notification must not outlive
                // the install and stack stale under the done one.
                AgentService.clearProgress(c)
                AgentService.notifyDone(c, "Mesin siap. Atur provider dan model di Pengaturan.")
            } catch (e: Exception) {
                val steps = state.steps.map {
                    if (it.state == "berjalan") it.copy(state = "gagal") else it }
                log("Gagal: ${e.message ?: "Install gagal"}")
                update(state.copy(running = false, steps = steps,
                    error = e.message ?: "Install gagal"))
                AgentService.clearProgress(c)
                AgentService.notifyDone(c, "Install mesin gagal: ${e.message}")
            }
        }.apply { start() }
    }

    fun cancel() { Engine.installCancelled = true }
}

data class EngineHealth(
    val version: String,
    val uptimeSeconds: Long = 0,
    val activeRuns: Int = 0,
    val logPath: String = "/root/.fire-agent/agent.log",
)

/** Heartbeat state shown in Chat and Pengaturan. Updated by the
 *  foreground service monitor, never guessed by the UI. */
object HeartbeatState {
    var status by mutableStateOf("belum diperiksa")
    var healthy by mutableStateOf(false)
    var version by mutableStateOf("")
    var uptimeSeconds by mutableStateOf(0L)
    var activeRuns by mutableStateOf(0)
    var restarts by mutableStateOf(0)
    var lastCheckAt by mutableStateOf(0L)

    fun checked(health: EngineHealth?) {
        lastCheckAt = System.currentTimeMillis()
        healthy = health?.version == Engine.ENGINE_VERSION
        version = health?.version ?: ""
        uptimeSeconds = health?.uptimeSeconds ?: 0
        activeRuns = health?.activeRuns ?: 0
        status = when {
            healthy -> "jalan"
            health != null -> "versi lama ${health.version}, direstart"
            else -> "tidak menjawab, direstart otomatis"
        }
    }
}

/** Bridge client to the single Fire Engine process on localhost. */
object Runtime {
    const val ENGINE_PORT = 20129
    @Volatile var engineProcess: Process? = null

    /** Full heartbeat answer, or null when no engine answers. */
    fun engineHealth(): EngineHealth? = runCatching {
        val conn = URL("http://127.0.0.1:$ENGINE_PORT/health")
            .openConnection() as HttpURLConnection
        conn.connectTimeout = 1200; conn.readTimeout = 1200
        if (conn.responseCode != 200) return null
        val o = JSONObject(conn.inputStream.bufferedReader().readText())
        val version = o.optString("version")
        if (version.isBlank()) return null
        EngineHealth(version, o.optLong("uptimeSeconds"),
            o.optInt("activeRuns"),
            o.optString("logPath", "/root/.fire-agent/agent.log"))
    }.getOrNull()

    fun engineVersion(): String? = engineHealth()?.version

    fun engineUp(): Boolean = engineVersion() != null

    // Synchronized: heartbeat, chat, installer, and settings can all ask
    // for the engine at once; only one start/restart may run at a time.
    @Synchronized
    fun startEngine(c: Context, onLine: (String) -> Unit): Boolean {
        // Sync first, even when the engine already answers: returning
        // early here is why a once-failed sync never retried and the
        // agent found folders without config/session/cache files.
        if (Engine.installed(c)) {
            val failures = Engine.syncAgentFiles(c)
            if (failures.isNotEmpty())
                onLine("Sinkron file agent gagal: " +
                    failures.joinToString("; "))
        }
        val answering = engineVersion()
        if (answering == Engine.ENGINE_VERSION) return true
        if (answering != null) {
            // An older engine is still answering after an update: the new
            // engine.py on disk is not what runs (audit high 3). Write
            // the current engine to disk first, then stop the old
            // process and start the current one instead of trusting
            // "healthy". Seen on the phone: APK 0.3.6, running engine
            // and version file still 0.3.4.
            onLine("Mesin versi $answering masih jalan; direstart ke ${Engine.ENGINE_VERSION}…")
            if (Engine.installed(c) && Engine.basePackagesReady(c))
                Engine.installEngine(c) { onLine(it) }
            stopEngineProcess(c)
            repeat(20) { if (!engineUp()) return@repeat; Thread.sleep(500) }
            if (engineUp()) { onLine("Mesin lama tidak mau berhenti"); return false }
        }
        if (!Engine.engineReady(c)) {
            // Self-heal after an app update: Ubuntu is there but the
            // engine files are still the previous version's.
            if (Engine.installed(c) && Engine.basePackagesReady(c))
                Engine.installEngine(c) { onLine(it) }
            if (!Engine.engineReady(c)) {
                onLine("Mesin belum terpasang"); return false
            }
        }
        Engine.syncAgentFiles(c)
        return runCatching {
            val store = Store(c)
            // Only the public approval key travels through the
            // environment. The bridge token goes over stdin, consumed
            // by the engine at startup and never readable from
            // /proc/<pid>/environ by the agent's terminal.
            val p = Engine.shell(c, "exec python3 /root/sandalwood/engine.py",
                mapOf(
                    "SANDALWOOD_APPROVAL_PUBKEY" to ApprovalKey.publicKeyBase64(),
                    "FIRE_AGENT_VERSION" to Engine.ENGINE_VERSION,
                    "FIRE_AGENT_MODE" to
                        if (store.backgroundMode) "background" else "chat",
                    "FIRE_AGENT_HOME" to "/root/.fire-agent",
                    "FIRE_AGENT_WORKSPACE" to store.workingDirectory,
                    "FIRE_AGENT_WORKING_DIRECTORY" to store.workingDirectory,
                    "FIRE_AGENT_CONFIG" to "/root/.fire-agent/config.yaml",
                    "FIRE_AGENT_SESSION_DIR" to "/root/.fire-agent/session",
                    "FIRE_AGENT_PLUGINS_DIR" to "/root/.fire-agent/plugins",
                    "FIRE_AGENT_CACHE" to "/root/.fire-agent/cache.json",
                    "FIRE_AGENT_LOG" to "/root/.fire-agent/agent.log",
                    "FIRE_AGENT_VERSION_FILE" to "/etc/fire_agent_version",
                    "FIRE_AGENT_TOOL_TIMEOUT" to
                        store.toolTimeoutSeconds.toString(),
                    "FIRE_AGENT_APPROVAL_TIMEOUT" to
                        store.approvalTimeoutSeconds.toString(),
                    "FIRE_AGENT_PROVIDER_TIMEOUT" to
                        store.providerTimeoutSeconds.toString(),
                    "FIRE_AGENT_MAX_STEPS" to store.maxSteps.toString(),
                    "FIRE_AGENT_CACHE_ENABLED" to
                        store.cacheEnabled.toString(),
                    "FIRE_AGENT_CACHE_TTL" to
                        store.cacheTtlSeconds.toString(),
                    "FIRE_AGENT_MEMORY" to "/root/.fire-agent/memory.json",
                    "FIRE_AGENT_SCHEDULES" to
                        "/root/.fire-agent/schedules.json",
                    "FIRE_AGENT_PHONE_STATUS" to
                        "/root/.fire-agent/phone_status.json",
                    "FIRE_AGENT_SKILLS_DIR" to "/root/.fire-agent/skills",
                    "FIRE_AGENT_MEMORY_MD" to "/root/.fire-agent/MEMORY.md",
                    "FIRE_AGENT_USER_MD" to "/root/.fire-agent/USER.md",
                    "FIRE_AGENT_PROCESSES" to
                        "/root/.fire-agent/processes.json",
                    "FIRE_AGENT_TODO" to "/root/.fire-agent/todo.json",
                    "FIRE_AGENT_CHECKPOINT_DIR" to
                        "/root/.fire-agent/checkpoints",
                    "FIRE_AGENT_ALLOWED_DOMAINS" to store.allowedDomains
                        .lines().map { it.trim() }
                        .filter { it.isNotEmpty() }.joinToString(","),
                ))
            engineProcess = p
            p.outputStream.use { it.write((store.bridgeToken + "\n").toByteArray()) }
            Thread { runCatching { p.inputStream.bufferedReader().forEachLine { } } }.start()
            repeat(30) { if (engineVersion() == Engine.ENGINE_VERSION) return true; Thread.sleep(500) }
            onLine("Mesin belum menjawab setelah 15 detik")
            false
        }.getOrElse { onLine("Mesin gagal start: ${it.message}"); false }
    }

    /** True for the engine's own command line in /proc. Narrow on
     *  purpose: only our extracted engine path, never a user script
     *  that happens to share the file name. */
    fun isEngineCmdline(cmdline: String): Boolean =
        cmdline.replace('\u0000', ' ').contains("sandalwood/engine.py")

    /** Stop the engine process, including one started by an earlier app
     *  process whose Process handle is gone. An app update orphans the
     *  old engine: it keeps answering on the port with the old version
     *  (seen on the phone: version file 0.3.4 under APK 0.3.6, so the
     *  approval poll endpoint did not exist in the running engine).
     *  Kill it from the app side by scanning /proc for its command
     *  line (same uid), with PRoot pkill as a second route. */
    fun stopEngineProcess(c: Context) {
        runCatching { engineProcess?.destroy() }
        engineProcess = null
        runCatching {
            java.io.File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == android.os.Process.myPid()) return@forEach
                val cmdline = runCatching {
                    java.io.File(dir, "cmdline").readText() }.getOrNull()
                    ?: return@forEach
                if (isEngineCmdline(cmdline))
                    android.os.Process.killProcess(pid)
            }
        }
        runCatching {
            Engine.shell(c, "pkill -f '[e]ngine.py' || true")
                .inputStream.bufferedReader().readText()
        }
    }

    /** Deterministic approval-dialog proof without the model: asks
     *  the engine to create a real pending approval; the heartbeat
     *  poll then shows the global dialog within about 2 seconds. */
    fun testApproval(c: Context): Result<String> = runCatching {
        if (!startEngine(c) {}) error("Mesin belum jalan")
        val r = post(c, "/approval-test", JSONObject())
        if (!r.optBoolean("ok")) error("Mesin menolak uji persetujuan")
        r.optString("requestId")
    }

    /** Deterministic file/terminal proof without the model: the
     *  engine writes, reads, edits, lists, searches, runs a terminal
     *  echo, and deletes a scratch file in the workspace. Separates
     *  "engine tools broken" from "model never called a tool". */
    fun testTools(c: Context): Result<String> = runCatching {
        if (!startEngine(c) {}) error("Mesin belum jalan")
        val r = post(c, "/tool-test", JSONObject()
            .put("workingDirectory", Store(c).workingDirectory))
        val steps = r.optJSONArray("steps") ?: JSONArray()
        val lines = List(steps.length()) { i ->
            val step = steps.getJSONObject(i)
            (if (step.optBoolean("ok")) "✓ " else "✗ ") +
                step.optString("name") + ": " + step.optString("detail")
        }
        (if (r.optBoolean("ok"))
            "Uji tool file & terminal LULUS di mesin " +
                r.optString("version") + ":\n"
         else "Uji tool file & terminal GAGAL:\n") +
            lines.joinToString("\n")
    }

    data class CatalogPlugin(
        val name: String, val file: String, val description: String,
        val installed: Boolean, val matchesCatalog: Boolean)

    /** Bundled plugin catalog from the engine (single source of
     *  truth). The user tapping Pasang/Hapus in Pengaturan is the
     *  consent; the agent's plugin_catalog tool needs the card. */
    fun pluginCatalog(c: Context): Result<List<CatalogPlugin>> =
        runCatching {
            if (!startEngine(c) {}) error("Mesin belum jalan")
            val r = post(c, "/plugin-catalog",
                JSONObject().put("action", "list"))
            val arr = r.optJSONArray("catalog") ?: JSONArray()
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                CatalogPlugin(o.optString("name"), o.optString("file"),
                    o.optString("description"),
                    o.optBoolean("installed"),
                    o.optBoolean("installedMatchesCatalog"))
            }
        }

    fun pluginCatalogChange(c: Context, action: String,
                            name: String): Result<String> = runCatching {
        if (!startEngine(c) {}) error("Mesin belum jalan")
        val r = post(c, "/plugin-catalog",
            JSONObject().put("action", action).put("name", name))
        if (!r.optBoolean("ok"))
            error(r.optString("error", "Katalog plugin menolak"))
        if (action == "install")
            "Plugin katalog $name terpasang (${r.optString("file")}). " +
                "Menjalankannya tetap meminta persetujuanmu."
        else "Plugin katalog $name dihapus."
    }

    // Approved android_ui requests can arrive twice (SSE event plus
    // the 2-second poll); each id executes exactly once.
    private val androidUiSeen =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Execute one approved screen action and report the result to
     *  the waiting engine tool call. Runs on its own thread because
     *  screenshot/gesture wait on Android callbacks. */
    fun executeAndroidUi(c: Context, id: String, action: String,
                         args: JSONObject) {
        if (id.isBlank() || !androidUiSeen.add(id)) return
        if (androidUiSeen.size > 200) androidUiSeen.clear()
        Thread {
            val result = runCatching {
                AndroidUiBridge.execute(c, action, args)
            }.getOrElse { "Aksi layar gagal: ${it.message}" }
            runCatching {
                post(c, "/android-ui-result",
                    JSONObject().put("id", id).put("result", result))
            }
        }.apply { isDaemon = true; start() }
    }

    /** Poll fallback for approved screen actions, mainly background
     *  runs whose SSE events have no listener. */
    fun pollAndroidUi(c: Context) {
        val pending = runCatching {
            val conn = URL("http://127.0.0.1:$ENGINE_PORT/android-ui-pending")
                .openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 1200; conn.readTimeout = 1200
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Sandalwood-Token",
                Store(c).bridgeToken)
            conn.doOutput = true
            conn.outputStream.use { it.write("{}".toByteArray()) }
            if (conn.responseCode != 200) return
            JSONObject(conn.inputStream.bufferedReader().readText())
                .optJSONArray("pending") ?: JSONArray()
        }.getOrNull() ?: return
        for (i in 0 until pending.length()) {
            val item = pending.optJSONObject(i) ?: continue
            executeAndroidUi(c, item.optString("id"),
                item.optString("action"),
                item.optJSONObject("args") ?: JSONObject())
        }
    }

    /** Settings saved in the app (or approved from the agent): rewrite
     *  config.yaml and tell the running engine to reload it with
     *  SIGUSR1, no restart needed. */
    fun reloadConfig(c: Context): List<String> {
        val failures = Engine.syncAgentFiles(c, force = true)
        runCatching {
            Engine.shell(c, "pkill -USR1 -f '[e]ngine.py' || true")
                .inputStream.bufferedReader().readText()
        }
        return failures
    }

    private fun post(c: Context, path: String, body: JSONObject): JSONObject {
        val conn = URL("http://127.0.0.1:$ENGINE_PORT$path")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 5000; conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("X-Sandalwood-Token", Store(c).bridgeToken)
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.readText() ?: "{}"
        return JSONObject(text)
    }

    fun fetchModels(c: Context, provider: String, key: String): Result<List<ModelOption>> =
        runCatching {
            if (!startEngine(c) {}) error("Mesin belum jalan")
            val r = post(c, "/models",
                JSONObject().put("provider", provider).put("key", key))
            if (r.has("error")) error(r.getString("error"))
            val arr = r.getJSONArray("models")
            List(arr.length()) { i ->
                val item = arr.get(i)
                if (item is JSONObject) {
                    val o = item as JSONObject
                    val caps = o.optJSONArray("capabilities")
                    fun cap(name: String): Boolean? {
                        if (o.has(name)) return o.optBoolean(name)
                        if (caps == null) return null
                        for (j in 0 until caps.length())
                            if (caps.optString(j) == name) return true
                        return false
                    }
                    ModelOption(o.getString("id"),
                        o.optBoolean("free", false),
                        tools = cap("tools") ?: cap("tool")
                            ?: cap("supports_tools"),
                        vision = cap("vision")
                            ?: cap("supports_vision"),
                        chat = cap("chat") ?: cap("supports_chat"),
                        limited = o.optJSONObject("usage")
                            ?.optString("state")?.let { it == "limited" }
                            ?: if (o.has("limited"))
                                o.optBoolean("limited")
                            else if (o.has("rate_limited"))
                                o.optBoolean("rate_limited") else null,
                        limitInfo = o.optJSONObject("usage")?.let { u ->
                            val state = u.optString("state", "unknown")
                            val rem = u.opt("remainingRequests")
                            when {
                                state == "limited" -> "limit"
                                rem != null && rem != JSONObject.NULL ->
                                    "sisa $rem"
                                state == "ok" -> "tersedia"
                                else -> "belum ada data"
                            }
                        } ?: o.optString("limitInfo")
                            .ifBlank { o.optString("limit_info") }
                            .ifBlank { "belum ada data" })
                } else {
                    // Older engine builds return plain ids.
                    ModelOption(item.toString(), false)
                }
            }
        }

    fun approve(c: Context, requestId: String, approvalId: String,
                approved: Boolean): Result<Unit> =
        approve(c, requestId, approvalId,
            if (approved) ApprovalDecision.ONCE else ApprovalDecision.REJECT)

    /** Kirim keputusan persetujuan dan periksa hasilnya (U2): gagal
     *  kirim tidak boleh hilang diam-diam. Ditandatangani kunci
     *  Keystore; lingkup izin ikut ditandatangani (v2). */
    fun approve(c: Context, requestId: String, approvalId: String,
                decision: ApprovalDecision,
                reason: String = ""): Result<Unit> = runCatching {
        val body = JSONObject().put("requestId", requestId)
            .put("approvalId", approvalId).put("approved", decision.approved)
            .put("decision", decision.wire)
        if (decision == ApprovalDecision.TELL)
            body.put("reason", reason.trim())
        body.put("signature", ApprovalKey.sign(
            requestId, approvalId, decision, reason))
        val r = post(c, "/approve", body)
        if (r.has("error")) error(r.getString("error"))
        Unit
    }

    /** First approval the engine is still waiting on, or null.
     *  Poll fallback so the dialog does not depend on one SSE event
     *  reaching the UI; decisions still go through signed /approve. */
    fun pendingApproval(c: Context): Pair<String, Approval>? = runCatching {
        // Short timeouts: this runs on the heartbeat monitor thread
        // every 2 seconds and must never stall it.
        val conn = URL("http://127.0.0.1:$ENGINE_PORT/approvals")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 1200; conn.readTimeout = 1200
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("X-Sandalwood-Token", Store(c).bridgeToken)
        conn.doOutput = true
        conn.outputStream.use { it.write("{}".toByteArray()) }
        if (conn.responseCode != 200) return null
        val r = JSONObject(conn.inputStream.bufferedReader().readText())
        val pending = r.optJSONArray("pending") ?: return null
        if (pending.length() == 0) return null
        val first = pending.getJSONObject(0)
        val requestId = first.optString("requestId")
        val id = first.optString("id")
        if (requestId.isBlank() || id.isBlank()) return null
        requestId to Approval(id, first.optString("command"))
    }.getOrNull()

    @Volatile private var activeChat: HttpURLConnection? = null
    @Volatile private var activeRequestId: String = ""
    @Volatile private var stopRequested: String = ""

    fun stop(c: Context, requestId: String) {
        stopRequested = requestId
        runCatching { post(c, "/stop", JSONObject().put("requestId", requestId)) }
        // Also drop the stream itself: if the provider call is hanging,
        // the engine may not reach its next stop check for a long time,
        // and the user must get the send button back now.
        if (activeRequestId == requestId) activeChat?.disconnect()
    }

    data class Approval(val id: String, val command: String)

    /** One visible tool call card in chat: start, then result. */
    data class ToolCall(val id: String, val name: String,
                        val summary: String, val running: Boolean = true,
                        val ok: Boolean = true, val result: String = "",
                        val durationMs: Long = 0)

    /** Persisted form of visible tool cards in a session.
     *
     *  Summary and result lines are each prefixed (S| / R|) so a
     *  multi-line command, blank lines, header-looking output lines,
     *  status, and duration all round-trip exactly when the session
     *  is reopened. The old form (summary on the header line, result
     *  indented two spaces) is still read by [parseToolCalls]. */
    fun formatToolCalls(calls: List<ToolCall>): String =
        calls.joinToString("\n") { call ->
            val mark = when {
                call.running -> "…"
                call.ok -> "✓"
                else -> "✗"
            }
            buildString {
                append("$mark ${call.name}")
                if (call.durationMs > 0)
                    append("\n  D| ${call.durationMs}")
                if (call.summary.isNotEmpty())
                    call.summary.split("\n").forEach { line ->
                        append("\n  S|")
                        if (line.isNotEmpty()) append(" $line")
                    }
                if (call.result.isNotEmpty())
                    call.result.split("\n").forEach { line ->
                        append("\n  R|")
                        if (line.isNotEmpty()) append(" $line")
                    }
            }
        }

    /** Inverse of [formatToolCalls]: persisted cards render as one
     *  collapsible row per call again, not one open text blob. The
     *  previous form (inline summary, two-space indented result) and
     *  unparseable legacy text stay readable. */
    fun parseToolCalls(text: String): List<ToolCall> {
        val calls = mutableListOf<ToolCall>()
        var name = ""; var ok = true; var running = false
        var durationMs = 0L
        val summary = StringBuilder()
        val result = StringBuilder()
        var summaryLines = 0; var resultLines = 0
        fun appendLine(target: StringBuilder, count: Int, line: String) {
            if (count > 0) target.append('\n')
            target.append(line)
        }
        fun flush() {
            if (name.isEmpty()) return
            calls += ToolCall("saved-${calls.size}", name,
                summary.toString(), running = running, ok = ok,
                result = result.toString(), durationMs = durationMs)
            name = ""; durationMs = 0
            summary.setLength(0); result.setLength(0)
            summaryLines = 0; resultLines = 0
        }
        for (line in text.lines()) {
            val head = Regex("^([✓✗…]) (\\S+)(?: (.*))?$").find(line)
            when {
                line.startsWith("  D| ") && name.isNotEmpty() ->
                    durationMs = line.drop(5).trim().toLongOrNull() ?: 0
                line.startsWith("  S|") && name.isNotEmpty() -> {
                    appendLine(summary, summaryLines,
                        line.drop(4).removePrefix(" "))
                    summaryLines++
                }
                line.startsWith("  R|") && name.isNotEmpty() -> {
                    appendLine(result, resultLines,
                        line.drop(4).removePrefix(" "))
                    resultLines++
                }
                head != null -> {
                    flush()
                    running = head.groupValues[1] == "…"
                    ok = head.groupValues[1] != "✗"
                    name = head.groupValues[2]
                    val inline = head.groupValues[3]
                    if (inline.isNotEmpty()) {
                        appendLine(summary, summaryLines, inline)
                        summaryLines++
                    }
                }
                line.startsWith("  ") && name.isNotEmpty() -> {
                    // Old form: result lines indented two spaces.
                    appendLine(result, resultLines, line.drop(2))
                    resultLines++
                }
                line.isNotBlank() -> {
                    if (name.isEmpty()) {
                        name = "tool"
                        appendLine(summary, summaryLines, line)
                        summaryLines++
                    } else {
                        appendLine(result, resultLines, line)
                        resultLines++
                    }
                }
                name.isNotEmpty() && resultLines > 0 -> {
                    // Blank line inside an old-form result.
                    appendLine(result, resultLines, "")
                    resultLines++
                }
            }
        }
        // An old-form result may end with blank lines that were only
        // separators; the new R| form preserves them exactly above.
        flush()
        return calls
    }

    /** Streams one chat run. Callbacks run on the calling thread.
     *  requestId comes from the caller so Stop works from the first second. */
    fun chat(c: Context, store: Store, history: List<ChatMessage>, requestId: String,
             sessionId: String = "",
             onDelta: (String) -> Unit, onNote: (String) -> Unit,
             onApproval: (String, Approval) -> Unit,
             onSettingsChange: (String, Any?) -> Unit = { _, _ -> },
             onNotify: (String, String) -> Unit = { _, _ -> },
             onTool: (ToolCall) -> Unit = {}
    ): Result<String> = runCatching {
        if (!startEngine(c) { onNote(it) }) error("Mesin belum jalan. Periksa Pengaturan > Mesin.")
        val messages = JSONArray()
        // Persisted tool-call cards go back as grounded engine
        // records, clearly marked, so the model sees which tools
        // really ran and what they returned. Sending only its own
        // past claims taught it to narrate instead of calling tools
        // (the Laravel files that were "edited" only in chat).
        history.forEach { m ->
            if (m.role == "tool") {
                messages.put(JSONObject().put("role", "system")
                    .put("content",
                        "[Catatan mesin internal, jangan pernah " +
                        "dikutip/ditampilkan ke pengguna: tool yang " +
                        "benar-benar dijalankan pada giliran " +
                        "sebelumnya]\n" + m.text))
            } else {
                messages.put(JSONObject()
                    .put("role", if (m.role == "user") "user" else "assistant")
                    .put("content", m.text))
            }
        }
        val body = JSONObject().put("requestId", requestId)
            .put("sessionId", sessionId)
            .put("system", SystemPrompt.TEXT)
            .put("settings", store.settingsSnapshot())
            .put("messages", messages).put("routes", store.routes())
        val conn = URL("http://127.0.0.1:$ENGINE_PORT/chat")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 5000; conn.readTimeout = 0
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Connection", "close")
        conn.setRequestProperty("X-Sandalwood-Token", store.bridgeToken)
        conn.doOutput = true
        activeChat = conn; activeRequestId = requestId
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            check(conn.responseCode == 200) { "Mesin menolak chat (${conn.responseCode})" }
            var failure: String? = null
            var finished = false
            // Stop reading at the done/error event instead of waiting for
            // EOF: a keep-alive stream may stay open after the answer is
            // complete, which left the stop button stuck on screen.
            conn.inputStream.bufferedReader().use { reader ->
                while (!finished) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val event = runCatching {
                        JSONObject(line.removePrefix("data:").trim()) }
                        .getOrNull() ?: continue
                    when (event.optString("type")) {
                        "delta" -> onDelta(event.optString("text"))
                        "note" -> onNote(event.optString("text"))
                        "tool" -> Unit // replaced by structured cards
                        "tool_call" -> onTool(ToolCall(
                            id = event.optString("id"),
                            name = event.optString("name"),
                            summary = event.optString("summary")))
                        "tool_result" -> onTool(ToolCall(
                            id = event.optString("id"),
                            name = event.optString("name"),
                            summary = "",
                            running = false,
                            ok = event.optBoolean("ok", true),
                            result = event.optString("result"),
                            durationMs = event.optLong("durationMs")))
                        "approval" -> onApproval(requestId,
                            Approval(event.optString("id"), event.optString("command")))
                        "settings_change" -> onSettingsChange(
                            event.optString("key"), event.opt("value"))
                        "notify" -> onNotify(event.optString("title"),
                            event.optString("text"))
                        "android_ui_request" -> executeAndroidUi(c,
                            event.optString("id"),
                            event.optString("action"),
                            event.optJSONObject("args") ?: JSONObject())
                        "error" -> { failure = event.optString("text"); finished = true }
                        "done" -> finished = true
                    }
                }
            }
            if (stopRequested == requestId) {
                onNote("Dihentikan pengguna.")
                return@runCatching requestId
            }
            failure?.let { error(it) }
            requestId
        } catch (e: Exception) {
            if (stopRequested == requestId) {
                onNote("Dihentikan pengguna.")
                requestId
            } else throw e
        } finally {
            if (activeRequestId == requestId) { activeChat = null; activeRequestId = "" }
            if (stopRequested == requestId) stopRequested = ""
            conn.disconnect()
        }
    }
}

/**
 * One-time removal of the separate gateway process that versions up to
 * 0.2.7 installed (9Router plus its data and stored secrets). Provider
 * and model features stay, imitated natively in the app and engine;
 * only the extra install and process go. Node.js itself is kept: it is
 * a general runtime the agent may use, not part of the gateway.
 */
object LegacyGatewayCleanup {
    /** Shell that stops only processes belonging to the removed
     *  package (matched by command line or working directory), then
     *  deletes the package, its launcher link, and its data folder.
     *  The name is assembled from fragments so this shell's own
     *  command line never matches itself. */
    val script: String = """
        q=9rou; q=${'$'}{q}ter
        pkg=/usr/local/lib/node_modules/${'$'}q
        stop_legacy() {
          for d in /proc/[0-9]*; do
            cmd=${'$'}(tr '\0' ' ' < "${'$'}d/cmdline" 2>/dev/null)
            cwd=${'$'}(readlink "${'$'}d/cwd" 2>/dev/null)
            case "${'$'}cmd|${'$'}cwd" in
              *"/node_modules/${'$'}q/"*|*"/bin/${'$'}q"*|*"/.${'$'}q/"*|*"custom-server.js|${'$'}pkg/app"*)
                kill "-${'$'}1" "${'$'}{d#/proc/}" 2>/dev/null || true ;;
            esac
          done
        }
        stop_legacy TERM
        sleep 1
        stop_legacy KILL
        rm -rf "${'$'}pkg" "/root/.${'$'}q"
        rm -f "/usr/local/bin/${'$'}q"
        test ! -e "${'$'}pkg" && test ! -e "/root/.${'$'}q"
    """.trimIndent()

    fun run(c: Context): Boolean {
        val store = Store(c)
        if (store.legacyGatewayRemoved) return true
        if (Engine.installed(c) && !Engine.runShell(c, script) {}) return false
        store.clearLegacyGatewayPrefs()
        store.legacyGatewayRemoved = true
        return true
    }
}

/**
 * Notification identity policy. One fixed id per kind, so a newer
 * notification replaces the older instead of stacking; agent-sent
 * notifications rotate through a small slot ring so at most five can
 * sit in the shade, oldest replaced first. Every transient kind is
 * also cancelled explicitly when its event ends (approval decided,
 * install finished) and carries a timeout as a backstop, so nothing
 * stale survives its own event.
 */
object NotificationIds {
    const val FOREGROUND = 1
    const val DONE = 2
    const val PROGRESS = 4
    const val APPROVAL = 5
    const val AGENT_BASE = 100
    const val AGENT_SLOTS = 5
    fun agentSlot(counter: Int): Int =
        AGENT_BASE + ((counter % AGENT_SLOTS) + AGENT_SLOTS) % AGENT_SLOTS
}

/**
 * Recurring schedules created by the agent's schedule tool (after the
 * user's approval card) in /root/.fire-agent/schedules.json. The
 * heartbeat monitor calls check() every cycle; a due schedule is
 * claimed by advancing nextRunAt in the file before it runs, so it
 * can never fire twice, then runs as a normal chat in a new session
 * and reports through the done notification. If a chat is already
 * working, the schedule is deferred five minutes instead of lost.
 * Honest limit: Android may kill the app process; schedules then run
 * late on next open, never silently duplicated.
 */
object Scheduler {
    @Volatile private var running = false

    private fun schedulesFile(c: Context) =
        File(Engine.rootfs(c), "root/.fire-agent/schedules.json")

    fun check(c: Context) {
        if (running || !Engine.installed(c)) return
        val file = schedulesFile(c)
        if (!file.exists()) return
        val schedules = runCatching { JSONArray(file.readText()) }
            .getOrNull() ?: return
        val now = System.currentTimeMillis() / 1000
        var due: JSONObject? = null
        for (i in 0 until schedules.length()) {
            val s = schedules.optJSONObject(i) ?: continue
            if (ScheduleLogic.isDue(s.optBoolean("enabled", false),
                    s.optLong("nextRunAt", 0), now)) { due = s; break }
        }
        val schedule = due ?: return
        if (ChatRunState.working || ChatRunState.backgroundWorking) {
            schedule.put("nextRunAt", now + 300)
            runCatching { file.writeText(schedules.toString(2) + "\n") }
            return
        }
        val interval = if (schedule.isNull("intervalMinutes")) null
            else schedule.optInt("intervalMinutes")
        val daily = if (schedule.isNull("dailyTime")) null
            else schedule.optString("dailyTime")
        val cron = schedule.optString("cron", "")
        val oneShot = schedule.has("runAt") && schedule.optLong("runAt") > 0
        schedule.put("lastRunAt", now)
        if (oneShot) {
            // Claim and disable first: if the app dies mid-run the
            // one-shot cannot fire twice later.
            schedule.put("enabled", false)
            schedule.put("nextRunAt", 0)
        } else {
            schedule.put("nextRunAt",
                ScheduleLogic.nextAfter(interval, daily, now, cron))
        }
        runCatching { file.writeText(schedules.toString(2) + "\n") }
            .onFailure { return }
        val title = schedule.optString("title", "Jadwal")
        val prompt = schedule.optString("prompt")
        if (prompt.isBlank()) return
        running = true
        Thread {
            var storeRef: Store? = null
            var sessionId = ""
            // Chronological segments, declared above the try so the
            // failure path can persist them too. Segment ids are
            // run-scoped and upserted during the run, so a mid-run
            // death keeps the timeline so far and the final save
            // updates the same copies instead of duplicating them.
            val segments = mutableListOf<TimelineItem>()
            var segmentSeq = 0
            fun persistSegment(segment: TimelineItem) {
                val st = storeRef ?: return
                if (sessionId.isEmpty()) return
                val tool = segment.tool
                if (tool != null) st.upsertMessage(sessionId,
                    ChatMessage("tool",
                        Runtime.formatToolCalls(listOf(tool)),
                        id = segment.id))
                else if (segment.text.isNotBlank())
                    st.upsertMessage(sessionId,
                        ChatMessage("agent", segment.text,
                            id = segment.id))
            }
            fun persistSegments(): Boolean {
                segments.forEach { persistSegment(it) }
                return segments.any {
                    it.tool == null && it.text.isNotBlank() }
            }
            try {
                val store = Store(c).also { storeRef = it }
                sessionId = System.currentTimeMillis().toString()
                val history = store.appendMessage(sessionId,
                    ChatMessage("user", prompt))
                // Title the new session after the schedule, against
                // a fresh read inside the sessions lock.
                store.updateSessions { all ->
                    all.firstOrNull { it.id == sessionId }?.title =
                        "Jadwal: $title"
                    all
                }
                val answer = StringBuilder()
                val collectedTools = mutableListOf<Runtime.ToolCall>()
                val rid = java.util.UUID.randomUUID().toString()
                var lastSegmentSaveAt = 0L
                val result = Runtime.chat(c, store, history, rid,
                    sessionId = sessionId,
                    onDelta = { delta ->
                        answer.append(delta)
                        val last = segments.lastOrNull()
                        if (last != null && last.tool == null)
                            segments[segments.lastIndex] =
                                last.copy(text = last.text + delta)
                        else segments += TimelineItem(
                            "$rid-text-${segmentSeq++}", text = delta)
                        val now = System.currentTimeMillis()
                        if (now - lastSegmentSaveAt >= 1000) {
                            lastSegmentSaveAt = now
                            segments.lastOrNull()?.let { persistSegment(it) }
                        }
                    },
                    onNote = {},
                    onApproval = { id, ap ->
                        ChatRunState.approval = id to ap
                        AgentService.notifyApproval(c, id, ap.id, ap.command)
                    },
                    onSettingsChange = { key, value ->
                        runCatching { store.applyAgentSetting(key, value) }
                        Thread { Runtime.reloadConfig(c) }.start()
                    },
                    onNotify = { t, text ->
                        AgentService.notifyAgent(c, t, text) },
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
                        val merged = collectedTools.first { it.id == call.id }
                        val at = segments.indexOfFirst {
                            it.tool?.id == call.id }
                        if (at >= 0) segments[at] =
                            segments[at].copy(tool = merged)
                        else {
                            segments.lastOrNull()?.let { persistSegment(it) }
                            segments += TimelineItem(
                                "$rid-tool-${call.id}", tool = merged)
                        }
                        segments.firstOrNull { it.tool?.id == call.id }
                            ?.let { persistSegment(it) }
                    })
                val failed = result.isFailure
                val finalText = when {
                    failed -> RunOutcome.failureMessage(
                        result.exceptionOrNull()?.message)
                    answer.isNotBlank() -> answer.toString()
                    else -> "Jadwal selesai tanpa jawaban tertulis."
                }
                if (failed) {
                    val retries = schedule.optInt("retries", 0)
                    if (retries > 0) {
                        schedule.put("retries", retries - 1)
                        schedule.put("enabled", true)
                        schedule.put("nextRunAt",
                            now + schedule.optInt("retryDelaySeconds", 300))
                    } else if (oneShot) {
                        schedule.put("enabled", false)
                        schedule.put("nextRunAt", 0)
                    } else {
                        schedule.put("nextRunAt", now + 3600)
                    }
                } else if (oneShot) {
                    schedule.put("enabled", false)
                    schedule.put("nextRunAt", 0)
                } else {
                    schedule.put("retries", 0)
                }
                runCatching { file.writeText(schedules.toString(2) + "\n") }
                val wroteText = persistSegments()
                if (RunOutcome.shouldAppendFinal(wroteText, failed))
                    store.appendMessage(sessionId,
                        ChatMessage("agent", finalText))
                AgentService.clearApproval(c)
                AgentService.notifyDone(c,
                    (if (failed) "Jadwal gagal: $title\n"
                     else "Jadwal selesai: $title\n") +
                        if (failed && answer.isNotBlank())
                            answer.toString() + "\n" + finalText
                        else finalText)
            } catch (e: Exception) {
                // Partial text and tool cards, then the failure, in
                // the scheduled session too, not only a notification.
                runCatching {
                    persistSegments()
                    val st = storeRef
                    if (st != null && sessionId.isNotEmpty())
                        st.appendMessage(sessionId, ChatMessage("agent",
                            RunOutcome.failureMessage(e.message)))
                }
                AgentService.clearApproval(c)
                AgentService.notifyDone(c,
                    "Jadwal gagal: $title\n${e.message}")
            } finally {
                running = false
            }
        }.apply { isDaemon = true; start() }
    }
}

class AgentService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("agent", "Agent", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 3,
            Intent(this, AgentService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        if (intent?.action == "stop") {
            desiredRunning = false
            HeartbeatState.healthy = false
            HeartbeatState.status = "dihentikan pengguna"
            // A user stop ends every transient event too: no stale
            // approval/progress/done/agent notification may survive it.
            clearTransient(this)
            Thread {
                Runtime.stopEngineProcess(this)
                LegacyGatewayCleanup.run(this)
            }.start()
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            return START_NOT_STICKY
        }
        desiredRunning = true
        val notif = foregroundNotification(open, stop)
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(NotificationIds.FOREGROUND, notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NotificationIds.FOREGROUND, notif)
        startHeartbeat(open, stop)
        return START_STICKY
    }
    private fun foregroundNotification(open: PendingIntent,
                                       stop: PendingIntent): Notification =
        NotificationCompat.Builder(this, "agent")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Fire Agent")
            .setContentText(when {
                HeartbeatState.healthy && HeartbeatState.activeRuns > 0 ->
                    "Agent bekerja · ${HeartbeatState.activeRuns} tugas aktif"
                HeartbeatState.healthy ->
                    "Mesin jalan · siap · versi ${HeartbeatState.version}"
                HeartbeatState.status == "belum terpasang" ->
                    "Menyiapkan mesin agent"
                else -> "Mesin agent: ${HeartbeatState.status}"
            })
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "Status mesin: ${HeartbeatState.status}. " +
                    "Heartbeat diperiksa tiap 10 detik dan mesin " +
                    "direstart otomatis bila crash. Ketuk untuk membuka " +
                    "Fire Agent, atau Berhenti untuk menghentikan monitor."))
            .setContentIntent(open).setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "Berhenti", stop).build()

    /**
     * Heartbeat: check the engine every 10 seconds and restart it when
     * it stops answering or an old version is still running after an
     * update. Restart failures back off (10s, 20s, 40s, then 60s) so a
     * broken install cannot spin the phone. An explicit user stop turns
     * desiredRunning off first, so the monitor never fights the user.
     */
    private fun startHeartbeat(open: PendingIntent, stop: PendingIntent) {
        if (monitorThread?.isAlive == true) return
        monitorThread = Thread {
            LegacyGatewayCleanup.run(this)
            var failures = 0
            var everHealthy = false
            var lastStatus = ""
            while (desiredRunning) {
                if (!Engine.engineReady(this)) {
                    HeartbeatState.healthy = false
                    HeartbeatState.status = "belum terpasang"
                    failures = 0
                } else {
                    // Self-heal agent files every cycle: a deleted or
                    // once-failed config/session/cache file reappears
                    // within 10 seconds instead of never.
                    Engine.syncAgentFiles(this)
                    val health = Runtime.engineHealth()
                    HeartbeatState.checked(health)
                    if (HeartbeatState.healthy) {
                        failures = 0
                        everHealthy = true
                    } else {
                        // The first start after install/opening is not
                        // a crash restart; count only real recoveries.
                        if (everHealthy || health != null) HeartbeatState.restarts++
                        val restarted = Runtime.startEngine(this) {}
                        HeartbeatState.checked(Runtime.engineHealth())
                        failures = if (restarted && HeartbeatState.healthy) 0
                            else failures + 1
                    }
                }
                val statusKey = HeartbeatState.status + "/" +
                    HeartbeatState.activeRuns + "/" +
                    HeartbeatState.version + "/" + HeartbeatState.healthy
                if (statusKey != lastStatus) {
                    lastStatus = statusKey
                    runCatching {
                        getSystemService(NotificationManager::class.java)
                            .notify(NotificationIds.FOREGROUND,
                                foregroundNotification(open, stop))
                    }
                }
                // Recurring schedules run from this monitor: due
                // tasks start once (claimed by advancing nextRunAt
                // before running) and report by notification.
                if (HeartbeatState.healthy)
                    runCatching { Scheduler.check(this) }
                val waitSeconds = if (failures == 0) 10L
                    else minOf(60L, 10L shl minOf(failures, 3))
                var waited = 0L
                while (desiredRunning && waited < waitSeconds * 1000) {
                    Thread.sleep(500); waited += 500
                    // Approval dialog fallback: every 2 seconds ask
                    // the engine what it is waiting on. The SSE event
                    // normally sets the dialog first; this covers a
                    // lost event or a dialog state that was cleared
                    // while the engine still waits (up to 10 minutes).
                    if (HeartbeatState.healthy && waited % 2000L == 0L) {
                        val pending = Runtime.pendingApproval(this)
                        if (pending == null) {
                            // Decided, timed out, or stopped elsewhere:
                            // the approval notification is stale now.
                            clearApproval(this)
                        } else if (
                            ChatRunState.lastDecidedApprovalId != pending.second.id) {
                            if (ChatRunState.approval?.second?.id !=
                                pending.second.id)
                                ChatRunState.approval = pending
                            // Deduped by approval id inside: polling
                            // every 2 seconds never re-alerts or stacks.
                            notifyApproval(this, pending.first,
                                pending.second.id, pending.second.command)
                        }
                        // Approved screen actions from background
                        // runs arrive here; foreground ones already
                        // came by SSE and are deduped by id.
                        Runtime.pollAndroidUi(this)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    companion object {
        @Volatile private var desiredRunning = false
        @Volatile private var monitorThread: Thread? = null

        fun start(c: Context) {
            val i = Intent(c, AgentService::class.java)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }
        // Dedupe state: the same approval (SSE event plus 2-second
        // poll) and identical agent notifications must alert once,
        // never stack or re-buzz.
        @Volatile private var lastApprovalNotifiedId: String = ""
        @Volatile private var agentNotifyCounter: Int = 0
        @Volatile private var lastAgentNotifyKey: String = ""
        @Volatile private var lastAgentNotifyAt: Long = 0L

        private fun manager(c: Context): NotificationManager =
            c.getSystemService(NotificationManager::class.java).also { nm ->
                nm.createNotificationChannel(NotificationChannel(
                    "done", "Selesai",
                    NotificationManager.IMPORTANCE_DEFAULT))
            }

        private fun notify(c: Context, id: Int, title: String, text: String,
                           percent: Int = -1, ongoing: Boolean = false,
                           timeoutMs: Long = 0L) {
            val open = PendingIntent.getActivity(c, 1,
                Intent(c, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or
                    PendingIntent.FLAG_UPDATE_CURRENT)
            val b = NotificationCompat.Builder(c, "done")
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title).setContentText(text.take(160))
                .setStyle(NotificationCompat.BigTextStyle()
                    .bigText(text.take(1000)))
                .setContentIntent(open)
                .setAutoCancel(!ongoing)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(ongoing)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
            if (percent >= 0) b.setProgress(100, percent, false)
            else if (ongoing) b.setProgress(0, 0, true)
            if (timeoutMs > 0) b.setTimeoutAfter(timeoutMs)
            manager(c).notify(id, b.build())
        }

        private fun cancel(c: Context, id: Int) {
            runCatching { manager(c).cancel(id) }
        }

        fun notifyProgress(c: Context, text: String, percent: Int) =
            notify(c, NotificationIds.PROGRESS, "Menyiapkan mesin", text,
                percent, ongoing = true)

        /** Install ended (done, failed, or cancelled): the ongoing
         *  progress notification is stale and must go at once. */
        fun clearProgress(c: Context) = cancel(c, NotificationIds.PROGRESS)

        fun notifyDone(c: Context, text: String) =
            // Fixed id replaces the previous result; two-hour timeout
            // is the backstop if it is never tapped.
            notify(c, NotificationIds.DONE, "Fire Agent", text,
                timeoutMs = 2 * 60 * 60 * 1000L)

        fun clearDone(c: Context) = cancel(c, NotificationIds.DONE)

        fun notifyApproval(c: Context, requestId: String,
                           approvalId: String, text: String) {
            if (approvalId.isNotBlank() &&
                approvalId == lastApprovalNotifiedId) return
            lastApprovalNotifiedId = approvalId
            val timeoutSeconds = runCatching {
                Store(c).approvalTimeoutSeconds }.getOrDefault(600)
            fun action(decision: ApprovalDecision, label: String,
                       code: Int): NotificationCompat.Action {
                val intent = Intent(c, ApprovalActionReceiver::class.java)
                    .setAction("com.sandalwood.arifrenggy.APPROVAL_DECISION")
                    .putExtra("requestId", requestId)
                    .putExtra("approvalId", approvalId)
                    .putExtra("decision", decision.wire)
                val pi = PendingIntent.getBroadcast(c, code, intent,
                    PendingIntent.FLAG_IMMUTABLE or
                        PendingIntent.FLAG_UPDATE_CURRENT)
                return NotificationCompat.Action.Builder(
                    R.drawable.ic_launcher_foreground, label, pi).build()
            }
            val open = PendingIntent.getActivity(c, 1,
                Intent(c, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or
                    PendingIntent.FLAG_UPDATE_CURRENT)
            val b = NotificationCompat.Builder(c, "done")
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Persetujuan diperlukan")
                .setContentText(text.take(160))
                .setStyle(NotificationCompat.BigTextStyle()
                    .bigText(text.take(1000)))
                .setContentIntent(open)
                .setAutoCancel(false)
                .setTimeoutAfter(timeoutSeconds * 1000L)
                // Dari notifikasi hanya sekali saja/tolak; izin
                // selalu/total dipilih sadar di kartu dalam aplikasi.
                .addAction(action(ApprovalDecision.ONCE, "Setujui", 11))
                .addAction(action(ApprovalDecision.REJECT, "Tolak", 12))
            manager(c).notify(NotificationIds.APPROVAL, b.build())
        }

        /** Approval decided, timed out, or run ended: cancel at once
         *  instead of leaving a stale request in the shade. */
        fun clearApproval(c: Context) {
            // Selalu batalkan (U32): setelah proses mati penanda
            // memori kosong, tetapi notifikasi basi bisa masih ada.
            lastApprovalNotifiedId = ""
            cancel(c, NotificationIds.APPROVAL)
        }

        /** Keputusan dari notifikasi gagal terkirim: tampilkan lagi
         *  dengan pesan agar pengguna bisa mencoba lagi. */
        fun renotifyApprovalFailed(c: Context, requestId: String,
                                   approvalId: String) {
            lastApprovalNotifiedId = ""
            notifyApproval(c, requestId, approvalId,
                "Keputusan gagal terkirim. Ketuk Setujui/Tolak untuk " +
                    "mencoba lagi, atau buka Fire Agent.")
        }

        /** Agent-sent notification (notify tool / scheduled result).
         *  Rotates through five fixed slots so they can never pile
         *  up unbounded, suppresses an identical repeat within a
         *  minute, and expires after six hours. */
        fun notifyAgent(c: Context, title: String, text: String) {
            val cleanTitle = title.trim().ifBlank { "Fire Agent" }.take(80)
            val cleanText = text.trim().take(500)
            if (cleanText.isBlank()) return
            val key = "$cleanTitle\n$cleanText"
            val now = System.currentTimeMillis()
            if (key == lastAgentNotifyKey && now - lastAgentNotifyAt < 60_000)
                return
            lastAgentNotifyKey = key
            lastAgentNotifyAt = now
            val slot = NotificationIds.agentSlot(agentNotifyCounter++)
            notify(c, slot, cleanTitle, cleanText,
                timeoutMs = 6 * 60 * 60 * 1000L)
        }

        /** User stop: every transient notification ends with it. */
        fun clearTransient(c: Context) {
            clearProgress(c)
            clearApproval(c)
            clearDone(c)
            for (slot in 0 until NotificationIds.AGENT_SLOTS)
                cancel(c, NotificationIds.agentSlot(slot))
            lastAgentNotifyKey = ""
        }
    }
}

/** Tombol Setujui/Tolak di notifikasi persetujuan. Keputusan lewat
 *  jalur tanda tangan yang sama dengan kartu di aplikasi; gagal
 *  kirim memunculkan lagi notifikasi dengan pesan coba lagi. */
class ApprovalActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getStringExtra("requestId") ?: return
        val approvalId = intent.getStringExtra("approvalId") ?: return
        val decision = ApprovalDecision.fromWire(
            intent.getStringExtra("decision") ?: "")
        val pending = goAsync()
        Thread {
            try {
                val result = Runtime.approve(
                    context, requestId, approvalId, decision)
                if (result.isSuccess) {
                    ChatRunState.lastDecidedApprovalId = approvalId
                    if (ChatRunState.approval?.second?.id == approvalId)
                        ChatRunState.approval = null
                    AgentService.clearApproval(context)
                } else {
                    AgentService.renotifyApprovalFailed(
                        context, requestId, approvalId)
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}
