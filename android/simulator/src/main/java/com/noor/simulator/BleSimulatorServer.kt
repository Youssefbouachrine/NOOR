package com.noor.simulator

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE GATT Server + Advertiser that acts as `NOOR-SIM`.
 *
 * Streams 4/12/16-byte sensor notifications every 100 ms (10 Hz) to any
 * subscribed central (nRF Connect or Phone A) and reports incoming 1-byte
 * alert commands (`0..3`).
 */
@SuppressLint("MissingPermission")
class BleSimulatorServer(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onStatusChanged(advertising: Boolean, connectedCount: Int, error: String? = null)
        fun onPacketSent(bytes: ByteArray, subscriberCount: Int)
        fun onAlertReceived(level: Int)
    }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var sensorCharacteristic: BluetoothGattCharacteristic? = null
    private var previousAdapterName: String? = null

    private val connectedDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val subscribedDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val cccdValues = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    var currentState = NoorBleProtocol.SensorState()

    @Volatile
    private var oneShotSpikeCm: Int? = null

    @Volatile
    private var latestFrame: ByteArray = NoorBleProtocol.encodeFrame(currentState)

    @Volatile
    private var isRunning = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return

            val stateToSend = oneShotSpikeCm?.let { spike ->
                oneShotSpikeCm = null
                currentState.copy(caneEnabled = true, caneCm = spike)
            } ?: currentState

            val frame = NoorBleProtocol.encodeFrame(stateToSend)
            latestFrame = frame

            if (frame.isNotEmpty() && subscribedDevices.isNotEmpty()) {
                notifySubscribers(frame)
            }
            mainHandler.post { listener.onPacketSent(frame, subscribedDevices.size) }
            mainHandler.postDelayed(this, NoorBleProtocol.NOTIFY_INTERVAL_MS)
        }
    }

    fun isBluetoothReady(): Boolean = adapter != null && adapter.isEnabled

    fun injectOneShotSpike(distanceCm: Int = 20) {
        oneShotSpikeCm = distanceCm
    }

    fun start(): Boolean {
        if (isRunning) return true
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            listener.onStatusChanged(false, 0, "Bluetooth is off or unavailable")
            return false
        }
        val leAdvertiser = btAdapter.bluetoothLeAdvertiser
        if (leAdvertiser == null) {
            listener.onStatusChanged(false, 0, "This phone does not support BLE advertising")
            return false
        }

        // Temporarily advertise a recognizable name in the scan response.
        try {
            previousAdapterName = btAdapter.name
            if (previousAdapterName != NoorBleProtocol.SIM_DEVICE_NAME) {
                btAdapter.name = NoorBleProtocol.SIM_DEVICE_NAME
            }
        } catch (_: SecurityException) {
            previousAdapterName = null
        }

        val server = bluetoothManager.openGattServer(context, gattCallback)
        if (server == null) {
            restoreAdapterName()
            listener.onStatusChanged(false, 0, "Failed to open GATT server")
            return false
        }

        val service = buildNoorService()
        if (!server.addService(service)) {
            server.close()
            restoreAdapterName()
            listener.onStatusChanged(false, 0, "Failed to register NOOR GATT service")
            return false
        }

        gattServer = server
        advertiser = leAdvertiser
        isRunning = true

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        // Put the 128-bit UUID in the primary packet and the device name in the scan response
        // so we stay within the 31-byte BLE advertising limit.
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(NoorBleProtocol.SERVICE_UUID))
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        leAdvertiser.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
        mainHandler.post(tickRunnable)
        return true
    }

    fun stop(notifyListener: Boolean = true) {
        if (!isRunning && gattServer == null) return
        isRunning = false
        mainHandler.removeCallbacks(tickRunnable)

        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Exception) {
        }

        advertiser = null
        gattServer = null
        sensorCharacteristic = null
        connectedDevices.clear()
        subscribedDevices.clear()
        cccdValues.clear()
        restoreAdapterName()
        if (notifyListener) {
            mainHandler.post { listener.onStatusChanged(false, 0, null) }
        }
    }

    private fun restoreAdapterName() {
        val oldName = previousAdapterName ?: return
        previousAdapterName = null
        try {
            if (adapter?.name == NoorBleProtocol.SIM_DEVICE_NAME) {
                adapter.name = oldName
            }
        } catch (_: SecurityException) {
        }
    }

    private fun buildNoorService(): BluetoothGattService {
        val service = BluetoothGattService(
            NoorBleProtocol.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        val sensorChar = BluetoothGattCharacteristic(
            NoorBleProtocol.SENSOR_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        val cccd = BluetoothGattDescriptor(
            NoorBleProtocol.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        sensorChar.addDescriptor(cccd)
        sensorCharacteristic = sensorChar

        val alertChar = BluetoothGattCharacteristic(
            NoorBleProtocol.ALERT_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        service.addCharacteristic(sensorChar)
        service.addCharacteristic(alertChar)
        return service
    }

    private fun notifySubscribers(bytes: ByteArray) {
        val server = gattServer ?: return
        val char = sensorCharacteristic ?: return
        for (device in subscribedDevices.values) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, char, false, bytes)
                } else {
                    @Suppress("DEPRECATION")
                    char.value = bytes
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(device, char, false)
                }
            } catch (_: Exception) {
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            mainHandler.post {
                listener.onStatusChanged(true, connectedDevices.size, null)
            }
        }

        override fun onStartFailure(errorCode: Int) {
            val reason = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "Advertising data too large"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "Too many BLE advertisers"
                ADVERTISE_FAILED_ALREADY_STARTED -> "Already advertising"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "BLE advertising unsupported"
                else -> "Advertising failed (code $errorCode)"
            }
            mainHandler.post {
                stop(notifyListener = false)
                listener.onStatusChanged(false, 0, reason)
            }
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedDevices[device.address] = device
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectedDevices.remove(device.address)
                subscribedDevices.remove(device.address)
                cccdValues.remove(device.address)
            }
            val count = connectedDevices.size
            mainHandler.post { listener.onStatusChanged(isRunning, count, null) }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == NoorBleProtocol.SENSOR_CHAR_UUID) {
                val data = latestFrame
                if (offset > data.size) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                } else {
                    gattServer?.sendResponse(
                        device,
                        requestId,
                        BluetoothGatt.GATT_SUCCESS,
                        offset,
                        data.copyOfRange(offset, data.size)
                    )
                }
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (characteristic.uuid == NoorBleProtocol.ALERT_CHAR_UUID && value != null && value.isNotEmpty()) {
                val level = (value[0].toInt() and 0xFF).coerceIn(0, 3)
                mainHandler.post { listener.onAlertReceived(level) }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                }
            } else if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            if (descriptor.uuid == NoorBleProtocol.CCCD_UUID) {
                val current = cccdValues[device.address] ?: byteArrayOf(0x00, 0x00)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, current)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (descriptor.uuid == NoorBleProtocol.CCCD_UUID && value != null) {
                cccdValues[device.address] = value.copyOf()
                if (value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                    subscribedDevices[device.address] = device
                } else if (value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)) {
                    subscribedDevices.remove(device.address)
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                }
            } else if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            }
        }
    }
}
