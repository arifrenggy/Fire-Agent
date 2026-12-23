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

    /** Last stage-0 result and log, so install status survives leaving
     *  the page or closing the app instead of resetting to blank. */
    var stage0Status: String
        get() = prefs.getString("stage0Status", "") ?: ""
        set(v) = prefs.edit().putString("stage0Status", v).apply()
    var stage0Log: String
        get() = prefs.getString("stage0Log", "") ?: ""
        set(v) = prefs.edit().putString("stage0Log", v).apply()

    /** 9Router's password lives in its own stored hash, so it must not
     *  be passed through INITIAL_PASSWORD (readable from the agent's
     *  terminal) on later starts. */
    var nineRouterPasswordStored: Boolean
        get() = prefs.getBoolean("9router-password-stored", false)
        set(v) = prefs.edit().putBoolean("9router-password-stored", v).apply()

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
