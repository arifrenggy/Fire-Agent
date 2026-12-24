package com.sandalwood.arifrenggy

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Reads the final answer aloud with Android's built-in TTS. No network,
 * no audio files, no extra dependency: the device's own voice is used
 * (Indonesian when installed, otherwise the system voice). The setting is
 * off by default, so nothing is spoken until the user turns it on.
 */
object Tts {
    private const val PREFS = "fire_agent_tts"
    private const val KEY = "enabled"

    private val lock = Any()
    private var speaker: TextToSpeech? = null
    private var ready = false

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, enabled).apply()
    }

    private fun engine(context: Context): TextToSpeech? {
        synchronized(lock) {
            val existing = speaker
            if (existing != null) return existing
            val app = context.applicationContext
            val tts = TextToSpeech(app, object : TextToSpeech.OnInitListener {
                override fun onInit(status: Int) {
                    synchronized(lock) {
                        ready = status == TextToSpeech.SUCCESS
                        if (!ready) return
                        val me = speaker ?: return
                        val result = me.setLanguage(Locale("ind", "ID"))
                        if (result == TextToSpeech.LANGUAGE_NOT_AVAILABLE ||
                            result == TextToSpeech.LANGUAGE_NOT_SUPPORTED) {
                            me.language = Locale.getDefault()
                        }
                        me.speechRate = 1.0f
                    }
                }
            })
            speaker = tts
            return tts
        }
    }

    fun speak(context: Context, text: String) {
        if (!isEnabled(context)) return
        val clean = cleanForSpeech(text)
        if (clean.length < 2) return
        val tts = engine(context) ?: return
        synchronized(lock) {
            if (!ready) return
            // One utterance per call; the Android TTS queue handles
            // longer replies if the caller passes them in chunks.
            val chunk = clean.substring(0, minOf(clean.length, 3500))
            tts.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, "fire-agent")
        }
    }

    fun stop(context: Context) {
        synchronized(lock) { speaker?.stop() }
    }

    fun shutdown(context: Context) {
        synchronized(lock) {
            speaker?.shutdown()
            speaker = null
            ready = false
        }
    }

    /** Strip markdown/link syntax so the voice reads the words, not syntax. */
    internal fun cleanForSpeech(text: String): String {
        var out = text.replace("```", " ")
        out = Regex("`([^`]*)`").replace(out, "$1")
        out = Regex("\\[([^\\]]*)]\\([^)]*\\)").replace(out, "$1")
        out = out.replace("*", " ").replace("_", " ")
        return out.trim()
    }
}