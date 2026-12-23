package com.sandalwood.arifrenggy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import android.util.Base64

/**
 * Stage 0 of plan v3 (docs/rencana-v3.md): prove on the phone that the real
 * 9Router installs in Ubuntu, runs bound to localhost only, and that one
 * free model answers through it. Chat still uses Fire Engine until this
 * stage passes on Arif's Redmi 12C; nothing here replaces it yet.
 */
object NineRouter {
    const val PORT = 20128
    const val VERSION = "0.6.5"
    @Volatile var process: Process? = null
    @Volatile var lastLog: List<String> = emptyList()

    fun installed(c: Context): Boolean =
        File(Engine.rootfs(c), "usr/local/lib/node_modules/9router/cli.js").exists()

    /** Upstream /api/health answers {ok:true} unauthenticated
     *  (src/app/api/health/route.js in v0.6.5). Strict 200 only, so a
     *  foreign service on the port never counts as 9Router. */
    fun up(): Boolean = runCatching {
        val conn = URL("http://127.0.0.1:$PORT/api/health")
            .openConnection() as HttpURLConnection
        conn.connectTimeout = 1500; conn.readTimeout = 1500
        conn.responseCode == 200 &&
            conn.inputStream.bufferedReader().readText().contains("\"ok\":true")
    }.getOrDefault(false)

    /** Random per-install dashboard password, stored encrypted. The upstream
     *  default is public knowledge and is never used. */
    fun password(c: Context): String {
        val store = Store(c)
        store.apiKey("9router-password").takeIf { it.isNotBlank() }?.let { return it }
        val bytes = ByteArray(18); SecureRandom().nextBytes(bytes)
        val pw = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)
        store.setApiKey("9router-password", pw)
        return pw
    }

    /** Node 22 ARM64 (checksum-verified, same recipe as RailHost) + 9Router
     *  pinned from npm. Downloads happen on the phone, on mobile data, only
     *  when Arif taps install. */
    fun install(c: Context, onLine: (String) -> Unit): Boolean {
        if (!Engine.installed(c)) { onLine("Ubuntu belum terpasang"); return false }
        val script = """
            set -e
            echo "[tahap] Memeriksa Node.js yang sudah ada"
            major=${'$'}(node --version 2>/dev/null | sed 's/v\([0-9]*\).*/\1/')
            if [ -z "${'$'}major" ] || [ "${'$'}major" -lt 20 ] || ! command -v npm >/dev/null; then
              echo "[tahap] Mengunduh Node.js 22 LTS ARM64"
              cd /tmp
              curl -fsSL -o SHASUMS256.txt https://nodejs.org/dist/latest-v22.x/SHASUMS256.txt
              file=${'$'}(grep 'linux-arm64.tar.gz${'$'}' SHASUMS256.txt | awk '{print ${'$'}2}')
              curl -fL -o ${'$'}file https://nodejs.org/dist/latest-v22.x/${'$'}file
              echo "[tahap] Memverifikasi checksum Node.js"
              grep " ${'$'}file${'$'}" SHASUMS256.txt | sha256sum -c -
              echo "[tahap] Mengekstrak Node.js"
              rm -rf /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/corepack
              rm -f /usr/local/bin/node /usr/local/bin/npm /usr/local/bin/npx /usr/local/bin/corepack
              tar -xzf ${'$'}file -C /usr/local --strip-components=1
              rm -f ${'$'}file SHASUMS256.txt
              hash -r
            fi
            node --version; npm --version
            echo "[tahap] Memasang 9Router $VERSION (sekitar 75 MB)"
            npm install -g 9router@$VERSION --no-audit --no-fund --loglevel=info
            hash -r
            echo "[tahap] Memeriksa versi 9Router"
            9router --version
            echo "[tahap] Selesai"
            echo "9Router terpasang"
        """.trimIndent()
        return Engine.runShell(c, script, onLine) && installed(c)
    }

    fun start(c: Context, onLine: (String) -> Unit): Boolean {
        if (!installed(c)) { onLine("9Router belum terpasang"); return false }
        if (!up() && !launch(c,
                withInitialPassword = !Store(c).nineRouterPasswordStored,
                onLine)) return false
        if (up()) onLine("9Router jalan di 127.0.0.1:$PORT")
        // Audit critical 1, second half: INITIAL_PASSWORD sits in the
        // 9Router process environment, readable from the agent's
        // terminal. Rotate it into 9Router's own stored password hash
        // and restart without the environment variable, so the value
        // that was readable stops working.
        ensureStoredPassword(c, onLine)
        return up()
    }

    private fun launch(c: Context, withInitialPassword: Boolean,
                       onLine: (String) -> Unit): Boolean = runCatching {
        val env = if (withInitialPassword)
            mapOf("INITIAL_PASSWORD" to password(c)) else emptyMap()
        // Launch the standalone server directly, the same child process
        // upstream cli.js spawns (node app/custom-server.js with PORT and
        // HOSTNAME env, cwd = app dir). Going through cli.js with
        // --skip-update and no TTY forces its tray mode: it downloads a
        // systray runtime into ~/.9router/runtime and tries to show a
        // desktop tray icon that cannot exist on the phone. Direct
        // launch also drops one Node process. NODE_PATH mirrors
        // hooks/sqliteRuntime.js buildEnvWithRuntime so sql.js and
        // better-sqlite3 resolve; DATA_DIR pins the data folder.
        // HOSTNAME is set inside the shell because Engine.shell reserves
        // it for the guest hostname. Heap cap 768 MB instead of the
        // launcher's 6144, sized for the phone.
        val p = Engine.shell(c,
            "cd /usr/local/lib/node_modules/9router/app && " +
            "PORT=$PORT HOSTNAME=127.0.0.1 DATA_DIR=/root/.9router " +
            "NODE_PATH=/root/.9router/runtime/node_modules:" +
            "/usr/local/lib/node_modules/9router/app/node_modules " +
            "exec node --max-old-space-size=768 custom-server.js",
            env)
        process = p
        Thread {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { line ->
                    lastLog = (lastLog + line).takeLast(40)
                }
            }
        }.start()
        repeat(60) { if (up()) return true; Thread.sleep(1000) }
        onLine("9Router belum menjawab setelah 60 detik")
        lastLog.takeLast(5).forEach(onLine)
        false
    }.getOrElse { onLine("9Router gagal start: ${it.message}"); false }

    fun stop(c: Context) {
        runCatching { process?.destroy() }
        process = null
        runCatching {
            Engine.shell(c, "pkill -f '[c]ustom-server.js' || true; " +
                "pkill -f '[9]router' || true")
                .inputStream.bufferedReader().readText()
        }
        repeat(20) { if (!up()) return; Thread.sleep(500) }
    }

    /** True when 9Router already has a stored password hash, meaning
     *  INITIAL_PASSWORD is no longer consulted at login. */
    fun hasStoredPassword(): Boolean = runCatching {
        val r = request("GET", "/api/auth/status")
        r.code in 200..299 && JSONObject(r.text).optBoolean("hasPassword")
    }.getOrDefault(false)

    private fun ensureStoredPassword(c: Context, onLine: (String) -> Unit) {
        if (hasStoredPassword()) {
            Store(c).nineRouterPasswordStored = true
            return
        }
        val rotated = runCatching {
            val cookie = login(c).getOrThrow()
            val bytes = ByteArray(18); SecureRandom().nextBytes(bytes)
            val next = Base64.encodeToString(bytes,
                Base64.URL_SAFE or Base64.NO_WRAP)
            val r = request("PATCH", "/api/settings",
                JSONObject().put("newPassword", next), cookie = cookie)
            check(r.code in 200..299) {
                "ganti password ditolak (${r.code}): ${errorText(r.text)}" }
            next
        }
        if (rotated.isFailure) {
            // Recovery: the stored flag said a hash existed but 9Router
            // has none (its data was wiped), so it was launched without
            // INITIAL_PASSWORD and login cannot succeed. Restart once
            // with the current password as the initial one and retry.
            if (Store(c).nineRouterPasswordStored) {
                Store(c).nineRouterPasswordStored = false
                onLine("Password tersimpan 9Router hilang; memasang ulang password awal…")
                stop(c)
                if (launch(c, withInitialPassword = true, onLine))
                    ensureStoredPassword(c, onLine)
                return
            }
            // Honest fallback: 9Router still works with the initial
            // password, but it remains readable in the process
            // environment until a later start rotates it.
            onLine("Rotasi password 9Router belum berhasil: " +
                "${rotated.exceptionOrNull()?.message}")
            return
        }
        Store(c).setApiKey("9router-password", rotated.getOrThrow())
        Store(c).nineRouterPasswordStored = true
        onLine("Password 9Router dirotasi ke penyimpanan 9Router; restart tanpa INITIAL_PASSWORD…")
        stop(c)
        if (!launch(c, withInitialPassword = false, onLine) ||
            login(c).isFailure) {
            onLine("9Router belum terverifikasi sesudah rotasi password; " +
                "coba Jalankan & periksa lagi.")
            return
        }
        onLine("9Router jalan dengan password tersimpan; INITIAL_PASSWORD tidak dipakai lagi")
    }

    private data class Resp(val code: Int, val text: String, val cookie: String?)

    private fun request(method: String, path: String, body: JSONObject? = null,
                        cookie: String? = null, bearer: String? = null,
                        timeoutMs: Int = 30000): Resp {
        val conn = URL("http://127.0.0.1:$PORT$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5000; conn.readTimeout = timeoutMs
        conn.setRequestProperty("Content-Type", "application/json")
        cookie?.let { conn.setRequestProperty("Cookie", it) }
        bearer?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
        if (body != null) {
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.readText() ?: ""
        val setCookie = conn.headerFields["Set-Cookie"]
            ?.joinToString("; ") { it.substringBefore(';') }
        return Resp(code, text, setCookie)
    }

    /** Dashboard login over the local API; returns the session cookie. */
    fun login(c: Context): Result<String> = runCatching {
        val r = request("POST", "/api/auth/login",
            JSONObject().put("password", password(c)))
        check(r.code in 200..299) { "Login 9Router ditolak (${r.code}): ${errorText(r.text)}" }
        r.cookie ?: error("Login berhasil tetapi cookie sesi tidak diterima")
    }

    /** Local API key for /v1 calls, created once and stored encrypted. */
    fun localKey(c: Context, cookie: String): Result<String> = runCatching {
        val store = Store(c)
        store.apiKey("9router-local-key").takeIf { it.isNotBlank() }?.let { return@runCatching it }
        val list = request("GET", "/api/keys", cookie = cookie)
        if (list.code in 200..299) {
            val keys = JSONObject(list.text).optJSONArray("keys") ?: JSONArray()
            for (i in 0 until keys.length()) {
                val k = keys.getJSONObject(i)
                if (k.optString("name") == "Fire Agent" && k.optString("key").isNotBlank()) {
                    store.setApiKey("9router-local-key", k.getString("key"))
                    return@runCatching k.getString("key")
                }
            }
        }
        val created = request("POST", "/api/keys",
            JSONObject().put("name", "Fire Agent"), cookie = cookie)
        check(created.code in 200..299) {
            "Kunci lokal gagal dibuat (${created.code}): ${errorText(created.text)}" }
        val key = JSONObject(created.text).getString("key")
        store.setApiKey("9router-local-key", key)
        key
    }

    fun providerCount(cookie: String): Result<Int> = runCatching {
        val r = request("GET", "/api/providers", cookie = cookie)
        check(r.code in 200..299) { "Daftar provider gagal (${r.code}): ${errorText(r.text)}" }
        val o = JSONObject(r.text)
        when {
            o.has("providers") -> o.getJSONArray("providers").length()
            o.has("data") -> o.getJSONArray("data").length()
            else -> 0
        }
    }

    /** Combo names with their model counts, from 9Router's own API
     *  (GET /api/combos). Shown on the merged Provider & Model page. */
    fun combos(cookie: String): Result<List<String>> = runCatching {
        val r = request("GET", "/api/combos", cookie = cookie)
        check(r.code in 200..299) { "Daftar combo gagal (${r.code}): ${errorText(r.text)}" }
        val arr = JSONObject(r.text).optJSONArray("combos") ?: JSONArray()
        List(arr.length()) { i ->
            val combo = arr.getJSONObject(i)
            val count = combo.optJSONArray("models")?.length() ?: 0
            "${combo.optString("name")} · $count model"
        }
    }

    /** One-call auto status for the settings page: starts 9Router if
     *  needed, logs in, ensures the local key, and reads provider,
     *  model, and combo counts. No manual steps for the user. */
    fun autoStatus(c: Context, onLine: (String) -> Unit = {}): Result<String> =
        runCatching {
            check(installed(c)) { "9Router belum terpasang" }
            check(start(c, onLine)) { "9Router belum jalan" }
            val cookie = login(c).getOrThrow()
            val key = localKey(c, cookie).getOrThrow()
            val providers = providerCount(cookie).getOrDefault(-1)
            val models = models(key).getOrThrow()
            val combos = combos(cookie).getOrDefault(emptyList())
            "9Router jalan · provider tersambung: " +
                (if (providers >= 0) "$providers" else "tidak terbaca") +
                " · model: ${models.size} · combo: ${combos.size}"
        }

    fun models(localKey: String): Result<List<String>> = runCatching {
        val r = request("GET", "/v1/models", bearer = localKey)
        check(r.code in 200..299) { "Daftar model gagal (${r.code}): ${errorText(r.text)}" }
        val data = JSONObject(r.text).optJSONArray("data") ?: JSONArray()
        List(data.length()) { data.getJSONObject(it).optString("id") }
            .filter { it.isNotBlank() }
    }

    /** Stage-0 criterion: one free model actually answers. Tries free-looking
     *  models in order and reports every failure honestly. */
    fun testFreeModel(localKey: String, models: List<String>,
                      onLine: (String) -> Unit): Result<String> = runCatching {
        val candidates = freeCandidates(models)
        check(candidates.isNotEmpty()) {
            "Tidak ada model gratis di daftar ${models.size} model. " +
            "Sambungkan provider dulu, lalu uji lagi." }
        val failures = mutableListOf<String>()
        for (model in candidates.take(5)) {
            onLine("Menguji $model…")
            val r = runCatching {
                request("POST", "/v1/chat/completions", JSONObject()
                    .put("model", model)
                    .put("messages", JSONArray().put(JSONObject()
                        .put("role", "user").put("content", "Balas dengan kata OK saja.")))
                    .put("max_tokens", 16),
                    bearer = localKey, timeoutMs = 90000)
            }
            val resp = r.getOrNull()
            if (resp != null && resp.code in 200..299) {
                val text = runCatching {
                    JSONObject(resp.text).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").optString("content")
                }.getOrDefault("")
                if (text.isNotBlank()) return@runCatching "$model menjawab: ${text.trim().take(80)}"
                failures += "$model: jawaban kosong"
            } else {
                failures += "$model: ${resp?.code ?: r.exceptionOrNull()?.message} " +
                    errorText(resp?.text ?: "")
            }
        }
        error("Belum ada model gratis yang menjawab. " + failures.joinToString(" · "))
    }

    fun freeCandidates(models: List<String>): List<String> =
        models.filter { it.contains("-free") || it.startsWith("oc/") }
            .sortedBy { if (it.contains("-free")) 0 else 1 }

    fun errorText(text: String): String = runCatching {
        val o = JSONObject(text)
        when {
            o.optJSONObject("error") != null ->
                o.getJSONObject("error").optString("message").ifBlank { text.take(160) }
            o.optString("error").isNotBlank() -> o.optString("error")
            o.optString("message").isNotBlank() -> o.optString("message")
            else -> text.take(160)
        }
    }.getOrDefault(text.take(160))
}
