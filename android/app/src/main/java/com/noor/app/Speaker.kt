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
            tts.setSpeechRate(1.1f)
        }
    }

    fun formatDetections(
        detections: List<YoloDetector.Detection>,
        speakClearIfEmpty: Boolean
    ): String {
        if (detections.isEmpty()) {
            if (!speakClearIfEmpty) return ""
            return when (language) {
                Language.FRENCH -> "Voie libre"
                Language.ARABIC -> "الطريق خالٍ"
                Language.ENGLISH -> "Path clear"
            }
        }

        return detections.take(2).joinToString(". ") { det ->
            val obj = CocoLabels.name(det.classId, language)
            val dir = formatDirection(det.direction, language)
            val prox = formatProximity(det.proximity, language)
            if (prox.isEmpty()) "$obj $dir" else "$obj $dir, $prox"
        }
    }

    fun speakAlert(text: String) {
        val clean = text.trim()
        if (!ready || clean.isEmpty()) return
        tts.language = language.locale
        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "noor_det_${System.nanoTime()}")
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

    private fun formatDirection(dir: YoloDetector.Direction, lang: Language): String =
        when (lang) {
            Language.FRENCH -> when (dir) {
                YoloDetector.Direction.LEFT -> "à gauche"
                YoloDetector.Direction.AHEAD -> "devant"
                YoloDetector.Direction.RIGHT -> "à droite"
            }
            Language.ARABIC -> when (dir) {
                YoloDetector.Direction.LEFT -> "يساراً"
                YoloDetector.Direction.AHEAD -> "أمامك"
                YoloDetector.Direction.RIGHT -> "يميناً"
            }
            Language.ENGLISH -> when (dir) {
                YoloDetector.Direction.LEFT -> "on the left"
                YoloDetector.Direction.AHEAD -> "ahead"
                YoloDetector.Direction.RIGHT -> "on the right"
            }
        }

    private fun formatProximity(prox: YoloDetector.Proximity, lang: Language): String =
        when (prox) {
            YoloDetector.Proximity.VERY_CLOSE -> when (lang) {
                Language.FRENCH -> "très proche"
                Language.ARABIC -> "قريب جداً"
                Language.ENGLISH -> "very close"
            }
            YoloDetector.Proximity.NEAR -> when (lang) {
                Language.FRENCH -> "proche"
                Language.ARABIC -> "قريب"
                Language.ENGLISH -> "near"
            }
            YoloDetector.Proximity.FAR -> ""
        }
}
