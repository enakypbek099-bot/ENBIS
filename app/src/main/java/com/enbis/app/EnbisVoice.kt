package com.enbis.app

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/** Jarvis стиліндегі офлайн дауыстық жауап (0 МБ, API-сіз). */
object EnbisVoice {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pendingText: String? = null
    private var pendingLang: String? = null

    private const val PREFS = "enbis_prefs"
    private const val KEY_LANG = "lang"

    fun getLanguage(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LANG, "kk-KZ") ?: "kk-KZ"

    fun setLanguage(context: Context, tag: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LANG, tag).apply()
        applyLocale(tag)
    }

    fun cycleLanguage(context: Context): String {
        val next = when (getLanguage(context)) {
            "kk-KZ" -> "ru-RU"
            "ru-RU" -> "en-US"
            else -> "kk-KZ"
        }
        setLanguage(context, next)
        return next
    }

    fun langLabel(tag: String): String = when (tag) {
        "kk-KZ" -> "KZ"
        "ru-RU" -> "RU"
        else -> "EN"
    }

    fun wakeReply(context: Context): String = when (getLanguage(context)) {
        "ru-RU" -> "Сэр, я здесь"
        "en-US" -> "At your service, sir"
        else -> "Мырза, мен осындамын"
    }

    fun init(context: Context) {
        if (tts != null) return
        val app = context.applicationContext
        tts = TextToSpeech(app) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                tts?.setPitch(0.88f)
                tts?.setSpeechRate(1.02f)
                val target = pendingLang ?: getLanguage(app)
                applyLocale(target)
                pendingText?.let { text ->
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "enbis_tts")
                }
                pendingText = null
                pendingLang = null
            }
        }
    }

    fun speak(context: Context, text: String, langTag: String? = null) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val tag = langTag ?: getLanguage(context)
        if (tts == null) {
            pendingText = clean
            pendingLang = tag
            init(context)
            return
        }
        if (!ready) {
            pendingText = clean
            pendingLang = tag
            return
        }
        applyLocale(tag)
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "enbis_${System.currentTimeMillis()}")
    }

    private fun applyLocale(tag: String) {
        val engine = tts ?: return
        val locale = Locale.forLanguageTag(tag)
        val res = engine.setLanguage(locale)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.setLanguage(Locale("ru", "RU"))
        }
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }
}
