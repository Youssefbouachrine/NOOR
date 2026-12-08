package com.noor.app

import java.io.Closeable

/**
 * Thin JNI wrapper around the `noor_core` Rust library.
 *
 * All packet parsing, median filtering, hysteresis, vest priority, 1-second
 * timeouts, and low-battery detection run in Rust.
 */
class RustBridge : Closeable {

    enum class AlertLevel(val code: Int) {
        NONE(0),
        INFO(1),
        WARNING(2),
        URGENT(3);

        companion object {
            fun fromCode(code: Int): AlertLevel =
                entries.firstOrNull { it.code == code } ?: NONE
        }
    }

    enum class SensorId(val code: Int) {
        CANE_FRONT(1),
        VEST_LEFT(2),
        VEST_CENTER(3),
        VEST_RIGHT(4);

        fun isVest(): Boolean = this != CANE_FRONT

        companion object {
            fun fromCode(code: Int): SensorId? =
                entries.firstOrNull { it.code == code }
        }
    }

    enum class Device(val code: Int) {
        CANE(1),
        VEST(2);

        companion object {
            fun fromCode(code: Int): Device? =
                entries.firstOrNull { it.code == code }
        }
    }

    data class SpeechAlert(
        val sensor: SensorId,
        val level: AlertLevel,
        val distanceCm: Int
    )

    sealed class ConnectionEvent {
        data class Connected(val device: Device) : ConnectionEvent()
        data class Disconnected(val device: Device) : ConnectionEvent()
        data class LowBattery(val device: Device, val percent: Int) : ConnectionEvent()
    }

    data class CoreState(
        val caneAlert: AlertLevel,
        val caneConnected: Boolean,
        val vestConnected: Boolean,
        val caneBattery: Int?, // null = unknown
        val vestBattery: Int?, // null = unknown
        val speech: SpeechAlert?,
        val events: List<ConnectionEvent>
    )

    private var nativeHandle: Long = if (isLibraryLoaded) nativeCreate() else 0L

    val isReady: Boolean
        get() = isLibraryLoaded && nativeHandle != 0L

    @Synchronized
    fun onBytes(bytes: ByteArray, nowMs: Long): CoreState? {
        if (!isReady || bytes.isEmpty()) return null
        return decodePacked(nativeOnBytes(nativeHandle, bytes, nowMs))
    }

    @Synchronized
    fun tick(nowMs: Long): CoreState? {
        if (!isReady) return null
        return decodePacked(nativeTick(nativeHandle, nowMs))
    }

    @Synchronized
    fun reset() {
        if (isReady) {
            nativeReset(nativeHandle)
        }
    }

    @Synchronized
    override fun close() {
        if (isLibraryLoaded && nativeHandle != 0L) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    private fun decodePacked(packed: IntArray): CoreState? {
        if (packed.size < HEADER_LEN || packed[0] != STATUS_OK) return null

        val caneAlert = AlertLevel.fromCode(packed[1])
        val speech = if (packed[2] == 1) {
            val sensor = SensorId.fromCode(packed[3])
            if (sensor != null) {
                SpeechAlert(
                    sensor = sensor,
                    level = AlertLevel.fromCode(packed[4]),
                    distanceCm = packed[5]
                )
            } else {
                null
            }
        } else {
            null
        }

        val caneConnected = packed[6] == 1
        val vestConnected = packed[7] == 1
        val caneBattery = packed[8].takeIf { it in 0..100 }
        val vestBattery = packed[9].takeIf { it in 0..100 }
        val eventCount = packed[10].coerceAtLeast(0)

        val events = ArrayList<ConnectionEvent>(eventCount)
        var idx = HEADER_LEN
        for (i in 0 until eventCount) {
            if (idx + 2 >= packed.size) break
            val eventType = packed[idx]
            val device = Device.fromCode(packed[idx + 1])
            val percent = packed[idx + 2]
            idx += 3
            if (device != null) {
                when (eventType) {
                    EVENT_CONNECTED -> events += ConnectionEvent.Connected(device)
                    EVENT_DISCONNECTED -> events += ConnectionEvent.Disconnected(device)
                    EVENT_LOW_BATTERY -> events += ConnectionEvent.LowBattery(device, percent)
                }
            }
        }

        return CoreState(
            caneAlert = caneAlert,
            caneConnected = caneConnected,
            vestConnected = vestConnected,
            caneBattery = caneBattery,
            vestBattery = vestBattery,
            speech = speech,
            events = events
        )
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeReset(handle: Long)
    private external fun nativeOnBytes(handle: Long, bytes: ByteArray, nowMs: Long): IntArray
    private external fun nativeTick(handle: Long, nowMs: Long): IntArray

    companion object {
        private const val HEADER_LEN = 11
        private const val STATUS_OK = 0
        private const val EVENT_CONNECTED = 1
        private const val EVENT_DISCONNECTED = 2
        private const val EVENT_LOW_BATTERY = 3

        val isLibraryLoaded: Boolean
        val loadError: String?

        init {
            var loaded = false
            var err: String? = null
            try {
                System.loadLibrary("noor_core")
                loaded = true
            } catch (e: UnsatisfiedLinkError) {
                err = e.message ?: "libnoor_core.so not found"
            }
            isLibraryLoaded = loaded
            loadError = err
        }
    }
}
