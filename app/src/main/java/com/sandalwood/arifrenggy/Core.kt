package com.sandalwood.arifrenggy

import android.content.Context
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

class Store(c: Context) {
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
