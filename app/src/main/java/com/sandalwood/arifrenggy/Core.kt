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
import java.io.FileOutputStream
import java.io.RandomAccessFile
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

data class ChatMessage(val role: String, val text: String,
                       val time: Long = System.currentTimeMillis(),
                       // Stable id for live timeline segments, so a
                       // segment saved mid-run can be updated in place
                       // instead of duplicated at the end of the run.
                       // Empty for ordinary messages and old files.
                       val id: String = "")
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

    /** Whole conversation as Markdown, complete: every saved
     *  message in order with its timestamp, plus live segments
     *  (streaming text, tool cards, notes) not yet persisted, so
     *  exporting mid-run cannot silently drop the tail. Nothing
     *  is trimmed or truncated. */
    fun exportMarkdown(session: ChatSession,
                       liveSegments: List<String> = emptyList()): String =
        buildString {
            append("# ")
                .append(session.title.ifBlank { "Obrolan Fire Agent" })
                .append("\n\nDiekspor dari Fire Agent · ")
                .append(session.messages.size).append(" pesan.\n")
            val fmt = java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm", java.util.Locale.US)
            for (m in session.messages) {
                append("\n## ")
                    .append(when (m.role) {
                        "user" -> "Kamu"
                        "tool" -> "Tool calls"
                        else -> "Fire Agent"
                    })
                if (m.time > 0) append(" · ")
                    .append(fmt.format(java.util.Date(m.time)))
                append("\n\n").append(m.text).append("\n")
            }
            val saved = session.messages.map { it.text }.toSet()
            val extra = liveSegments.filter {
                it.isNotBlank() && it !in saved }
            if (extra.isNotEmpty()) {
                append("\n## Sedang berjalan (belum tersimpan)\n")
                extra.forEach { append("\n").append(it).append("\n") }
            }
        }

    /** Insert a message, or replace the earlier copy of the same
     *  timeline segment (same non-blank id) in place, keeping its
     *  original position and time. This is what makes saving the
     *  timeline during a run idempotent: the final save updates the
     *  mid-run copies instead of appending duplicates. Returns the
     *  session's messages after the upsert. */
    fun upsertMessage(sessions: MutableList<ChatSession>, sessionId: String,
                      message: ChatMessage): List<ChatMessage> {
        val session = sessions.firstOrNull { it.id == sessionId }
            ?: ChatSession(sessionId, "Chat baru").also { sessions.add(0, it) }
        val at = if (message.id.isBlank()) -1 else
            session.messages.indexOfFirst { it.id == message.id }
        if (at >= 0) session.messages[at] =
            message.copy(time = session.messages[at].time)
        else session.messages += message
        if (message.role == "user" && session.title == "Chat baru")
            session.title = message.text.take(40)
        return session.messages.toList()
    }

    fun sorted(sessions: List<ChatSession>): MutableList<ChatSession> =
        sessions.sortedByDescending { it.updatedAt }.toMutableList()

    fun pruneEmpty(sessions: List<ChatSession>, keepId: String?): MutableList<ChatSession> =
        sorted(sessions.filter { it.messages.isNotEmpty() || it.id == keepId })
}

enum class Provider(val id: String, val label: String, val needsKey: Boolean, val hint: String) {
    OpenRouter("openrouter", "OpenRouter", true, "API key dari openrouter.ai/keys. Semua model ditampilkan."),
    Glm("glm", "GLM (Z AI)", true,
        "API key dari z.ai."),
    Gemini("gemini", "Gemini", true,
        "API key dari Google AI Studio. Semua model chat ditampilkan."),
    Groq("groq", "Groq", true, "API key dari console.groq.com. Semua model ditampilkan."),
    Cohere("cohere", "Cohere", true,
        "Trial key Cohere hanya untuk non-komersial, bukan produksi."),
    Nvidia("nvidia", "NVIDIA NIM", true,
        "API key dari build.nvidia.com, perlu verifikasi nomor HP."),
    OpenCode("opencode", "OpenCode", false, "Model free tanpa login/API key. Model berbayar Console butuh API key opsional."),
    Antigravity("antigravity", "Antigravity", false,
        "Login akun Google lewat Terminal dengan perintah agy. Gateway belum bisa memakai tokennya, jadi model chat memakai provider lain dulu."),
}

/** Providers whose account is connected for chat. Antigravity's
 *  Terminal login cannot serve chat models yet, so it never appears
 *  in the chat model picker. */
fun connectedChatProviders(hasKey: (String) -> Boolean): List<Provider> =
    Provider.entries.filter { it.id == "opencode" || (it.needsKey && hasKey(it.id)) }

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

    fun messageWithAttachments(text: String, ubuntuPaths: List<String>): String =
        messageWithAttachmentMeta(text, ubuntuPaths.map {
            AttachmentMeta(it.substringAfterLast('/'), it, mimeForName(it))
        })

    /** Attachment lines are the single Android-to-engine contract.
     *  The saved path list survives in history; image lines carry
     *  display metadata inline after the path:
     *  "- /root/workspace/uploads/1/foto.jpg (image/jpeg, 1.2 MB, 4032x3024)"
     *  The engine parses the path, ignores the parenthesised
     *  metadata, and verifies the file itself by magic bytes. */
    fun messageWithAttachmentMeta(text: String,
                                  attachments: List<AttachmentMeta>): String {
        if (attachments.isEmpty()) return text
        val body = text.ifBlank { "Tolong baca lampiran berikut." }
        return body + "\n\n[Lampiran masuk ke workspace Ubuntu]\n" +
            attachments.joinToString("\n") { "- " + it.describe() }
    }

    private val imageExtensions = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")

    fun isImageMime(mime: String): Boolean =
        mime.lowercase().startsWith("image/")

    fun isImageName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in imageExtensions

    /** Formats the engine actually sends to a vision model. Other
     *  image formats still get thumbnails and a workspace copy,
     *  but the UI must say they are not sent as image content. */
    private val visionImageExtensions = setOf(
        "jpg", "jpeg", "png", "gif", "webp")

    fun isVisionImageName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in visionImageExtensions

    fun mimeForName(name: String): String =
        when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            "pdf" -> "application/pdf"
            "txt", "md" -> "text/plain"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }

    /** Ubuntu paths referenced by a saved user message, in order.
     *  Only paths that stay inside the uploads folder count, so a
     *  crafted message cannot point a thumbnail at other files. */
    fun attachmentPathsInMessage(text: String): List<String> =
        text.lines().mapNotNull { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("- /root/workspace/uploads/")) null
            else {
                val path = trimmed.removePrefix("- ")
                    .substringBefore(" (").trim()
                val segments = path.removePrefix(
                    "/root/workspace/uploads/").split('/')
                if (segments.any { it.isBlank() || it == "." ||
                        it == ".." || '\\' in it }) null
                else path
            }
        }

    /** User-visible text without the attachment block; the bubble
     *  shows thumbnails/chips for the files instead of raw paths. */
    fun displayTextWithoutAttachments(text: String): String {
        val marker = "\n\n[Lampiran masuk ke workspace Ubuntu]"
        val at = text.indexOf(marker)
        return if (at < 0) text else text.substring(0, at)
    }
}

/** One attachment as copied into Ubuntu. Its metadata is written
 *  inline after the path in the saved user message (see
 *  Uploads.messageWithAttachmentMeta); there is no separate
 *  structured attachments payload. Width/height are 0 when the
 *  picker could not read them. */
data class AttachmentMeta(
    val name: String,
    val path: String,
    val mime: String,
    val size: Long = -1,
    val width: Int = 0,
    val height: Int = 0,
) {
    val isImage: Boolean get() =
        Uploads.isImageMime(mime) || Uploads.isImageName(name)
    val isVisionImage: Boolean get() = Uploads.isVisionImageName(name)

    fun describe(): String {
        if (!isImage) return path
        val parts = mutableListOf(mime)
        if (size >= 0) parts += Uploads.formatSize(size)
        if (width > 0 && height > 0) parts += "${width}x$height"
        return path + " (" + parts.joinToString(", ") + ")"
    }
}

enum class VisionSupport { VISION, TEXT_ONLY, UNKNOWN }

/** Honest image-capability guess from the model name. The picker
 *  only has model id strings, no capability metadata, so this is a
 *  name-pattern table for the providers Fire Agent actually lists:
 *  known vision families, known text-only families, and UNKNOWN
 *  for everything else (the UI says so instead of promising). */
object VisionModels {
    // Keep this table in step with _VISION_MARKERS in
    // fire_engine/vision.py so the Chat marker and the engine's
    // routing never disagree.
    private val visionPatterns = listOf(
        "vision", "-vl", "_vl", "vl-", "llava", "pixtral",
        "gpt-4o", "gpt-4.1", "gpt-5", "claude", "gemini",
        "glm-4.6v", "glm-4.5v", "glm-4v", "qwen2-vl",
        "qwen2.5-vl", "qwen3-vl", "internvl", "moondream",
        "nemotron-3.5-super-vl", "llama-4-scout",
        "llama-4-maverick", "command-a-vision", "command-a-plus",
        "gemma-3", "gemma-4", "muse-glimmer")
    private val textOnlyPatterns = listOf(
        "glm-4.7-flash", "glm-4.5-flash", "command-a-reasoning",
        "command-r", "deepseek", "llama-3.1", "llama-3.3",
        "mixtral", "coder", "gemma-2", "phi-3-mini", "phi-4-mini")

    fun support(providerId: String, model: String): VisionSupport {
        val name = model.lowercase().removeSuffix(":free")
        if (name.isBlank()) return VisionSupport.UNKNOWN
        if (listOf("embedding", "tts", "whisper").any { it in name })
            return VisionSupport.TEXT_ONLY
        if (visionPatterns.any { it in name }) return VisionSupport.VISION
        if (textOnlyPatterns.any { it in name }) return VisionSupport.TEXT_ONLY
        return VisionSupport.UNKNOWN
    }

    /** Short marker for the model button; empty when unknown. */
    fun marker(providerId: String, model: String): String =
        when (support(providerId, model)) {
            VisionSupport.VISION -> "bisa gambar"
            VisionSupport.TEXT_ONLY -> "teks saja"
            VisionSupport.UNKNOWN -> ""
        }

    /** Warning shown when an image is attached, or null when the
     *  model is known to accept images. */
    fun imageWarning(providerId: String, model: String): String? =
        when (support(providerId, model)) {
            VisionSupport.VISION -> null
            VisionSupport.TEXT_ONLY ->
                "Model $model teks saja: gambar terlampir tidak akan " +
                    "dikenali model ini. File tetap disalin ke workspace."
            VisionSupport.UNKNOWN ->
                "Kemampuan gambar model $model belum diketahui: gambar " +
                    "terlampir mungkin tidak dikenali model ini."
        }
}

/** One-or-two-line summary for the compact approval pop-up. The full
 *  command stays available behind Detail; this never replaces it. */
fun approvalSummary(command: String, maxChars: Int = 180): String {
    val collapsed = command.trim().replace(Regex("\\s+"), " ")
    if (collapsed.length <= maxChars) return collapsed
    return collapsed.take(maxChars - 1).trimEnd() + "…"
}

/** What a finished run must persist. A failure message is always
 *  appended after whatever partial text and tool cards already
 *  appeared, so a run that dies mid-answer never loses the reason.
 *  A successful run with no text still gets its closing message. */
object RunOutcome {
    fun failureMessage(error: String?): String =
        "Gagal: " + (error?.takeIf { it.isNotBlank() }
            ?: "penyebab tidak diketahui")

    fun shouldAppendFinal(hasPersistedText: Boolean,
                          failed: Boolean): Boolean =
        failed || !hasPersistedText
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
/** Keputusan persetujuan pengguna (keputusan Arif 2026-12-23).
 *  Kontrak ke engine (usulan anggota 2, diselaraskan koordinator):
 *  POST /approve {requestId, approvalId, approved, decision, signature}
 *  decision salah satu "reject" | "tell" | "once" | "always" |
 *  "session_total"; approved hanya untuk once/always/session_total.
 *  "tell" = ditolak sambil memberi alasan (field "reason", pola
 *  approval tell Hermes) yang diteruskan engine ke agent.
 *  Tanda tangan mencakup decision
 *  (lihat ApprovalKey.message) agar lingkup izin tidak bisa diubah
 *  di tengah jalan. */
enum class ApprovalDecision(val wire: String) {
    REJECT("reject"), TELL("tell"), ONCE("once"), ALWAYS("always"),
    SESSION_TOTAL("session_total");
    val approved: Boolean get() =
        this == ONCE || this == ALWAYS || this == SESSION_TOTAL
    companion object {
        fun fromWire(wire: String): ApprovalDecision =
            entries.firstOrNull { it.wire == wire } ?: REJECT
    }
}

/** Antrean pesan composer (pola queue Hermes): saat agent bekerja,
 *  pesan berikutnya antre dan terkirim berurutan; tiap antrean bisa
 *  dibatalkan sebelum terkirim. Logika murni agar bisa diuji. */
object MessageQueue {
    const val MAX_QUEUED = 10
    fun <T> enqueue(queue: List<T>, item: T): List<T>? =
        if (queue.size >= MAX_QUEUED) null else queue + item
    fun <T> cancel(queue: List<T>, index: Int): List<T> =
        if (index in queue.indices)
            queue.filterIndexed { i, _ -> i != index } else queue
    fun <T> next(queue: List<T>): Pair<T, List<T>>? =
        queue.firstOrNull()?.let { it to queue.drop(1) }
}

/** Status agent jujur dari state yang sudah ada, bukan status
 *  palsu: persetujuan > tool jalan > menyalin > berpikir. */
enum class AgentStatus(val label: String) {
    THINKING("Sedang berpikir…"),
    TOOL("Menjalankan tool…"),
    APPROVAL("Menunggu persetujuanmu"),
    COPYING("Menyalin lampiran ke Ubuntu…"),
    DONE("Selesai"),
    FAILED("Gagal"),
    IDLE("");
    val active: Boolean get() = this != IDLE && this != DONE && this != FAILED
}

object AgentStatusLogic {
    fun derive(working: Boolean, backgroundWorking: Boolean,
               approvalPending: Boolean, toolRunning: Boolean,
               copyingAttachments: Boolean): AgentStatus = when {
        approvalPending -> AgentStatus.APPROVAL
        toolRunning -> AgentStatus.TOOL
        copyingAttachments -> AgentStatus.COPYING
        working || backgroundWorking -> AgentStatus.THINKING
        else -> AgentStatus.IDLE
    }
}

enum class ApiKeyStatus { MISSING, OK, UNREADABLE }

object ApiKeyLogic {
    /** Status jujur API key: tersimpan tapi dekripsi kosong = rusak,
     *  bukan terhubung. */
    fun status(stored: String?, decrypted: String): ApiKeyStatus = when {
        stored.isNullOrBlank() -> ApiKeyStatus.MISSING
        decrypted.isBlank() -> ApiKeyStatus.UNREADABLE
        else -> ApiKeyStatus.OK
    }
}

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

    /** v2 message binds the permission scope into the signature, so
     *  "once" can never be upgraded to "always" after signing. */
    fun message(requestId: String, approvalId: String,
                decision: ApprovalDecision): String =
        "fire-approve-v2\n$requestId\n$approvalId\n${decision.wire}"

    /** Raw r||s signature, base64url, as the engine's verifier expects. */
    fun sign(requestId: String, approvalId: String, approved: Boolean): String =
        signMessage(message(requestId, approvalId, approved))

    fun sign(requestId: String, approvalId: String,
             decision: ApprovalDecision): String =
        signMessage(message(requestId, approvalId, decision))

    /** Tell binds the reason into the signature too, so the words
     *  the agent receives are the words the user typed. */
    fun sign(requestId: String, approvalId: String,
             decision: ApprovalDecision, reason: String): String =
        signMessage(message(requestId, approvalId, decision) +
            if (reason.isBlank()) "" else "\n" + reason.trim())

    private fun signMessage(msg: String): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair().private)
        signer.update(msg.toByteArray())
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

    /** Validate the MCP server JSON the user pastes. Returns compact JSON. */
    fun validateMcp(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return "[]"
        val arr = try {
            JSONArray(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("MCP harus JSON array")
        }
        require(arr.length() <= 5) { "MCP maksimal 5 server" }
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i)
                ?: throw IllegalArgumentException("MCP server ke-${i + 1} harus object")
            val name = item.optString("name").trim().ifEmpty { "server${i + 1}" }
            require(name.length <= 64) { "Nama server MCP maksimal 64 karakter" }
            val clean = JSONObject().put("name", name)
            val url = item.optString("url").trim()
            val command = item.optString("command").trim()
            require(url.isNotEmpty() xor command.isNotEmpty()) {
                "Server $name butuh url atau command" }
            if (url.isNotEmpty()) {
                require(url.startsWith("http://") || url.startsWith("https://")) {
                    "URL server $name harus http/https" }
                require(url.length <= 500) { "URL server $name terlalu panjang" }
                clean.put("url", url)
            } else {
                require(command.length <= 200) { "Command server $name terlalu panjang" }
                val args = item.optJSONArray("args") ?: JSONArray()
                require(args.length() <= 20) { "args server $name maksimal 20" }
                val argList = JSONArray()
                for (j in 0 until args.length()) {
                    val a = args.optString(j)
                    require(a.length <= 200) { "Argumen server $name terlalu panjang" }
                    argList.put(a)
                }
                clean.put("command", command).put("args", argList)
            }
            val timeout = item.optInt("timeout", 20)
            require(timeout in 5..300) { "timeout server $name harus 5-300 detik" }
            clean.put("timeout", timeout)
            out.put(clean)
        }
        return out.toString()
    }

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
            // Not in writableKeys: only the engine forwards the
            // user's signed "Selalu" decision as this setting.
            "permissionGrants" -> value.lines().map { it.trim() }
                .filter { it.isNotEmpty() }.distinct().also { items ->
                    require(items.size <= 100) {
                        "permissionGrants maksimal 100 izin" }
                    items.forEach {
                        require(it.length <= 200 &&
                            it.matches(Regex(
                                "(net|cmd|file-write):[^\\s]+"))) {
                            "Izin tidak valid: $it" } }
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

    /** Next run epoch seconds after [nowSeconds] (local time daily/cron). */
    fun nextAfter(intervalMinutes: Int?, dailyTime: String?, nowSeconds: Long,
                  cron: String? = null): Long {
        val expression = cron?.trim().orEmpty()
        if (expression.isNotEmpty()) {
            cronNext(expression, nowSeconds)?.let { return it }
            return nowSeconds + 3600
        }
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

    private fun cronField(spec: String, min: Int, max: Int): Set<Int>? {
        val values = mutableSetOf<Int>()
        for (raw in spec.split(",")) {
            val part = raw.trim()
            if (part.isEmpty()) return null
            val pieces = part.split("/")
            if (pieces.size > 2) return null
            val step = if (pieces.size == 2)
                pieces[1].toIntOrNull()?.coerceIn(1, 60) ?: return null else 1
            val range = pieces[0]
            val from: Int
            val to: Int
            when {
                range == "*" -> {
                    from = min
                    to = max
                }
                range.contains('-') -> {
                    val bits = range.split('-')
                    val a = bits.getOrNull(0)?.toIntOrNull() ?: return null
                    val b = bits.getOrNull(1)?.toIntOrNull() ?: return null
                    from = a
                    to = b
                }
                else -> {
                    val a = range.toIntOrNull() ?: return null
                    from = a
                    to = max
                }
            }
            if (from < min || to < min || from > max || to > max) return null
            var value = from.coerceIn(min, max)
            val end = to.coerceIn(min, max)
            while (value <= end) {
                values += value
                value += step
            }
        }
        return values
    }

    /** Next epoch for a 5-field cron (Sunday=0, 7 also Sunday), or null. */
    fun cronNext(expression: String, nowSeconds: Long): Long? {
        val parts = expression.trim().split(Regex("\\s+"))
        if (parts.size != 5) return null
        val minutes = cronField(parts[0], 0, 59) ?: return null
        val hours = cronField(parts[1], 0, 23) ?: return null
        val days = cronField(parts[2], 1, 31) ?: return null
        val months = cronField(parts[3], 1, 12) ?: return null
        val weekdaysRaw = cronField(parts[4], 0, 7) ?: return null
        val weekdays = weekdaysRaw.map { if (it == 7) 0 else it }.toSet()
        val domRestricted = parts[2] != "*"
        val dowRestricted = parts[4] != "*"
        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = nowSeconds * 1000
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        cal.add(java.util.Calendar.MINUTE, 1)
        repeat(60 * 24 * 400) {
            val dom = cal.get(java.util.Calendar.DAY_OF_MONTH)
            val dow = (cal.get(java.util.Calendar.DAY_OF_WEEK) + 6) % 7
            val dayOk = days.contains(dom)
            val weekdayOk = weekdays.contains(dow)
            val dayMatch = when {
                domRestricted && dowRestricted -> dayOk || weekdayOk
                domRestricted -> dayOk
                dowRestricted -> weekdayOk
                else -> true
            }
            if (minutes.contains(cal.get(java.util.Calendar.MINUTE)) &&
                hours.contains(cal.get(java.util.Calendar.HOUR_OF_DAY)) &&
                months.contains(cal.get(java.util.Calendar.MONTH) + 1) &&
                dayMatch) {
                return cal.timeInMillis / 1000
            }
            cal.add(java.util.Calendar.MINUTE, 1)
        }
        return null
    }
}


/**
 * Crash- and race-safe storage for sessions.json.
 *
 * Every read-modify-write runs under one process-wide lock, so a chat
 * run, a scheduled run, and drawer edits (rename/delete/new chat)
 * using different Store instances can no longer read the same old
 * snapshot and overwrite each other's appends. Callers must go
 * through [update] with a fresh read inside the lock; saving a stale
 * in-memory list is what used to lose messages.
 *
 * Writes go to a temp file, are fsynced, then renamed over the main
 * file. The previous good copy is kept as sessions.json.bak. If the
 * main file is corrupt, it is quarantined to
 * sessions.json.corrupt-<time> (never silently overwritten) and the
 * backup is restored; with no usable backup the caller gets an empty
 * list and the corrupt bytes stay on disk for recovery.
 *
 * The codec is injected so this logic is unit-testable on the JVM
 * without Android's org.json stub.
 */
object SessionFile {
    private val lock = Any()

    fun load(file: File, backup: File,
             parse: (String) -> MutableList<ChatSession>):
            MutableList<ChatSession> =
        synchronized(lock) { loadLocked(file, backup, parse) }

    fun save(file: File, backup: File, text: String,
             parse: (String) -> MutableList<ChatSession>) {
        synchronized(lock) { saveLocked(file, backup, text, parse) }
    }

    /** Atomic read-modify-write: [transform] sees the sessions as
     *  they are on disk right now, inside the lock. */
    fun update(file: File, backup: File,
               parse: (String) -> MutableList<ChatSession>,
               encode: (List<ChatSession>) -> String,
               transform: (MutableList<ChatSession>) -> List<ChatSession>):
            MutableList<ChatSession> = synchronized(lock) {
        val next = Sessions.sorted(transform(loadLocked(file, backup, parse)))
        saveLocked(file, backup, encode(next), parse)
        next
    }

    private fun loadLocked(file: File, backup: File,
                           parse: (String) -> MutableList<ChatSession>):
            MutableList<ChatSession> {
        if (file.exists()) {
            runCatching { return parse(file.readText()) }
            // Corrupt main file: preserve the bytes, then fall back
            // to the backup instead of returning empty and letting
            // the next save overwrite the old sessions.
            quarantine(file)
        }
        return restoreBackup(file, backup, parse) ?: mutableListOf()
    }

    private fun restoreBackup(file: File, backup: File,
                              parse: (String) -> MutableList<ChatSession>):
            MutableList<ChatSession>? {
        if (!backup.exists()) return null
        val text = runCatching { backup.readText() }.getOrNull() ?: return null
        val sessions = runCatching { parse(text) }.getOrNull() ?: return null
        runCatching { writeAtomically(file, text) }
        return sessions
    }

    private fun quarantine(file: File) {
        runCatching {
            val parent = file.parentFile ?: return
            var target = File(parent,
                file.name + ".corrupt-" + System.currentTimeMillis())
            var n = 1
            while (target.exists()) {
                target = File(parent, file.name + ".corrupt-" +
                    System.currentTimeMillis() + "-" + n++)
            }
            if (!file.renameTo(target)) {
                file.copyTo(target)
                file.delete()
            }
        }
    }

    private fun saveLocked(file: File, backup: File, text: String,
                           parse: (String) -> MutableList<ChatSession>) {
        file.parentFile?.mkdirs()
        // Keep the previous good copy as backup. A corrupt current
        // file must never replace a good backup.
        if (file.exists()) {
            val current = runCatching { file.readText() }.getOrNull()
            if (current != null &&
                    runCatching { parse(current) }.isSuccess)
                writeAtomically(backup, current)
        }
        writeAtomically(file, text)
    }

    private fun writeAtomically(target: File, text: String) {
        val parent = target.parentFile
        parent?.mkdirs()
        val tmp = File(parent, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (tmp.renameTo(target)) { syncDir(parent); return }
        // Rename over an existing file fails on some filesystems.
        if (target.exists()) target.delete()
        if (tmp.renameTo(target)) { syncDir(parent); return }
        // Last resort, as before: a silent rename failure must never
        // leave chats unsaved. The backup still holds the previous
        // good copy if this direct write is interrupted.
        target.writeText(text)
        tmp.delete()
        syncDir(parent)
    }

    private fun syncDir(dir: File?) {
        if (dir == null) return
        runCatching { RandomAccessFile(dir, "r").use { it.fd.sync() } }
    }
}


data class Route(val provider: String, val model: String,
                 val chosenModel: String = "")

object RouteBuilder {
    fun build(autoModel: Boolean, provider: String, model: String,
              fallbackProvider: String, fallbackModel: String,
              connectedProviders: List<String>): List<Route> {
        val routes = mutableListOf<Route>()
        if (autoModel) {
            val ordered = (listOf(provider) + connectedProviders)
                .filter { it.isNotBlank() }.distinct()
            ordered.forEach { p ->
                routes += Route(p, "auto",
                    if (p == provider) model else "")
            }
        } else if (model.isNotBlank()) {
            routes += Route(provider, model)
        }
        if (fallbackProvider.isNotBlank() && fallbackModel.isNotBlank() &&
            routes.none { it.provider == fallbackProvider &&
                          it.model == fallbackModel })
            routes += Route(fallbackProvider, fallbackModel)
        return routes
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
    /** Mode Otomatis: engine memilih dan mengganti model di
     *  belakang saat satu model limit, pekerjaan berlanjut. */
    var autoModel: Boolean
        get() = prefs.getBoolean("autoModel", false)
        set(v) = prefs.edit().putBoolean("autoModel", v).apply()
    /** Model Mode Otomatis yang sedang terkunci sementara.
     *  Persisten walau pindah chat atau restart APK; hanya
     *  berganti saat engine mengumumkan kunci baru (limit habis
     *  atau model teks saja padahal perintah butuh tool). */
    var lockedAutoModel: String
        get() = prefs.getString("lockedAutoModel", "") ?: ""
        set(v) = prefs.edit().putString("lockedAutoModel", v).apply()
    // Mode latar selalu aktif otomatis (keputusan Arif): tidak ada
    // toggle di Pengaturan dan tidak bisa dimatikan dari mana pun.
    var backgroundMode: Boolean
        get() = true
        set(v) { prefs.edit().putBoolean("backgroundMode", true).apply() }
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

    var mcpServers: String
        get() = prefs.getString("mcpServers", "[]") ?: "[]"
        set(v) = prefs.edit().putString("mcpServers", v).apply()

    /** Permanent "Selalu" grants from the approval card, one
     *  actionKey per line. Only the user's signed card decision
     *  creates these; the agent cannot write this setting. */
    var permissionGrants: String
        get() = prefs.getString("permissionGrants", "") ?: ""
        set(v) = prefs.edit().putString("permissionGrants", v).apply()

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
    fun apiKeyStatus(providerId: String): ApiKeyStatus {
        val stored = prefs.getString("key-$providerId", "")
        return ApiKeyLogic.status(stored,
            if (stored.isNullOrBlank()) "" else KeyVault.decrypt(stored))
    }
    /** Terhubung hanya bila key benar-benar terbaca; key rusak tidak
     *  masuk model picker dan tidak dipakai chat. */
    fun hasKey(providerId: String): Boolean =
        apiKeyStatus(providerId) == ApiKeyStatus.OK
    fun clearApiKey(providerId: String) {
        prefs.edit().remove("key-$providerId").apply()
    }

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
            .put("autoModel", autoModel)
            .put("lockedAutoModel", lockedAutoModel)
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
            .put("mcpServers", mcpServers)
            .put("permissionGrants", linesJson(permissionGrants))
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
            "permissionGrants" -> permissionGrants = normalized
        }
        return "Pengaturan diterapkan: $key = $normalized"
    }

    /** Routes sent to the engine per chat; keys live in memory only there. */
    fun routes(): JSONArray {
        val arr = JSONArray()
        val connected = connectedChatProviders { hasKey(it) }
            .map { it.id }
        RouteBuilder.build(autoModel, provider, model,
            fallbackProvider, fallbackModel, connected)
            .forEach { route ->
                val o = JSONObject().put("provider", route.provider)
                    .put("model", route.model)
                    .put("key", apiKey(route.provider))
                if (route.chosenModel.isNotBlank())
                    o.put("chosenModel", route.chosenModel)
                arr.put(o)
            }
        return arr
    }

    private val sessionsFile = File(c.filesDir, "sessions.json")
    private val sessionsBackupFile = File(c.filesDir, "sessions.json.bak")

    private fun parseSessions(text: String): MutableList<ChatSession> {
        val arr = JSONArray(text)
        return Sessions.sorted(List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val msgs = o.optJSONArray("messages") ?: JSONArray()
            ChatSession(o.getString("id"), o.optString("title", "Chat baru"),
                MutableList(msgs.length()) { j ->
                    val m = msgs.getJSONObject(j)
                    ChatMessage(m.optString("role", "agent"), m.optString("text"),
                        m.optLong("time"), m.optString("id"))
                })
        })
    }

    private fun encodeSessions(sessions: List<ChatSession>): String {
        val arr = JSONArray()
        Sessions.sorted(sessions).forEach { s ->
            val msgs = JSONArray()
            s.messages.forEach { m ->
                val o = JSONObject().put("role", m.role)
                    .put("text", m.text).put("time", m.time)
                if (m.id.isNotBlank()) o.put("id", m.id)
                msgs.put(o)
            }
            arr.put(JSONObject().put("id", s.id).put("title", s.title)
                .put("messages", msgs))
        }
        return arr.toString()
    }

    /** Corrupt files are quarantined and the backup restored by
     *  [SessionFile]; this never silently returns empty over old
     *  sessions that are still recoverable on disk. */
    fun loadSessions(): MutableList<ChatSession> =
        SessionFile.load(sessionsFile, sessionsBackupFile, ::parseSessions)

    /** Prefer [updateSessions]: saving a list loaded earlier can
     *  overwrite messages appended since. Kept for callers that
     *  genuinely own the whole list. */
    fun saveSessions(sessions: List<ChatSession>) {
        SessionFile.save(sessionsFile, sessionsBackupFile,
            encodeSessions(sessions), ::parseSessions)
    }

    /** Read-modify-write under the sessions lock, against a fresh
     *  read. Rename, delete, new chat, appends, and timeline saves
     *  all go through here so concurrent runs cannot lose each
     *  other's messages. */
    fun updateSessions(
            transform: (MutableList<ChatSession>) -> List<ChatSession>):
            MutableList<ChatSession> =
        SessionFile.update(sessionsFile, sessionsBackupFile,
            ::parseSessions, ::encodeSessions, transform)

    /** Append one message to a session by id. A message with a
     *  non-blank id replaces its earlier copy instead of
     *  duplicating it (live timeline segments). Returns the
     *  session's messages after the append. */
    fun appendMessage(sessionId: String, message: ChatMessage):
            List<ChatMessage> {
        var result: List<ChatMessage> = emptyList()
        updateSessions { all ->
            result = Sessions.upsertMessage(all, sessionId, message)
            all
        }
        return result
    }

    /** Save one live timeline segment during a run; safe to call
     *  again with the same segment id as its text or tool result
     *  grows. The final save at the end of the run then updates the
     *  same copies, so nothing is lost if the app dies mid-run and
     *  nothing is duplicated if it does not. */
    fun upsertMessage(sessionId: String, message: ChatMessage):
            List<ChatMessage> = appendMessage(sessionId, message)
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
