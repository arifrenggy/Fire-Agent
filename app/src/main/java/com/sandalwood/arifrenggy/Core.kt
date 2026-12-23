package com.sandalwood.arifrenggy

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class ChatMessage(val role: String, val text: String, val time: Long = System.currentTimeMillis())
data class ChatSession(val id: String, var title: String, val messages: MutableList<ChatMessage> = mutableListOf()) {
    val updatedAt: Long get() = messages.lastOrNull()?.time ?: id.toLongOrNull() ?: 0L
}

/** Sessions newest first; empty drafts other than the open one are dropped
 *  so tapping "new chat" repeatedly cannot bury real chats under blanks. */
object Sessions {
    /** Drawer search matches the title and message contents. */
    fun matches(session: ChatSession, query: String): Boolean {
        val q = query.trim()
        return q.isBlank() || session.title.contains(q, true) ||
            session.messages.any { it.text.contains(q, true) }
    }

    /** One-line context around the first message hit, for the drawer. */
    fun snippet(session: ChatSession, query: String): String {
        val q = query.trim()
        if (q.isBlank()) return ""
        val hit = session.messages.firstOrNull {
            it.text.contains(q, true) } ?: return ""
        val flat = hit.text.replace(Regex("\\s+"), " ").trim()
        val at = flat.indexOf(q, ignoreCase = true).coerceAtLeast(0)
        val start = (at - 28).coerceAtLeast(0)
        val end = (at + q.length + 42).coerceAtMost(flat.length)
        return (if (start > 0) "…" else "") + flat.substring(start, end) +
            (if (end < flat.length) "…" else "")
    }

    /** Whole conversation as Markdown for the Android share sheet. */
    fun exportMarkdown(session: ChatSession): String = buildString {
        append("# ").append(session.title.ifBlank { "Obrolan Fire Agent" })
            .append("\n\nDiekspor dari Fire Agent.\n")
        for (m in session.messages) {
            append("\n## ")
                .append(when (m.role) {
                    "user" -> "Kamu"
                    "tool" -> "Tool calls"
                    else -> "Fire Agent"
                })
                .append("\n\n").append(m.text.trim()).append("\n")
        }
    }

    fun sorted(sessions: List<ChatSession>): MutableList<ChatSession> =
        sessions.sortedByDescending { it.updatedAt }.toMutableList()

    fun pruneEmpty(sessions: List<ChatSession>, keepId: String?): MutableList<ChatSession> =
        sorted(sessions.filter { it.messages.isNotEmpty() || it.id == keepId })
}

enum class Provider(val id: String, val label: String, val needsKey: Boolean, val hint: String) {
    Groq("groq", "Groq", true, "API key dari console.groq.com"),
    OpenRouter("openrouter", "OpenRouter", true, "API key dari openrouter.ai/keys"),
    OpenCode("opencode", "OpenCode", true, "API key OpenCode Zen dari opencode.ai/auth"),
    Antigravity("antigravity", "Antigravity", false,
        "Login akun Google lewat Terminal dengan perintah agy. Gateway belum bisa memakai tokennya, jadi model chat memakai provider lain dulu."),
}

/** Providers whose account is connected for chat. Antigravity's
 *  Terminal login cannot serve chat models yet, so it never appears
 *  in the chat model picker. */
fun connectedChatProviders(hasKey: (String) -> Boolean): List<Provider> =
    Provider.entries.filter { it.needsKey && hasKey(it.id) }

/** Chat file uploads: bounded, copied into the Ubuntu workspace, and
 *  referenced by path in the sent message so the agent can read them
 *  with its file tools. */
object Uploads {
    const val MAX_FILES = 10
    const val MAX_BYTES = 25L * 1024 * 1024

    fun safeName(raw: String?): String {
        val base = (raw ?: "").substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_', ' ')
        val name = cleaned.ifBlank { "file" }
        if (name.length <= 120) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot <= 12) name.substring(dot) else ""
        return name.take(120 - ext.length) + ext
    }

    fun uniqueName(existing: Set<String>, desired: String): String {
        if (desired !in existing) return desired
        val dot = desired.lastIndexOf('.')
        val stem = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var n = 1
        while ("$stem ($n)$ext" in existing) n++
        return "$stem ($n)$ext"
    }

    fun formatSize(bytes: Long): String = when {
        bytes < 0 -> "ukuran tidak diketahui"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024))
    }

    fun validationError(count: Int, sizes: List<Long>): String? = when {
        count > MAX_FILES ->
            "Maksimal $MAX_FILES file sekali kirim. Hapus ${count - MAX_FILES} file dulu."
        sizes.any { it > MAX_BYTES } ->
            "Ada file lebih dari 25 MB. Hapus file itu dulu, pengiriman ditahan."
        else -> null
    }

    fun messageWithAttachments(text: String, ubuntuPaths: List<String>): String {
        if (ubuntuPaths.isEmpty()) return text
        val body = text.ifBlank { "Tolong baca lampiran berikut." }
        return body + "\n\n[Lampiran masuk ke workspace Ubuntu]\n" +
            ubuntuPaths.joinToString("\n") { "- $it" }
    }
}

/** One-or-two-line summary for the compact approval pop-up. The full
 *  command stays available behind Detail; this never replaces it. */
fun approvalSummary(command: String, maxChars: Int = 180): String {
    val collapsed = command.trim().replace(Regex("\\s+"), " ")
    if (collapsed.length <= maxChars) return collapsed
    return collapsed.take(maxChars - 1).trimEnd() + "…"
}

/** Mirror of the engine's dangerous-command gate (engine.py). The
 *  engine is the enforcing side; this copy exists for UI/tests and
 *  must not drift narrower than the engine's. */
object Dangerous {
    private val patterns = listOf(
        Regex("""\brm\b[^|;&]*(\s-[a-z]*[rf][a-z]*\b|\s--(recursive|force)\b)"""),
        Regex("""\bfind\b[^|;&]*\s-(delete|exec\s+rm)\b"""),
        Regex("""\b(mkfs|fdisk|shred)\b|\bdd\s+if="""),
        Regex("""\b(chmod|chown)\b[^|;&]*(\s-[a-z]*R|\s--recursive\b)"""),
        Regex("""\b(apt|apt-get|dpkg)\s+(remove|purge)\b"""),
        Regex("""\b(pkill|killall)\b"""),
        Regex("""\b(curl|wget)\b.*\|\s*(ba)?sh\b"""),
        Regex("""(>|>>|\btee\b|\bcp\b|\bmv\b|\binstall\b)[^|;&]*/(etc|usr|bin|sbin|root/sandalwood|root/\.hermes)/"""),
        Regex("""\b(shutdown|reboot|poweroff)\b"""),
        Regex("""\b(python3?|node|perl|ruby)\b.*\b(rmtree|os\.remove|os\.unlink|fs\.rm|unlinkSync|killpg|os\.kill)\b"""),
        Regex("""/proc/\d+/(environ|mem|fd)\b""")
    )
    fun isDangerous(command: String): Boolean = patterns.any { it.containsMatchIn(command) }
}

/** API keys encrypted with an Android Keystore AES-GCM key. */
object KeyVault {
    private const val ALIAS = "sandalwood-provider-keys"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val data = Base64.encodeToString(cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
        return "$iv:$data"
    }
    fun decrypt(stored: String): String = runCatching {
        val (iv, data) = stored.split(":", limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(),
            GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)))
    }.getOrDefault("")
}

/**
 * Approval signing key in the Android Keystore (audit 2026-12-23,
 * critical 1). The private key never leaves the Keystore and never
 * enters Ubuntu, so nothing the agent runs in its terminal can forge
 * the user's approval. The engine only receives the public key and
 * verifies each decision's signature.
 */
object ApprovalKey {
    private const val ALIAS = "fire-approval-signing"

    private fun keyPair(): java.security.KeyPair {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry)?.let {
            return java.security.KeyPair(it.certificate.publicKey, it.privateKey)
        }
        val gen = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        gen.initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256).build())
        return gen.generateKeyPair()
    }

    private fun fixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    /** Uncompressed point X||Y, base64url. Safe to pass through the
     *  engine's environment: it is public. */
    fun publicKeyBase64(): String {
        val w = (keyPair().public as ECPublicKey).w
        return Base64.encodeToString(fixed32(w.affineX) + fixed32(w.affineY),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun message(requestId: String, approvalId: String, approved: Boolean): String =
        "fire-approve-v1\n$requestId\n$approvalId\n${if (approved) 1 else 0}"

    /** Raw r||s signature, base64url, as the engine's verifier expects. */
    fun sign(requestId: String, approvalId: String, approved: Boolean): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair().private)
        signer.update(message(requestId, approvalId, approved).toByteArray())
        return Base64.encodeToString(derToRaw(signer.sign()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /** DER ECDSA signature (SEQUENCE of two INTEGERs) to raw r||s. */
    fun derToRaw(der: ByteArray): ByteArray {
        var i = 0
        check(der[i++] == 0x30.toByte()) { "DER tidak valid" }
        var length = der[i++].toInt() and 0xFF
        if (length and 0x80 != 0) { // long-form length, not expected here
            val bytes = length and 0x7F
            length = 0
            repeat(bytes) { length = (length shl 8) or (der[i++].toInt() and 0xFF) }
        }
        fun readInt(): BigInteger {
            check(der[i++] == 0x02.toByte()) { "DER tidak valid" }
            val len = der[i++].toInt() and 0xFF
            val value = BigInteger(1, der.copyOfRange(i, i + len))
            i += len
            return value
        }
        return fixed32(readInt()) + fixed32(readInt())
    }
}

/**
 * Settings the in-app agent may read and (with the signed approval card)
 * change. API keys, the bridge token, and the approval key are never in
 * this list: the agent sees only whether a provider has a key.
 */
object AgentSettings {
    val writableKeys = listOf(
        "provider", "model", "fallbackProvider", "fallbackModel",
        "backgroundMode", "workingDirectory",
        "toolTimeoutSeconds", "approvalTimeoutSeconds",
        "providerTimeoutSeconds", "maxSteps",
        "cacheEnabled", "cacheTtlSeconds", "autoMemory",
        "allowCommands", "denyCommands", "pluginAllowHashes",
        "allowedDomains")

    /** Validate and normalize one agent-requested change. Returns the
     *  normalized string form, or throws with a user-readable reason. */
    fun validate(key: String, raw: String): String {
        val value = raw.trim()
        fun intIn(range: IntRange): String {
            val n = value.toIntOrNull()
                ?: throw IllegalArgumentException("$key harus angka")
            require(n in range) { "$key harus ${range.first}–${range.last}" }
            return n.toString()
        }
        fun bool(): String = when (value.lowercase()) {
            "true", "1", "ya" -> "true"
            "false", "0", "tidak" -> "false"
            else -> throw IllegalArgumentException("$key harus true/false")
        }
        fun model(allowBlank: Boolean): String {
            if (value.isBlank()) {
                require(allowBlank) { "$key tidak boleh kosong" }
                return ""
            }
            require(value.length <= 160 &&
                value.all { it.isLetterOrDigit() || it in "._:/-" }) {
                "$key mengandung karakter tidak valid" }
            return value
        }
        fun lines(): String {
            val items = value.lines().map { it.trim() }.filter { it.isNotEmpty() }
            require(items.size <= 20) { "$key maksimal 20 baris" }
            items.forEach {
                require(it.length <= 200) { "Baris $key terlalu panjang" }
                runCatching { Regex(it) }.getOrElse {
                    throw IllegalArgumentException("Pola $key tidak valid: $it") }
            }
            return items.joinToString("\n")
        }
        return when (key) {
            "provider" -> value.also {
                require(Provider.entries.any { p -> p.id == it }) {
                    "Provider tidak dikenal: $it" } }
            "fallbackProvider" -> value.also {
                require(it.isBlank() || Provider.entries.any { p -> p.id == it }) {
                    "Provider cadangan tidak dikenal: $it" } }
            "model" -> model(false)
            "fallbackModel" -> model(true)
            "backgroundMode", "cacheEnabled", "autoMemory" -> bool()
            "workingDirectory" -> value.also {
                require((it == "/root/workspace" ||
                    it.startsWith("/root/workspace/") ||
                    it == "/root/phone" || it.startsWith("/root/phone/")) &&
                    !it.contains("..") && it.length <= 200) {
                    "Folder kerja harus di /root/workspace atau /root/phone" } }
            "toolTimeoutSeconds" -> intIn(10..3600)
            "approvalTimeoutSeconds" -> intIn(30..3600)
            "providerTimeoutSeconds" -> intIn(10..600)
            "maxSteps" -> intIn(1..100)
            "cacheTtlSeconds" -> intIn(0..86400)
            "allowCommands", "denyCommands" -> lines()
            "allowedDomains" -> value.lines()
                .map { it.trim().lowercase().removePrefix("https://")
                    .removePrefix("http://").substringBefore('/')
                    .substringBefore(':').trimEnd('.') }
                .filter { it.isNotEmpty() }.distinct().also { items ->
                    require(items.size <= 30) {
                        "allowedDomains maksimal 30 domain" }
                    items.forEach {
                        require(it.matches(Regex(
                            """(\*\.)?[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+"""))) {
                            "Domain tidak valid: $it" } }
                }.joinToString("\n")
            "pluginAllowHashes" -> value.lines().map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }.also { items ->
                    require(items.size <= 20 &&
                        items.all { it.matches(Regex("[0-9a-f]{64}")) }) {
                        "pluginAllowHashes harus SHA-256 hex per baris" }
                }.joinToString("\n")
            else -> throw IllegalArgumentException(
                "Pengaturan $key tidak bisa diubah agent. API key hanya " +
                    "diisi pengguna di Pengaturan.")
        }
    }
}

/** Generated config.yaml body (without the generated-hash header). It
 *  carries every non-secret setting so the agent can read its real
 *  configuration from /root/.fire-agent/config.yaml. */
object AgentConfigYaml {
    private fun quoted(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun listBlock(name: String, lines: String): String {
        val items = lines.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (items.isEmpty()) return "  $name: []\n"
        return "  $name:\n" + items.joinToString("") { "    - ${quoted(it)}\n" }
    }
    fun build(store: Store): String = buildString {
        append("# Fire Agent config. Dibuat aplikasi dari Pengaturan.\n")
        append("# Agent mengubah pengaturan lewat tool app_settings\n")
        append("# (kartu persetujuan pengguna), bukan menulis file ini.\n")
        append("# API key/token/password tidak pernah ada di file ini.\n")
        append("version: ${quoted(Engine.ENGINE_VERSION)}\n")
        append("mode: ${if (store.backgroundMode) "background" else "chat"}\n")
        append("working_directory: ${quoted(store.workingDirectory)}\n")
        append("provider: ${quoted(store.provider)}\n")
        append("model: ${quoted(store.model)}\n")
        append("fallback_provider: ${quoted(store.fallbackProvider)}\n")
        append("fallback_model: ${quoted(store.fallbackModel)}\n")
        append("timeouts:\n")
        append("  tool_seconds: ${store.toolTimeoutSeconds}\n")
        append("  approval_seconds: ${store.approvalTimeoutSeconds}\n")
        append("  provider_seconds: ${store.providerTimeoutSeconds}\n")
        append("agent:\n  max_steps: ${store.maxSteps}\n")
        append("cache:\n")
        append("  enabled: ${store.cacheEnabled}\n")
        append("  ttl_seconds: ${store.cacheTtlSeconds}\n")
        append("  max_entries: 100\n")
        append("plugins:\n  enabled: true\n")
        append("memory:\n  auto_review: ${store.autoMemory}\n")
        append("permissions:\n")
        append(listBlock("allow_commands", store.allowCommands))
        append(listBlock("deny_commands", store.denyCommands))
        append(listBlock("allowed_domains", store.allowedDomains))
        append("paths:\n")
        append("  workspace: \"/root/workspace\"\n")
        append("  phone: \"/root/phone\"\n")
        append("  config: \"/root/.fire-agent/config.yaml\"\n")
        append("  session_dir: \"/root/.fire-agent/session\"\n")
        append("  plugins_dir: \"/root/.fire-agent/plugins\"\n")
        append("  memory: \"/root/.fire-agent/memory.json\"\n")
        append("  schedules: \"/root/.fire-agent/schedules.json\"\n")
        append("  phone_status: \"/root/.fire-agent/phone_status.json\"\n")
        append("  skills_dir: \"/root/.fire-agent/skills\"\n")
        append("  memory_md: \"/root/.fire-agent/MEMORY.md\"\n")
        append("  user_md: \"/root/.fire-agent/USER.md\"\n")
        append("  processes: \"/root/.fire-agent/processes.json\"\n")
        append("  todo: \"/root/.fire-agent/todo.json\"\n")
        append("  checkpoints: \"/root/.fire-agent/checkpoints\"\n")
        append("  log: \"/root/.fire-agent/agent.log\"\n")
    }
}


/**
 * Real phone status for the in-app agent, written to
 * /root/.fire-agent/phone_status.json on every sync. Battery, RAM,
 * storage, and network come from Android itself; data quota is not
 * exposed by Android, so it is reported as unknown, never guessed.
 */
object PhoneStatus {
    fun snapshot(c: Context): JSONObject {
        val battery = c.registerReceiver(null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val memory = ActivityManager.MemoryInfo().also {
            (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getMemoryInfo(it) }
        val storage = runCatching { StatFs(c.filesDir.absolutePath) }
            .getOrNull()
        val external = runCatching {
            StatFs(Environment.getExternalStorageDirectory().absolutePath)
        }.getOrNull()
        // ConnectivityManager throws SecurityException without
        // ACCESS_NETWORK_STATE; a missing permission must degrade the
        // network field, never fail the whole chat (0.3.9 bug: every
        // message died with that exception via settingsSnapshot).
        val cm = runCatching {
            c.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
        }.getOrNull()
        val caps = runCatching {
            cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        }.getOrNull()
        val network = when {
            cm == null -> "tidak diketahui"
            caps == null -> "tidak ada"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                "seluler"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                "ethernet"
            else -> "lainnya"
        }
        fun mb(bytes: Long) = bytes / (1024 * 1024)
        return JSONObject()
            .put("available", true)
            .put("batteryPercent", percent)
            .put("charging", charging)
            .put("ramAvailableMb", mb(memory.availMem))
            .put("ramTotalMb", mb(memory.totalMem))
            .put("lowMemory", memory.lowMemory)
            .put("storageAvailableMb",
                storage?.let { mb(it.availableBytes) } ?: -1)
            .put("storageTotalMb", storage?.let { mb(it.totalBytes) } ?: -1)
            .put("phoneStorageAvailableMb",
                external?.let { mb(it.availableBytes) } ?: -1)
            .put("network", network)
            .put("networkMetered",
                runCatching { cm?.isActiveNetworkMetered == true }
                    .getOrDefault(false))
            .put("dataQuota", "tidak diketahui (Android tidak membuka kuota)")
            .put("updatedAt", System.currentTimeMillis() / 1000)
    }

    fun summary(c: Context): String = runCatching {
        val s = snapshot(c)
        "Baterai ${s.optInt("batteryPercent")}%" +
            (if (s.optBoolean("charging")) " (mengisi)" else "") +
            " · RAM bebas ${s.optLong("ramAvailableMb")} MB dari " +
            "${s.optLong("ramTotalMb")} MB · penyimpanan bebas " +
            "${s.optLong("storageAvailableMb")} MB · jaringan " +
            s.optString("network") +
            (if (s.optBoolean("networkMetered")) " (berbayar/metered)" else "")
    }.getOrElse { "Status HP belum terbaca: ${it.message}" }
}

/** Pure schedule timing, shared by the service runner and unit tests. */
object ScheduleLogic {
    fun isDue(enabled: Boolean, nextRunAtSeconds: Long,
              nowSeconds: Long): Boolean =
        enabled && nextRunAtSeconds in 1..nowSeconds

    /** Next run epoch seconds after [nowSeconds] (local time daily). */
    fun nextAfter(intervalMinutes: Int?, dailyTime: String?,
                  nowSeconds: Long): Long {
        val daily = dailyTime?.trim().orEmpty()
        val match = Regex("""^([01]\d|2[0-3]):([0-5]\d)$""")
            .matchEntire(daily)
        if (match != null) {
            val cal = java.util.Calendar.getInstance().apply {
                timeInMillis = nowSeconds * 1000
                set(java.util.Calendar.HOUR_OF_DAY,
                    match.groupValues[1].toInt())
                set(java.util.Calendar.MINUTE, match.groupValues[2].toInt())
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            if (cal.timeInMillis / 1000 <= nowSeconds)
                cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
            return cal.timeInMillis / 1000
        }
        val interval = (intervalMinutes ?: 60).coerceIn(5, 10080)
        return nowSeconds + interval * 60L
    }
}

class Store(c: Context) {
    private val appContext = c.applicationContext
    private val prefs = c.getSharedPreferences("sandalwood", Context.MODE_PRIVATE)

    var provider: String
        get() = prefs.getString("provider", "groq") ?: "groq"
        set(v) = prefs.edit().putString("provider", v).apply()
    var model: String
        get() = prefs.getString("model", "") ?: ""
        set(v) = prefs.edit().putString("model", v).apply()
    var fallbackProvider: String
        get() = prefs.getString("fallbackProvider", "") ?: ""
        set(v) = prefs.edit().putString("fallbackProvider", v).apply()
    var fallbackModel: String
        get() = prefs.getString("fallbackModel", "") ?: ""
        set(v) = prefs.edit().putString("fallbackModel", v).apply()
    var backgroundMode: Boolean
        get() = prefs.getBoolean("backgroundMode", false)
        set(v) = prefs.edit().putBoolean("backgroundMode", v).apply()
    var workingDirectory: String
        get() = prefs.getString("workingDirectory", "/root/workspace")
            ?: "/root/workspace"
        set(v) = prefs.edit().putString("workingDirectory", v).apply()
    var toolTimeoutSeconds: Int
        get() = prefs.getInt("toolTimeoutSeconds", 180)
        set(v) = prefs.edit().putInt("toolTimeoutSeconds", v).apply()
    var approvalTimeoutSeconds: Int
        get() = prefs.getInt("approvalTimeoutSeconds", 600)
        set(v) = prefs.edit().putInt("approvalTimeoutSeconds", v).apply()
    var providerTimeoutSeconds: Int
        get() = prefs.getInt("providerTimeoutSeconds", 120)
        set(v) = prefs.edit().putInt("providerTimeoutSeconds", v).apply()
    var maxSteps: Int
        get() = prefs.getInt("maxSteps", 24)
        set(v) = prefs.edit().putInt("maxSteps", v).apply()
    var cacheEnabled: Boolean
        get() = prefs.getBoolean("cacheEnabled", true)
        set(v) = prefs.edit().putBoolean("cacheEnabled", v).apply()
    /** Hermes-style background memory review after each finished
     *  turn. Default on; the engine skips trivial turns itself. */
    var autoMemory: Boolean
        get() = prefs.getBoolean("autoMemory", true)
        set(v) = prefs.edit().putBoolean("autoMemory", v).apply()
    var cacheTtlSeconds: Int
        get() = prefs.getInt("cacheTtlSeconds", 3600)
        set(v) = prefs.edit().putInt("cacheTtlSeconds", v).apply()
    /** One regex per line. Deny always wins; allow skips the approval
     *  card only for commands the user listed here. */
    var allowCommands: String
        get() = prefs.getString("allowCommands", "") ?: ""
        set(v) = prefs.edit().putString("allowCommands", v).apply()
    var denyCommands: String
        get() = prefs.getString("denyCommands", "") ?: ""
        set(v) = prefs.edit().putString("denyCommands", v).apply()
    /** Session display toggles (Hermes-style session settings sheet):
     *  show tool-call notes in chat, and fold them away once a turn
     *  finishes instead of leaving them under the answer. */
    var showToolCalls: Boolean
        get() = prefs.getBoolean("showToolCalls", true)
        set(v) = prefs.edit().putBoolean("showToolCalls", v).apply()
    var foldFinishedTurns: Boolean
        get() = prefs.getBoolean("foldFinishedTurns", true)
        set(v) = prefs.edit().putBoolean("foldFinishedTurns", v).apply()
    var pluginAllowHashes: String
        get() = prefs.getString("pluginAllowHashes", "") ?: ""
        set(v) = prefs.edit().putString("pluginAllowHashes", v).apply()
    /** Permanent per-domain network permission, one hostname per
     *  line (*.example.com covers subdomains). Fetch/upload commands
     *  whose every URL host is listed skip the approval card. */
    var allowedDomains: String
        get() = prefs.getString("allowedDomains", "") ?: ""
        set(v) = prefs.edit().putString("allowedDomains", v).apply()

    /** One-time migration marker: versions up to 0.2.7 installed a
     *  separate 9Router process. It is removed once, on first start
     *  after updating; provider/model features are native now. */
    var legacyGatewayRemoved: Boolean
        get() = prefs.getBoolean("legacy-gateway-removed-v1", false)
        set(v) = prefs.edit().putBoolean("legacy-gateway-removed-v1", v).apply()

    /** Drop every preference that only existed for the removed
     *  process, including its encrypted password and local key. */
    fun clearLegacyGatewayPrefs() {
        prefs.edit()
            .remove("stage0Status").remove("stage0Log")
            .remove("9router-password-stored")
            .remove("key-9router-password").remove("key-9router-local-key")
            .apply()
    }

    /** Which chat was open last, so reopening the app returns to it
     *  instead of whichever session happens to sort first. */
    var currentSessionId: String
        get() = prefs.getString("currentSessionId", "") ?: ""
        set(v) = prefs.edit().putString("currentSessionId", v).apply()

    fun apiKey(providerId: String): String =
        prefs.getString("key-$providerId", "")?.takeIf { it.isNotBlank() }
            ?.let { KeyVault.decrypt(it) } ?: ""
    fun setApiKey(providerId: String, key: String) {
        prefs.edit().putString("key-$providerId",
            if (key.isBlank()) "" else KeyVault.encrypt(key.trim())).apply()
    }
    fun hasKey(providerId: String): Boolean =
        prefs.getString("key-$providerId", "")?.isNotBlank() == true

    /** Random token for the app-to-engine bridge on localhost. Stored
     *  under a v2 name on purpose: the v1 token travelled through the
     *  engine's environment, where the agent's terminal could read it,
     *  so it is treated as leaked and never reused (audit critical 1).
     *  The token now reaches the engine over stdin only. */
    val bridgeToken: String
        get() {
            prefs.getString("bridgeTokenV2", null)?.let { return it }
            val bytes = ByteArray(24); SecureRandom().nextBytes(bytes)
            val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)
            prefs.edit().putString("bridgeTokenV2", token).remove("bridgeToken").apply()
            return token
        }

    private fun linesJson(text: String): JSONArray =
        JSONArray(text.lines().map { it.trim() }.filter { it.isNotEmpty() })

    /** Every app setting the agent may see. Secrets are absent by
     *  construction: providers carry hasKey only, never the key. */
    fun settingsSnapshot(): JSONObject {
        val providers = JSONArray()
        Provider.entries.forEach { p ->
            providers.put(JSONObject().put("id", p.id).put("label", p.label)
                .put("needsKey", p.needsKey).put("hasKey", hasKey(p.id)))
        }
        return JSONObject()
            .put("app", "Fire Agent").put("version", Engine.ENGINE_VERSION)
            .put("provider", provider).put("model", model)
            .put("fallbackProvider", fallbackProvider)
            .put("fallbackModel", fallbackModel)
            .put("providers", providers)
            .put("backgroundMode", backgroundMode)
            .put("mode", if (backgroundMode) "background" else "chat")
            .put("workingDirectory", workingDirectory)
            .put("toolTimeoutSeconds", toolTimeoutSeconds)
            .put("approvalTimeoutSeconds", approvalTimeoutSeconds)
            .put("providerTimeoutSeconds", providerTimeoutSeconds)
            .put("maxSteps", maxSteps)
            .put("cacheEnabled", cacheEnabled)
            .put("cacheTtlSeconds", cacheTtlSeconds)
            .put("autoMemory", autoMemory)
            .put("allowCommands", linesJson(allowCommands))
            .put("denyCommands", linesJson(denyCommands))
            .put("pluginAllowHashes", linesJson(pluginAllowHashes))
            .put("allowedDomains", linesJson(allowedDomains))
            .put("phoneStatus", runCatching {
                PhoneStatus.snapshot(appContext)
            }.getOrElse {
                JSONObject().put("available", false)
                    .put("error", it.message ?: "tidak terbaca")
            })
            .put("androidUiEnabled", runCatching {
                AndroidUiBridge.enabledInSettings(appContext)
            }.getOrDefault(false))
            .put("currentSessionId", currentSessionId)
            .put("writableKeys", JSONArray(AgentSettings.writableKeys))
    }

    /** Apply one agent-requested setting after the user approved it on
     *  the signed card. Validated here again: the engine is not trusted
     *  to have checked. Returns a user-readable result. */
    fun applyAgentSetting(key: String, value: Any?): String {
        val raw = when (value) {
            is JSONArray -> List(value.length()) { value.optString(it) }
                .joinToString("\n")
            null, JSONObject.NULL -> ""
            else -> value.toString()
        }
        val normalized = AgentSettings.validate(key, raw)
        when (key) {
            "provider" -> { if (provider != normalized) model = ""; provider = normalized }
            "model" -> model = normalized
            "fallbackProvider" -> fallbackProvider = normalized
            "fallbackModel" -> fallbackModel = normalized
            "backgroundMode" -> backgroundMode = normalized == "true"
            "workingDirectory" -> workingDirectory = normalized
            "toolTimeoutSeconds" -> toolTimeoutSeconds = normalized.toInt()
            "approvalTimeoutSeconds" -> approvalTimeoutSeconds = normalized.toInt()
            "providerTimeoutSeconds" -> providerTimeoutSeconds = normalized.toInt()
            "maxSteps" -> maxSteps = normalized.toInt()
            "cacheEnabled" -> cacheEnabled = normalized == "true"
            "autoMemory" -> autoMemory = normalized == "true"
            "cacheTtlSeconds" -> cacheTtlSeconds = normalized.toInt()
            "allowCommands" -> allowCommands = normalized
            "denyCommands" -> denyCommands = normalized
            "pluginAllowHashes" -> pluginAllowHashes = normalized
            "allowedDomains" -> allowedDomains = normalized
        }
        return "Pengaturan diterapkan: $key = $normalized"
    }

    /** Routes sent to the engine per chat; keys live in memory only there. */
    fun routes(): JSONArray {
        val arr = JSONArray()
        if (model.isNotBlank())
            arr.put(JSONObject().put("provider", provider).put("model", model)
                .put("key", apiKey(provider)))
        if (fallbackProvider.isNotBlank() && fallbackModel.isNotBlank() &&
            !(fallbackProvider == provider && fallbackModel == model))
            arr.put(JSONObject().put("provider", fallbackProvider)
                .put("model", fallbackModel).put("key", apiKey(fallbackProvider)))
        return arr
    }

    private val file = File(c.filesDir, "sessions.json")
    fun loadSessions(): MutableList<ChatSession> = runCatching {
        if (!file.exists()) return mutableListOf()
        val arr = JSONArray(file.readText())
        Sessions.sorted(List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val msgs = o.optJSONArray("messages") ?: JSONArray()
            ChatSession(o.getString("id"), o.optString("title", "Chat baru"),
                MutableList(msgs.length()) { j ->
                    val m = msgs.getJSONObject(j)
                    ChatMessage(m.optString("role", "agent"), m.optString("text"),
                        m.optLong("time"))
                })
        })
    }.getOrElse { mutableListOf() }

    fun saveSessions(sessions: List<ChatSession>) {
        val arr = JSONArray()
        Sessions.sorted(sessions).forEach { s ->
            val msgs = JSONArray()
            s.messages.forEach { m -> msgs.put(JSONObject().put("role", m.role).put("text", m.text).put("time", m.time)) }
            arr.put(JSONObject().put("id", s.id).put("title", s.title).put("messages", msgs))
        }
        // Write-then-rename, with a direct-write fallback: a silent rename
        // failure must never leave chats unsaved.
        val tmp = File(file.parentFile, "sessions.json.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString())
            tmp.delete()
        }
    }

    /** Append one message to a session by id, reading the file fresh so a
     *  run finishing late cannot overwrite sessions created meanwhile.
     *  Returns the session's messages after the append. */
    fun appendMessage(sessionId: String, message: ChatMessage): List<ChatMessage> {
        val all = loadSessions()
        val session = all.firstOrNull { it.id == sessionId }
            ?: ChatSession(sessionId, "Chat baru").also { all.add(0, it) }
        session.messages += message
        if (message.role == "user" && session.title == "Chat baru")
            session.title = message.text.take(40)
        saveSessions(all)
        return session.messages.toList()
    }
}

/** Small native Markdown model/parser for agent answers. It deliberately
 *  covers the shapes models actually emit here (headings, lists, tables,
 *  code, quotes, emphasis, links) without adding a rendering dependency. */
sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class ListItem(val text: String, val number: Int? = null) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class Code(val language: String, val text: String) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data object Rule : MarkdownBlock
}

data class MarkdownInline(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
    val strike: Boolean = false,
    val link: String? = null,
)

object Markdown {
    private val heading = Regex("""^(#{1,6})\s+(.+?)\s*#*\s*$""")
    private val bullet = Regex("""^\s*[-+*]\s+(.+)$""")
    private val numbered = Regex("""^\s*(\d+)[.)]\s+(.+)$""")
    private val quote = Regex("""^\s*>\s?(.*)$""")
    private val rule = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")
    private val tableDivider = Regex("""^\s*\|?\s*:?-{3,}:?\s*(\|\s*:?-{3,}:?\s*)+\|?\s*$""")
    private val inlinePattern = Regex(
        """(`[^`\n]+`)|(\*\*[^*\n]+?\*\*)|(__[^_\n]+?__)|(~~[^~\n]+?~~)|(\[[^\]\n]+\]\([^)\s]+(?:\s+"[^"]*")?\))|(\*[^*\n]+?\*)|((?<![A-Za-z0-9_])_[^_\n]+?_(?![A-Za-z0-9_]))"""
    )

    private fun cells(line: String): List<String> =
        line.trim().removePrefix("|").removeSuffix("|")
            .split('|').map { it.trim() }

    fun parse(source: String): List<MarkdownBlock> {
        val lines = source.replace("\r\n", "\n").replace('\r', '\n').lines()
        val blocks = mutableListOf<MarkdownBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isBlank()) { i++; continue }
            if (trimmed.startsWith("```")) {
                val language = trimmed.removePrefix("```").trim()
                val body = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    body += lines[i]; i++
                }
                if (i < lines.size) i++
                blocks += MarkdownBlock.Code(language, body.joinToString("\n"))
                continue
            }
            val headingMatch = heading.matchEntire(trimmed)
            if (headingMatch != null) {
                blocks += MarkdownBlock.Heading(
                    headingMatch.groupValues[1].length, headingMatch.groupValues[2])
                i++; continue
            }
            if (rule.matches(trimmed)) {
                blocks += MarkdownBlock.Rule; i++; continue
            }
            if (line.contains('|') && i + 1 < lines.size &&
                tableDivider.matches(lines[i + 1])) {
                val headers = cells(line)
                val rows = mutableListOf<List<String>>()
                i += 2
                while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                    val row = cells(lines[i])
                    rows += List(headers.size) { row.getOrElse(it) { "" } }
                    i++
                }
                blocks += MarkdownBlock.Table(headers, rows)
                continue
            }
            val bulletMatch = bullet.matchEntire(line)
            if (bulletMatch != null) {
                blocks += MarkdownBlock.ListItem(bulletMatch.groupValues[1])
                i++; continue
            }
            val numberedMatch = numbered.matchEntire(line)
            if (numberedMatch != null) {
                blocks += MarkdownBlock.ListItem(
                    numberedMatch.groupValues[2],
                    numberedMatch.groupValues[1].toIntOrNull())
                i++; continue
            }
            if (quote.matches(line)) {
                val body = mutableListOf<String>()
                while (i < lines.size) {
                    val m = quote.matchEntire(lines[i]) ?: break
                    body += m.groupValues[1]; i++
                }
                blocks += MarkdownBlock.Quote(body.joinToString("\n").trim())
                continue
            }
            val body = mutableListOf(trimmed)
            i++
            while (i < lines.size && lines[i].isNotBlank()) {
                val next = lines[i]
                val nextTrimmed = next.trim()
                if (nextTrimmed.startsWith("```") || heading.matches(nextTrimmed) ||
                    rule.matches(nextTrimmed) || bullet.matches(next) ||
                    numbered.matches(next) || quote.matches(next) ||
                    (next.contains('|') && i + 1 < lines.size &&
                        tableDivider.matches(lines[i + 1]))) break
                body += nextTrimmed; i++
            }
            blocks += MarkdownBlock.Paragraph(body.joinToString("\n"))
        }
        return blocks
    }

    fun inline(source: String, bold: Boolean = false, italic: Boolean = false,
               strike: Boolean = false, link: String? = null): List<MarkdownInline> {
        val out = mutableListOf<MarkdownInline>()
        var pos = 0
        for (match in inlinePattern.findAll(source)) {
            if (match.range.first > pos) {
                out += MarkdownInline(
                    source.substring(pos, match.range.first)
                        .replace("\\*", "*").replace("\\_", "_")
                        .replace("\\`", "`"),
                    bold, italic, false, strike, link)
            }
            val token = match.value
            when {
                token.startsWith("`") -> out += MarkdownInline(
                    token.drop(1).dropLast(1), bold, italic, true, strike, link)
                token.startsWith("**") || token.startsWith("__") -> out += inline(
                    token.drop(2).dropLast(2), true, italic, strike, link)
                token.startsWith("~~") -> out += inline(
                    token.drop(2).dropLast(2), bold, italic, true, link)
                token.startsWith("[") -> {
                    val close = token.indexOf("](")
                    val label = token.substring(1, close)
                    val url = token.substring(close + 2).dropLast(1)
                        .substringBefore(' ').trim('<', '>')
                    out += inline(label, bold, italic, strike, url)
                }
                token.startsWith("*") || token.startsWith("_") -> out += inline(
                    token.drop(1).dropLast(1), bold, true, strike, link)
            }
            pos = match.range.last + 1
        }
        if (pos < source.length) {
            out += MarkdownInline(
                source.substring(pos).replace("\\*", "*")
                    .replace("\\_", "_").replace("\\`", "`"),
                bold, italic, false, strike, link)
        }
        return out.filter { it.text.isNotEmpty() }
    }
}

data class WorkspaceEntry(
    val name: String,
    val relativePath: String,
    val directory: Boolean,
    val size: Long,
    val modified: Long,
    val outsideWorkspace: Boolean = false,
)

data class FilePreview(val text: String, val truncated: Boolean, val binary: Boolean)

/** Read-only workspace browsing. Canonical paths are checked so a symlink
 *  planted in the workspace cannot turn the explorer into a browser for
 *  the engine files, credentials, or the rest of Ubuntu. */
object WorkspaceFiles {
    private fun under(root: File, file: File): Boolean {
        val rootPath = root.canonicalPath
        val path = file.canonicalPath
        return path == rootPath || path.startsWith(rootPath + File.separator)
    }

    fun resolve(root: File, relativePath: String): File? {
        val clean = relativePath.trim().trim('/')
        val target = if (clean.isEmpty()) root else File(root, clean)
        return target.takeIf { under(root, it) }
    }

    fun list(root: File, relativePath: String, limit: Int = 500): List<WorkspaceEntry> {
        val dir = resolve(root, relativePath) ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        val base = relativePath.trim().trim('/')
        return (dir.listFiles()?.toList() ?: emptyList())
            .map { file ->
                val outside = !under(root, file)
                WorkspaceEntry(
                    name = file.name,
                    relativePath = if (base.isEmpty()) file.name else "$base/${file.name}",
                    directory = file.isDirectory,
                    size = if (file.isFile) file.length() else 0L,
                    modified = file.lastModified(),
                    outsideWorkspace = outside,
                )
            }
            .sortedWith(compareBy<WorkspaceEntry> { !it.directory }
                .thenBy { it.name.lowercase() })
            .take(limit)
    }

    fun preview(file: File, maxBytes: Int = 256 * 1024): FilePreview {
        if (!file.isFile) return FilePreview("", false, false)
        val bytes = file.inputStream().use { input ->
            val buffer = ByteArray(maxBytes + 1)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
            }
            buffer.copyOf(total)
        }
        val truncated = bytes.size > maxBytes
        val shown = if (truncated) bytes.copyOf(maxBytes) else bytes
        val binary = shown.any { it == 0.toByte() } ||
            shown.count { byte ->
                val value = byte.toInt() and 0xFF
                value < 9 || value in 14..31
            } > shown.size / 20 + 4
        return FilePreview(
            if (binary) "" else String(shown, Charsets.UTF_8),
            truncated, binary)
    }

    fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 ->
            String.format("%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format("%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    /** Last lines of a log without loading an unbounded file into memory. */
    fun tailLines(file: File, maxLines: Int = 500,
                  maxBytes: Int = 256 * 1024): List<String> {
        if (!file.isFile || file.length() == 0L) return emptyList()
        val length = file.length()
        val start = maxOf(0L, length - maxBytes)
        val bytes = ByteArray((length - start).toInt())
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(bytes)
        }
        var text = String(bytes, Charsets.UTF_8)
        if (start > 0) text = text.substringAfter('\n', text)
        return text.lines().filter { it.isNotBlank() }.takeLast(maxLines)
    }
}
