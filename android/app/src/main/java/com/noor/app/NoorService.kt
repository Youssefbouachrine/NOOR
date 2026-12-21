package com.noor.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.Executors

/**
 * Foreground service running the real-time YOLOv8n pipeline:
 * WiFi Camera JPEG -> YOLOv8n (ONNX Runtime) -> Headphone TTS.
 */
class NoorService : Service() {

    data class UiSnapshot(
        val autoRunning: Boolean = false,
        val busy: Boolean = false,
        val modelLoaded: Boolean = false,
        val modelStatus: String = "Loading YOLOv8n...",
        val cameraStatus: String = "Idle",
        val lastDescription: String = ""
    )

    interface UiListener {
        fun onSnapshotChanged(snapshot: UiSnapshot)
    }

    inner class LocalBinder : Binder() {
        fun getService(): NoorService = this@NoorService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var detector: YoloDetector
    private lateinit var speaker: Speaker

    private var uiListener: UiListener? = null
    @Volatile
    private var snapshot = UiSnapshot()
    @Volatile
    private var cameraUrl: String = DEFAULT_CAMERA_URL

    private var lastSpokenKey: String = ""
    private var lastSpokenAtMs: Long = 0L

    private val autoLoopRunnable = object : Runnable {
        override fun run() {
            if (!snapshot.autoRunning) return
            worker.execute {
                if (!snapshot.autoRunning) return@execute
                runSingleDetection(manual = false)
                if (snapshot.autoRunning) {
                    mainHandler.postDelayed(this, AUTO_PAUSE_MS)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        detector = YoloDetector(this)
        speaker = Speaker(this)
        loadModelAsync()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_AUTO -> startAuto(cameraUrl)
            ACTION_STOP -> {
                stopAuto()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopAuto()
        worker.shutdownNow()
        speaker.shutdown()
        detector.close()
        super.onDestroy()
    }

    fun setUiListener(listener: UiListener?) {
        uiListener = listener
        listener?.onSnapshotChanged(snapshot)
    }

    fun setLanguage(language: Speaker.Language) {
        speaker.language = language
        lastSpokenKey = ""
    }

    fun getLanguage(): Speaker.Language = speaker.language

    private fun loadModelAsync() {
        worker.execute {
            val res = detector.loadFromAssets()
            res.onSuccess { msg ->
                updateSnapshot { it.copy(modelLoaded = true, modelStatus = msg) }
            }.onFailure { err ->
                updateSnapshot {
                    it.copy(modelLoaded = false, modelStatus = err.message ?: "Failed to load YOLOv8n")
                }
            }
        }
    }

    fun describeOnce(url: String) {
        cameraUrl = url
        if (snapshot.busy) return
        worker.execute { runSingleDetection(manual = true) }
    }

    fun startAuto(url: String) {
        cameraUrl = url
        if (snapshot.autoRunning) return

        val notification = buildNotification("Watching WiFi camera")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        lastSpokenKey = ""
        lastSpokenAtMs = 0L
        updateSnapshot { it.copy(autoRunning = true, cameraStatus = "Auto mode active") }
        mainHandler.post(autoLoopRunnable)
    }

    fun stopAuto() {
        mainHandler.removeCallbacks(autoLoopRunnable)
        if (!snapshot.autoRunning) return
        speaker.stopSpeaking()
        updateSnapshot { it.copy(autoRunning = false, cameraStatus = "Stopped") }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun runSingleDetection(manual: Boolean) {
        if (!detector.isLoaded) {
            val res = detector.loadFromAssets()
            if (res.isFailure) {
                val msg = res.exceptionOrNull()?.message ?: "YOLOv8n not loaded"
                updateSnapshot { it.copy(busy = false, modelLoaded = false, modelStatus = msg) }
                stopAutoOnError()
                return
            }
            updateSnapshot {
                it.copy(modelLoaded = true, modelStatus = res.getOrDefault("YOLOv8n ready"))
            }
        }

        updateSnapshot { it.copy(busy = true, cameraStatus = "Grabbing frame...") }
        val frameResult = CameraFrameGrabber.grabFrame(cameraUrl)
        val jpegBytes = when (frameResult) {
            is CameraFrameGrabber.Result.Ok -> frameResult.jpegBytes
            is CameraFrameGrabber.Result.Error -> {
                updateSnapshot {
                    it.copy(busy = false, cameraStatus = "Camera error: ${frameResult.message}")
                }
                return
            }
        }

        val t0 = SystemClock.elapsedRealtime()
        val detections = detector.detectJpeg(jpegBytes)
        val elapsedMs = SystemClock.elapsedRealtime() - t0

        val sentence = speaker.formatDetections(detections, speakClearIfEmpty = manual)
        val nowMs = SystemClock.elapsedRealtime()
        val topKey = detections.firstOrNull()?.let { "${it.classId}:${it.direction}:${it.proximity}" } ?: "clear"

        val shouldSpeak = if (manual) {
            sentence.isNotEmpty()
        } else {
            detections.isNotEmpty() &&
                (topKey != lastSpokenKey || (nowMs - lastSpokenAtMs) >= AUTO_SPEAK_COOLDOWN_MS)
        }

        if (shouldSpeak) {
            speaker.speakAlert(sentence)
            lastSpokenKey = topKey
            lastSpokenAtMs = nowMs
        }

        updateSnapshot {
            it.copy(
                busy = false,
                cameraStatus = "OK (${elapsedMs} ms) · ${detections.size} objects",
                lastDescription = sentence.ifEmpty { "Path clear" }
            )
        }
    }

    private fun stopAutoOnError() {
        if (snapshot.autoRunning) {
            mainHandler.post { stopAuto() }
        }
    }

    private fun updateSnapshot(transform: (UiSnapshot) -> UiSnapshot) {
        val next = transform(snapshot)
        snapshot = next
        mainHandler.post { uiListener?.onSnapshotChanged(next) }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NOOR Vision Assistance",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("NOOR Vision Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_START_AUTO = "com.noor.app.START_AUTO"
        const val ACTION_STOP = "com.noor.app.STOP"
        const val DEFAULT_CAMERA_URL = "http://192.168.4.1/capture"
        private const val CHANNEL_ID = "noor_vision"
        private const val NOTIFICATION_ID = 1001
        private const val AUTO_PAUSE_MS = 250L
        private const val AUTO_SPEAK_COOLDOWN_MS = 3_500L
    }
}
