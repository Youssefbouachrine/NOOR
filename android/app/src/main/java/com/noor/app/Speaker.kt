package com.noor.app

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Voice output using Android's built-in Text-to-Speech, configured with
 * navigation-guidance audio attributes so speech routes cleanly to headphones.
 */
class Speaker(context: Context) : TextToSpeech.OnInitListener {

    enum class Language(val locale: Locale, val displayName: String) {
        FRENCH(Locale.FRENCH, "Français"),
        ARABIC(Locale("ar"), "العربية"),
        ENGLISH(Locale.ENGLISH, "English")
    }

    private val tts = TextToSpeech(context.applicationContext, this)
    private var ready = false

    var language: Language = Language.FRENCH
        set(value) {
            field = value
            if (ready) {
                tts.language = value.locale
            }
        }

    override fun onInit(status: Int) {
        ready = (status == TextToSpeech.SUCCESS)
        if (ready) {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            tts.language = language.locale
            tts.setSpeechRate(1.08f)
        }
    }

    fun speakScene(text: String) {
        val clean = text.trim()
        if (!ready || clean.isEmpty()) return
        if (language == Language.ARABIC && clean.none { it in '\u0600'..'\u06FF' }) {
            tts.language = Locale.ENGLISH
        } else {
            tts.language = language.locale
        }
        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "noor_scene_${System.nanoTime()}")
    }

    fun speakStatus(text: String) {
        val clean = text.trim()
        if (!ready || clean.isEmpty()) return
        tts.speak(clean, TextToSpeech.QUEUE_ADD, null, "noor_status_${System.nanoTime()}")
    }

    fun stopSpeaking() {
        if (ready) {
            tts.stop()
        }
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
    }
}
