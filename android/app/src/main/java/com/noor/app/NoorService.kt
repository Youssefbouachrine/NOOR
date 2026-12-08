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

/**
 * Foreground service keeping BLE monitoring, Rust core evaluation, and TTS
 * running even when the screen turns off.
 */
class NoorService : Service(), BleManager.Listener {

    data class UiSnapshot(
        val running: Boolean = false,
        val rustLoaded: Boolean = RustBridge.isLibraryLoaded,
        val rustError: String? = RustBridge.loadError,
        val bleStatus: String = "Stopped",
        val coreState: RustBridge.CoreState? = null,
        val lastSpoken: String = ""
    )

    interface UiListener {
        fun onSnapshotChanged(snapshot: UiSnapshot)
    }

    inner class LocalBinder : Binder() {
        fun getService(): NoorService = this@NoorService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var rustBridge: RustBridge
    private lateinit var speaker: Speaker
    private lateinit var bleManager: BleManager

    private var uiListener: UiListener? = null
    private var snapshot = UiSnapshot()

    private var lastAlertLevelSent: Int = -1
    private var lastAlertSentAtMs: Long = 0L

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!snapshot.running) return
            val nowMs = SystemClock.elapsedRealtime()
            rustBridge.tick(nowMs)?.let { state ->
                applyCoreState(state, nowMs)
            }
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        rustBridge = RustBridge()
        speaker = Speaker(this)
        bleManager = BleManager(this, this)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startMonitoring()
            ACTION_STOP -> {
                stopMonitoring()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopMonitoring()
        speaker.shutdown()
        rustBridge.close()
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

    fun startMonitoring() {
        if (snapshot.running) return

        val notification = buildNotification("Monitoring surroundings")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (!rustBridge.isReady) {
            snapshot = snapshot.copy(
                running = false,
                bleStatus = "Rust core not loaded: ${RustBridge.loadError ?: "missing libnoor_core.so"}"
            )
            emitSnapshot()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        rustBridge.reset()
        lastAlertLevelSent = -1
        lastAlertSentAtMs = 0L

        snapshot = snapshot.copy(running = true, coreState = null)
        bleManager.start()
        mainHandler.post(tickRunnable)
        emitSnapshot()
    }

    fun stopMonitoring() {
        if (!snapshot.running) return
        mainHandler.removeCallbacks(tickRunnable)
        bleManager.sendAlertLevel(0)
        bleManager.stop()
        rustBridge.reset()
        snapshot = snapshot.copy(running = false, bleStatus = "Stopped", coreState = null)
        emitSnapshot()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onBleStatus(status: String) {
        snapshot = snapshot.copy(bleStatus = status)
        emitSnapshot()
    }

    override fun onSensorBytes(bytes: ByteArray) {
        if (!snapshot.running) return
        val nowMs = SystemClock.elapsedRealtime()
        val state = rustBridge.onBytes(bytes, nowMs) ?: return
        mainHandler.post {
            if (snapshot.running) {
                applyCoreState(state, nowMs)
            }
        }
    }

    private fun applyCoreState(state: RustBridge.CoreState, nowMs: Long) {
        var spoken = snapshot.lastSpoken

        for (event in state.events) {
            spoken = speaker.speakEvent(event)
        }
        state.speech?.let { alert ->
            spoken = speaker.speakAlert(alert)
        }

        val levelCode = state.caneAlert.code
        val anyConnected = state.caneConnected || state.vestConnected
        val keepaliveDue = anyConnected && (nowMs - lastAlertSentAtMs >= ALERT_KEEPALIVE_MS)
        if (levelCode != lastAlertLevelSent || keepaliveDue) {
            bleManager.sendAlertLevel(levelCode)
            lastAlertLevelSent = levelCode
            lastAlertSentAtMs = nowMs
        }

        snapshot = snapshot.copy(coreState = state, lastSpoken = spoken)
        emitSnapshot()
    }

    private fun emitSnapshot() {
        uiListener?.onSnapshotChanged(snapshot)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NOOR Obstacle Assistance",
            NotificationManager.IMPORTANCE_LOW
        )
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("NOOR Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_START = "com.noor.app.START"
        const val ACTION_STOP = "com.noor.app.STOP"
        private const val CHANNEL_ID = "noor_monitoring"
        private const val NOTIFICATION_ID = 1001
        private const val TICK_INTERVAL_MS = 250L
        private const val ALERT_KEEPALIVE_MS = 500L
    }
}
