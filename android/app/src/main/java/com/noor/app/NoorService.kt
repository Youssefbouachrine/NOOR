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
 * Foreground service running the offline SmolVLM-500M pipeline:
 * WiFi Camera JPEG -> llama.cpp (SmolVLM-500M) -> Headphone TTS.
 */
class NoorService : Service() {

    data class UiSnapshot(
        val autoRunning: Boolean = false,
        val busy: Boolean = false,
        val nativeReady: Boolean = SmolVlmEngine.isLibraryLoaded,
        val nativeError: String? = SmolVlmEngine.loadError,
        val modelLoaded: Boolean = false,
        val modelStatus: String = "Model not loaded",
        val cameraStatus: String = "Idle",
        val lastDescription: String = "",
        val lastLatencyMs: Long? = null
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

    private lateinit var vlm: SmolVlmEngine
    private lateinit var speaker: Speaker

    private var uiListener: UiListener? = null
    @Volatile
    private var snapshot = UiSnapshot()
    @Volatile
    private var cameraUrl: String = DEFAULT_CAMERA_URL

    private val autoLoopRunnable = object : Runnable {
        override fun run() {
            if (!snapshot.autoRunning) return
            worker.execute {
                if (!snapshot.autoRunning) return@execute
                runSingleInference()
                if (snapshot.autoRunning) {
                    mainHandler.postDelayed(this, AUTO_PAUSE_MS)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        vlm = SmolVlmEngine(this).apply {
            progressListener = { stage ->
                updateSnapshot { it.copy(cameraStatus = stage) }
            }
        }
        speaker = Speaker(this)
        refreshModelFilesStatus()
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
        vlm.close()
        super.onDestroy()
    }

    fun setUiListener(listener: UiListener?) {
        uiListener = listener
        listener?.onSnapshotChanged(snapshot)
    }

    fun setLanguage(language: Speaker.Language) {
        speaker.language = language
    }

    fun getLanguage(): Speaker.Language = speaker.language

    fun getModelsDirPath(): String = vlm.modelsDir.absolutePath

    fun refreshModelFilesStatus() {
        val (model, mmproj) = vlm.findModelFiles()
        val msg = when {
            !SmolVlmEngine.isLibraryLoaded ->
                "Native lib missing (${SmolVlmEngine.loadError ?: "run setup-llama.ps1"})"
            vlm.isModelLoaded -> "Ready: ${model?.name ?: "SmolVLM-500M"}"
            model == null && mmproj == null -> "Missing model .gguf and mmproj .gguf"
            model == null -> "Missing main .gguf (found ${mmproj?.name})"
            mmproj == null -> "Missing mmproj .gguf (found ${model.name})"
            else -> "Files ready (${model.name}). Tap Load Model."
        }
        updateSnapshot { it.copy(modelLoaded = vlm.isModelLoaded, modelStatus = msg) }
    }

    fun loadModelAsync() {
        if (snapshot.busy) return
        updateSnapshot { it.copy(busy = true, modelStatus = "Loading SmolVLM-500M...") }
        worker.execute {
            val res = vlm.loadDefaultModels()
            res.onSuccess { msg ->
                updateSnapshot {
                    it.copy(busy = false, modelLoaded = true, modelStatus = msg)
                }
                speaker.speakStatus(
                    when (speaker.language) {
                        Speaker.Language.FRENCH -> "Modèle prêt"
                        Speaker.Language.ARABIC -> "النموذج جاهز"
                        Speaker.Language.ENGLISH -> "Model ready"
                    }
                )
            }.onFailure { err ->
                updateSnapshot {
                    it.copy(
                        busy = false,
                        modelLoaded = false,
                        modelStatus = err.message ?: "Load failed"
                    )
                }
            }
        }
    }

    fun describeOnce(url: String) {
        cameraUrl = url
        if (snapshot.busy) return
        worker.execute { runSingleInference() }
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

    private fun runSingleInference() {
        if (!vlm.isModelLoaded) {
            val res = vlm.loadDefaultModels()
            if (res.isFailure) {
                val msg = res.exceptionOrNull()?.message ?: "Model not loaded"
                updateSnapshot { it.copy(busy = false, modelLoaded = false, modelStatus = msg) }
                stopAutoOnError()
                return
            }
            updateSnapshot {
                it.copy(modelLoaded = true, modelStatus = res.getOrDefault("Model loaded"))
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

        updateSnapshot {
            it.copy(cameraStatus = "Analyzing (${jpegBytes.size / 1024} KB)...")
        }
        val t0 = SystemClock.elapsedRealtime()
        val description = vlm.describeJpeg(jpegBytes, speaker.language)
        val elapsedMs = SystemClock.elapsedRealtime() - t0

        if (description.isNotEmpty()) {
            speaker.speakScene(description)
        }

        updateSnapshot {
            it.copy(
                busy = false,
                cameraStatus = "OK (${elapsedMs} ms)",
                lastDescription = description.ifEmpty { "(empty response)" },
                lastLatencyMs = elapsedMs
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
        private const val AUTO_PAUSE_MS = 1_000L
    }
}
