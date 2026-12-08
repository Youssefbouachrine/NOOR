package com.noor.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE Central manager for Phone A.
 *
 * Connects to `NOOR-SIM` (Phone B) or real hardware (`NOOR-CANE` + `NOOR-VEST`)
 * using the NOOR Service UUID, streams sensor notifications to Rust, and writes
 * the 1-byte alert level back to the cane/simulator.
 */
@SuppressLint("MissingPermission")
class BleManager(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onBleStatus(status: String)
        fun onSensorBytes(bytes: ByteArray)
    }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private var scanner: BluetoothLeScanner? = null
    private var isScanning = false
    @Volatile
    private var isRunning = false

    private val connectingAddresses = ConcurrentHashMap.newKeySet<String>()
    private val activeGatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val alertChars = ConcurrentHashMap<String, BluetoothGattCharacteristic>()
    private val deviceNames = ConcurrentHashMap<String, String>()

    fun isBluetoothReady(): Boolean = adapter != null && adapter.isEnabled

    fun start() {
        if (isRunning) return
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            listener.onBleStatus("Bluetooth is off")
            return
        }
        scanner = btAdapter.bluetoothLeScanner
        if (scanner == null) {
            listener.onBleStatus("BLE scanner unavailable")
            return
        }

        isRunning = true
        startScan(lowPower = false)
    }

    fun stop() {
        isRunning = false
        stopScan()
        connectingAddresses.clear()
        for (gatt in activeGatts.values) {
            try {
                gatt.disconnect()
                gatt.close()
            } catch (_: Exception) {
            }
        }
        activeGatts.clear()
        alertChars.clear()
        deviceNames.clear()
        listener.onBleStatus("Stopped")
    }

    /** Write the 1-byte alert level (`0..3`) to the cane (or simulator). */
    fun sendAlertLevel(level: Int) {
        val payload = byteArrayOf(level.coerceIn(0, 3).toByte())
        for ((address, char) in alertChars) {
            val gatt = activeGatts[address] ?: continue
            val writeType =
                if ((char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(char, payload, writeType)
                } else {
                    @Suppress("DEPRECATION")
                    char.writeType = writeType
                    @Suppress("DEPRECATION")
                    char.value = payload
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(char)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun startScan(lowPower: Boolean) {
        if (!isRunning || isScanning) return
        val leScanner = scanner ?: return

        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        )
        val mode = if (lowPower) {
            ScanSettings.SCAN_MODE_LOW_POWER
        } else {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        }
        val settings = ScanSettings.Builder()
            .setScanMode(mode)
            .build()

        try {
            leScanner.startScan(filters, settings, scanCallback)
            isScanning = true
            updateStatusText()
        } catch (e: Exception) {
            listener.onBleStatus("Scan error: ${e.message}")
        }
    }

    private fun stopScan() {
        if (!isScanning) return
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        isScanning = false
    }

    private fun updateScanState() {
        if (!isRunning) return
        val connectedSim = deviceNames.values.any { it.equals(SIM_NAME, ignoreCase = true) }
        if (connectedSim || activeGatts.size >= 2) {
            stopScan()
        } else {
            // Restart scan in low-power if 1 ESP32 is connected and we await the 2nd,
            // or low-latency if nothing is connected yet.
            stopScan()
            startScan(lowPower = activeGatts.isNotEmpty())
        }
        updateStatusText()
    }

    private fun updateStatusText() {
        val status = when {
            !isRunning -> "Stopped"
            activeGatts.isEmpty() -> "Scanning for NOOR-SIM / Cane / Vest..."
            else -> {
                val names = deviceNames.values.distinct().joinToString(", ")
                if (isScanning) "Connected: $names (scanning...)" else "Connected: $names"
            }
        }
        mainHandler.post { listener.onBleStatus(status) }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!isRunning) return
            val device = result.device ?: return
            val address = device.address
            if (activeGatts.containsKey(address) || !connectingAddresses.add(address)) {
                return
            }

            val name = result.scanRecord?.deviceName ?: device.name ?: "NOOR-BLE"
            deviceNames[address] = name
            mainHandler.post {
                if (!isRunning) {
                    connectingAddresses.remove(address)
                    return@post
                }
                listener.onBleStatus("Connecting to $name...")
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            mainHandler.post {
                listener.onBleStatus("BLE scan failed (code $errorCode)")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val address = gatt.device.address
            connectingAddresses.remove(address)

            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                activeGatts.remove(address)
                alertChars.remove(address)
                deviceNames.remove(address)
                try {
                    gatt.close()
                } catch (_: Exception) {
                }
                mainHandler.post { updateScanState() }
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                activeGatts[address] = gatt
                mainHandler.post {
                    updateScanState()
                    gatt.discoverServices()
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val service = gatt.getService(SERVICE_UUID) ?: return

            service.getCharacteristic(ALERT_CHAR_UUID)?.let { alertChar ->
                alertChars[gatt.device.address] = alertChar
            }

            val sensorChar = service.getCharacteristic(SENSOR_CHAR_UUID) ?: return
            gatt.setCharacteristicNotification(sensorChar, true)
            val cccd = sensorChar.getDescriptor(CCCD_UUID) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                characteristic.uuid == SENSOR_CHAR_UUID
            ) {
                @Suppress("DEPRECATION")
                val bytes = characteristic.value ?: return
                listener.onSensorBytes(bytes.copyOf())
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == SENSOR_CHAR_UUID) {
                listener.onSensorBytes(value.copyOf())
            }
        }
    }

    companion object {
        const val SIM_NAME = "NOOR-SIM"
        val SERVICE_UUID: UUID = UUID.fromString("4e4f4f52-0000-4a1e-9b7a-0a1b2c3d4e00")
        val SENSOR_CHAR_UUID: UUID = UUID.fromString("4e4f4f52-0001-4a1e-9b7a-0a1b2c3d4e00")
        val ALERT_CHAR_UUID: UUID = UUID.fromString("4e4f4f52-0002-4a1e-9b7a-0a1b2c3d4e00")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
