package com.noor.app

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Voice output using Android's built-in Text-to-Speech (French, Arabic, English).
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
            tts.language = language.locale
            tts.setSpeechRate(1.1f)
        }
    }

    /** Speak an obstacle warning immediately (`QUEUE_FLUSH`) and return the spoken text. */
    fun speakAlert(alert: RustBridge.SpeechAlert): String {
        val text = formatAlert(alert, language)
        speak(text, urgent = true)
        return text
    }

    /** Speak a device connection or battery event (`QUEUE_ADD`) and return the spoken text. */
    fun speakEvent(event: RustBridge.ConnectionEvent): String {
        val text = formatEvent(event, language)
        speak(text, urgent = false)
        return text
    }

    fun speakMessage(text: String, urgent: Boolean = false) {
        speak(text, urgent)
    }

    private fun speak(text: String, urgent: Boolean) {
        if (!ready) return
        val mode = if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        tts.speak(text, mode, null, "noor_${System.nanoTime()}")
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
    }

    private fun formatAlert(alert: RustBridge.SpeechAlert, lang: Language): String {
        val cm = alert.distanceCm
        return when (lang) {
            Language.FRENCH -> {
                val place = when (alert.sensor) {
                    RustBridge.SensorId.CANE_FRONT -> "devant"
                    RustBridge.SensorId.VEST_LEFT -> "niveau tête à gauche"
                    RustBridge.SensorId.VEST_CENTER -> "niveau tête devant"
                    RustBridge.SensorId.VEST_RIGHT -> "niveau tête à droite"
                }
                if (alert.level == RustBridge.AlertLevel.URGENT) {
                    "Stop, obstacle $place, $cm centimètres"
                } else {
                    "Obstacle $place, $cm centimètres"
                }
            }
            Language.ARABIC -> {
                val place = when (alert.sensor) {
                    RustBridge.SensorId.CANE_FRONT -> "أمامك"
                    RustBridge.SensorId.VEST_LEFT -> "على مستوى الرأس يساراً"
                    RustBridge.SensorId.VEST_CENTER -> "على مستوى الرأس أمامك"
                    RustBridge.SensorId.VEST_RIGHT -> "على مستوى الرأس يميناً"
                }
                if (alert.level == RustBridge.AlertLevel.URGENT) {
                    "توقف، عائق $place، $cm سنتيمتر"
                } else {
                    "عائق $place، $cm سنتيمتر"
                }
            }
            Language.ENGLISH -> {
                val place = when (alert.sensor) {
                    RustBridge.SensorId.CANE_FRONT -> "ahead"
                    RustBridge.SensorId.VEST_LEFT -> "head level left"
                    RustBridge.SensorId.VEST_CENTER -> "head level"
                    RustBridge.SensorId.VEST_RIGHT -> "head level right"
                }
                if (alert.level == RustBridge.AlertLevel.URGENT) {
                    "Stop, obstacle $place, $cm centimeters"
                } else {
                    "Obstacle $place, $cm centimeters"
                }
            }
        }
    }

    private fun formatEvent(event: RustBridge.ConnectionEvent, lang: Language): String =
        when (event) {
            is RustBridge.ConnectionEvent.Connected -> when (lang) {
                Language.FRENCH -> "${deviceNameFr(event.device)} connectée"
                Language.ARABIC -> "${deviceNameAr(event.device)} متصلة"
                Language.ENGLISH -> "${deviceNameEn(event.device)} connected"
            }
            is RustBridge.ConnectionEvent.Disconnected -> when (lang) {
                Language.FRENCH -> "${deviceNameFr(event.device)} déconnectée"
                Language.ARABIC -> "انقطع اتصال ${deviceNameAr(event.device)}"
                Language.ENGLISH -> "${deviceNameEn(event.device)} disconnected"
            }
            is RustBridge.ConnectionEvent.LowBattery -> when (lang) {
                Language.FRENCH -> "Batterie ${deviceNameFr(event.device)} faible, ${event.percent} pour cent"
                Language.ARABIC -> "بطارية ${deviceNameAr(event.device)} منخفضة، ${event.percent} بالمئة"
                Language.ENGLISH -> "${deviceNameEn(event.device)} battery low, ${event.percent} percent"
            }
        }

    private fun deviceNameFr(d: RustBridge.Device) =
        if (d == RustBridge.Device.CANE) "canne" else "veste"

    private fun deviceNameAr(d: RustBridge.Device) =
        if (d == RustBridge.Device.CANE) "العصا" else "السترة"

    private fun deviceNameEn(d: RustBridge.Device) =
        if (d == RustBridge.Device.CANE) "Cane" else "Vest"
}
