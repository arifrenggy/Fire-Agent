package com.sandalwood.arifrenggy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ChatMessage(val role: String, val text: String, val time: Long = System.currentTimeMillis())
data class ChatSession(val id: String, var title: String, val messages: MutableList<ChatMessage> = mutableListOf())

object Dangerous {
    private val patterns = listOf(
        Regex("""\brm\s+(-[a-z]*r[a-z]*f|-[a-z]*f[a-z]*r)\b"""),
        Regex("""\b(mkfs|fdisk|dd\s+if=|shred)\b"""),
        Regex("""\b(chmod|chown)\s+-R\b"""),
        Regex("""\b(apt|apt-get|dpkg)\s+(remove|purge|install)\b"""),
        Regex("""\b(pkill|killall)\s+.*(9router|hermes)"""),
        Regex("""\bcurl\b.*\|\s*(ba)?sh\b"""),
        Regex(""">\s*/(etc|usr|bin|sbin)/"""),
        Regex("""\bshutdown\b|\breboot\b""")
    )
    fun isDangerous(command: String): Boolean = patterns.any { it.containsMatchIn(command) }
}

object HermesConfig {
    fun yaml(model: String): String = """
        model:
          provider: custom
          default: ${model.ifBlank { "oc/deepseek-v4-flash-free" }}
          base_url: http://127.0.0.1:20128/v1
          key_env: SANDALWOOD_ROUTER_KEY
        approvals:
          mode: manual
        updates:
          check: false
    """.trimIndent() + "\n"
}

class Store(c: Context) {
    private val prefs = c.getSharedPreferences("sandalwood", Context.MODE_PRIVATE)
    var model: String
        get() = prefs.getString("model", "") ?: ""
        set(v) = prefs.edit().putString("model", v).apply()
    var activeAgent: String
        get() = prefs.getString("agent", "hermes") ?: "hermes"
        set(v) = prefs.edit().putString("agent", v).apply()
    var routerKey: String
        get() = prefs.getString("routerKey", "sandalwood-local") ?: "sandalwood-local"
        set(v) = prefs.edit().putString("routerKey", v).apply()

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
        file.writeText(arr.toString())
    }
}
