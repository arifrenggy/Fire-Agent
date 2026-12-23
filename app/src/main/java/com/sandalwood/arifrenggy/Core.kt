package com.sandalwood.arifrenggy

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class ChatMessage(val role: String, val text: String, val time: Long = System.currentTimeMillis())
data class ChatSession(val id: String, var title: String, val messages: MutableList<ChatMessage> = mutableListOf())

enum class Provider(val id: String, val label: String, val needsKey: Boolean, val hint: String) {
    Groq("groq", "Groq", true, "API key dari console.groq.com"),
    OpenRouter("openrouter", "OpenRouter", true, "API key dari openrouter.ai/keys"),
    OpenCode("opencode", "OpenCode", true, "API key OpenCode Zen dari opencode.ai/auth"),
    Antigravity("antigravity", "Antigravity", false,
        "Login akun Google lewat Terminal dengan perintah agy. Gateway belum bisa memakai tokennya, jadi model chat memakai provider lain dulu."),
}

object Dangerous {
    private val patterns = listOf(
        Regex("""\brm\s+(-[a-z]*r[a-z]*f|-[a-z]*f[a-z]*r)\b"""),
        Regex("""\b(mkfs|fdisk|shred)\b|\bdd\s+if="""),
        Regex("""\b(chmod|chown)\s+-R\b"""),
        Regex("""\b(apt|apt-get|dpkg)\s+(remove|purge)\b"""),
        Regex("""\bcurl\b.*\|\s*(ba)?sh\b"""),
        Regex(""">\s*/(etc|usr|bin|sbin)/"""),
        Regex("""\b(shutdown|reboot|poweroff)\b""")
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

    fun apiKey(providerId: String): String =
        prefs.getString("key-$providerId", "")?.takeIf { it.isNotBlank() }
            ?.let { KeyVault.decrypt(it) } ?: ""
    fun setApiKey(providerId: String, key: String) {
        prefs.edit().putString("key-$providerId",
            if (key.isBlank()) "" else KeyVault.encrypt(key.trim())).apply()
    }
    fun hasKey(providerId: String): Boolean =
        prefs.getString("key-$providerId", "")?.isNotBlank() == true

    /** Random per-install token for the app-to-engine bridge on localhost. */
    val bridgeToken: String
        get() {
            prefs.getString("bridgeToken", null)?.let { return it }
            val bytes = ByteArray(24); SecureRandom().nextBytes(bytes)
            val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)
            prefs.edit().putString("bridgeToken", token).apply()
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
        MutableList(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val msgs = o.getJSONArray("messages")
            ChatSession(o.getString("id"), o.getString("title"),
                MutableList(msgs.length()) { j ->
                    val m = msgs.getJSONObject(j)
                    ChatMessage(m.getString("role"), m.getString("text"), m.optLong("time"))
                })
        }
    }.getOrElse { mutableListOf() }

    fun saveSessions(sessions: List<ChatSession>) {
        val arr = JSONArray()
        sessions.forEach { s ->
            val msgs = JSONArray()
            s.messages.forEach { m -> msgs.put(JSONObject().put("role", m.role).put("text", m.text).put("time", m.time)) }
            arr.put(JSONObject().put("id", s.id).put("title", s.title).put("messages", msgs))
        }
        val tmp = File(file.parentFile, "sessions.json.tmp")
        tmp.writeText(arr.toString()); tmp.renameTo(file)
    }
}
