package com.noor.simulator

import java.util.UUID

/**
 * Shared NOOR BLE contract matching `docs/ble-protocol.md` and `core/src/packet.rs`.
 */
object NoorBleProtocol {
    const val SIM_DEVICE_NAME = "NOOR-SIM"

    val SERVICE_UUID: UUID = UUID.fromString("4e4f4f52-0000-4a1e-9b7a-0a1b2c3d4e00")
    val SENSOR_CHAR_UUID: UUID = UUID.fromString("4e4f4f52-0001-4a1e-9b7a-0a1b2c3d4e00")
    val ALERT_CHAR_UUID: UUID = UUID.fromString("4e4f4f52-0002-4a1e-9b7a-0a1b2c3d4e00")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val SENSOR_CANE_FRONT: Byte = 0x01
    const val SENSOR_VEST_LEFT: Byte = 0x02
    const val SENSOR_VEST_CENTER: Byte = 0x03
    const val SENSOR_VEST_RIGHT: Byte = 0x04

    const val NO_ECHO = 0xFFFF
    const val BATTERY_UNKNOWN = 0xFF
    const val NOTIFY_INTERVAL_MS = 100L

    data class SensorState(
        val caneEnabled: Boolean = true,
        val vestEnabled: Boolean = true,
        val caneCm: Int? = 250,       // null => NoEcho (0xFFFF)
        val vestLeftCm: Int? = null,
        val vestCenterCm: Int? = null,
        val vestRightCm: Int? = null,
        val batteryPercent: Int? = 80 // null => Unknown (0xFF)
    )

    /**
     * Encode a single 4-byte sensor packet:
     * [sensor_id, dist_low, dist_high, battery].
     */
    fun encodePacket(sensorId: Byte, distanceCm: Int?, batteryPercent: Int?): ByteArray {
        val rawDist = distanceCm?.coerceIn(0, 0xFFFE) ?: NO_ECHO
        val rawBat = batteryPercent?.coerceIn(0, 100) ?: BATTERY_UNKNOWN
        return byteArrayOf(
            sensorId,
            (rawDist and 0xFF).toByte(),
            ((rawDist shr 8) and 0xFF).toByte(),
            rawBat.toByte()
        )
    }

    /**
     * Encode all enabled sensors back-to-back (4, 12, or 16 bytes).
     * Returns an empty array if both cane and vest are disabled (simulates timeout).
     */
    fun encodeFrame(state: SensorState): ByteArray {
        val parts = mutableListOf<ByteArray>()
        if (state.caneEnabled) {
            parts += encodePacket(SENSOR_CANE_FRONT, state.caneCm, state.batteryPercent)
        }
        if (state.vestEnabled) {
            parts += encodePacket(SENSOR_VEST_LEFT, state.vestLeftCm, state.batteryPercent)
            parts += encodePacket(SENSOR_VEST_CENTER, state.vestCenterCm, state.batteryPercent)
            parts += encodePacket(SENSOR_VEST_RIGHT, state.vestRightCm, state.batteryPercent)
        }
        val totalSize = parts.sumOf { it.size }
        val out = ByteArray(totalSize)
        var offset = 0
        for (part in parts) {
            part.copyInto(out, destinationOffset = offset)
            offset += part.size
        }
        return out
    }

    fun formatHex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return "(paused — simulating disconnect)"
        return bytes.joinToString(" ") { "%02X".format(it) }
    }

    fun alertLabel(level: Int): String = when (level) {
        0 -> "0 — NONE (off)"
        1 -> "1 — INFO (soft pulse)"
        2 -> "2 — WARNING (medium pulse)"
        3 -> "3 — URGENT (strong fast pulse)"
        else -> "$level — UNKNOWN"
    }
}
