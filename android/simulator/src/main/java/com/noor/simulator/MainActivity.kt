package com.noor.simulator

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial

class MainActivity : AppCompatActivity(), BleSimulatorServer.Listener {

    private lateinit var server: BleSimulatorServer
    private var isAdvertising = false

    private lateinit var txtBleStatus: TextView
    private lateinit var btnToggleBle: MaterialButton
    private lateinit var cardAlert: MaterialCardView
    private lateinit var txtAlertStatus: TextView
    private lateinit var switchVibrate: SwitchMaterial
    private lateinit var txtTxHex: TextView

    private lateinit var switchCaneActive: SwitchMaterial
    private lateinit var switchVestActive: SwitchMaterial
    private lateinit var switchCaneNoEcho: SwitchMaterial
    private lateinit var seekCane: SeekBar
    private lateinit var txtCaneValue: TextView

    private lateinit var switchVestLeftNoEcho: SwitchMaterial
    private lateinit var seekVestLeft: SeekBar
    private lateinit var txtVestLeftValue: TextView

    private lateinit var switchVestCenterNoEcho: SwitchMaterial
    private lateinit var seekVestCenter: SeekBar
    private lateinit var txtVestCenterValue: TextView

    private lateinit var switchVestRightNoEcho: SwitchMaterial
    private lateinit var seekVestRight: SeekBar
    private lateinit var txtVestRightValue: TextView

    private lateinit var switchBatteryUnknown: SwitchMaterial
    private lateinit var seekBattery: SeekBar
    private lateinit var txtBatteryValue: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startBleOrPromptBluetooth()
        } else {
            Toast.makeText(this, "Bluetooth permissions are required for NOOR-SIM", Toast.LENGTH_LONG).show()
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (server.isBluetoothReady()) {
            server.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        server = BleSimulatorServer(this, this)
        bindViews()
        setupListeners()
        syncStateFromUi()
    }

    override fun onDestroy() {
        server.stop()
        super.onDestroy()
    }

    private fun bindViews() {
        txtBleStatus = findViewById(R.id.txtBleStatus)
        btnToggleBle = findViewById(R.id.btnToggleBle)
        cardAlert = findViewById(R.id.cardAlert)
        txtAlertStatus = findViewById(R.id.txtAlertStatus)
        switchVibrate = findViewById(R.id.switchVibrate)
        txtTxHex = findViewById(R.id.txtTxHex)

        switchCaneActive = findViewById(R.id.switchCaneActive)
        switchVestActive = findViewById(R.id.switchVestActive)

        switchCaneNoEcho = findViewById(R.id.switchCaneNoEcho)
        seekCane = findViewById(R.id.seekCane)
        txtCaneValue = findViewById(R.id.txtCaneValue)

        switchVestLeftNoEcho = findViewById(R.id.switchVestLeftNoEcho)
        seekVestLeft = findViewById(R.id.seekVestLeft)
        txtVestLeftValue = findViewById(R.id.txtVestLeftValue)

        switchVestCenterNoEcho = findViewById(R.id.switchVestCenterNoEcho)
        seekVestCenter = findViewById(R.id.seekVestCenter)
        txtVestCenterValue = findViewById(R.id.txtVestCenterValue)

        switchVestRightNoEcho = findViewById(R.id.switchVestRightNoEcho)
        seekVestRight = findViewById(R.id.seekVestRight)
        txtVestRightValue = findViewById(R.id.txtVestRightValue)

        switchBatteryUnknown = findViewById(R.id.switchBatteryUnknown)
        seekBattery = findViewById(R.id.seekBattery)
        txtBatteryValue = findViewById(R.id.txtBatteryValue)
    }

    private fun setupListeners() {
        btnToggleBle.setOnClickListener {
            if (isAdvertising) {
                server.stop()
            } else {
                ensurePermissionsAndStart()
            }
        }

        val onAnyChange = { syncStateFromUi() }

        switchCaneActive.setOnCheckedChangeListener { _, _ -> onAnyChange() }
        switchVestActive.setOnCheckedChangeListener { _, _ -> onAnyChange() }
        switchBatteryUnknown.setOnCheckedChangeListener { _, _ -> onAnyChange() }

        bindSensorControls(seekCane, switchCaneNoEcho)
        bindSensorControls(seekVestLeft, switchVestLeftNoEcho)
        bindSensorControls(seekVestCenter, switchVestCenterNoEcho)
        bindSensorControls(seekVestRight, switchVestRightNoEcho)

        seekBattery.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && switchBatteryUnknown.isChecked) {
                    switchBatteryUnknown.isChecked = false
                }
                syncStateFromUi()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<MaterialButton>(R.id.btnPresetClear).setOnClickListener {
            switchCaneActive.isChecked = true
            switchVestActive.isChecked = true
            switchCaneNoEcho.isChecked = true
            switchVestLeftNoEcho.isChecked = true
            switchVestCenterNoEcho.isChecked = true
            switchVestRightNoEcho.isChecked = true
            syncStateFromUi()
        }

        findViewById<MaterialButton>(R.id.btnPresetHead).setOnClickListener {
            switchCaneActive.isChecked = true
            switchVestActive.isChecked = true
            switchCaneNoEcho.isChecked = true
            switchVestLeftNoEcho.isChecked = true
            switchVestCenterNoEcho.isChecked = false
            seekVestCenter.progress = 40
            switchVestRightNoEcho.isChecked = true
            syncStateFromUi()
        }

        findViewById<MaterialButton>(R.id.btnPresetCane).setOnClickListener {
            switchCaneActive.isChecked = true
            switchVestActive.isChecked = true
            switchCaneNoEcho.isChecked = false
            seekCane.progress = 35
            switchVestLeftNoEcho.isChecked = true
            switchVestCenterNoEcho.isChecked = true
            switchVestRightNoEcho.isChecked = true
            syncStateFromUi()
        }

        findViewById<MaterialButton>(R.id.btnSpikeTest).setOnClickListener {
            server.injectOneShotSpike(20)
            Toast.makeText(this, "Sent 1 spike packet (20 cm)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindSensorControls(seekBar: SeekBar, noEchoSwitch: SwitchMaterial) {
        noEchoSwitch.setOnCheckedChangeListener { _, _ -> syncStateFromUi() }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && noEchoSwitch.isChecked) {
                    noEchoSwitch.isChecked = false
                }
                syncStateFromUi()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun syncStateFromUi() {
        val caneCm = if (switchCaneNoEcho.isChecked) null else seekCane.progress
        val vestLeftCm = if (switchVestLeftNoEcho.isChecked) null else seekVestLeft.progress
        val vestCenterCm = if (switchVestCenterNoEcho.isChecked) null else seekVestCenter.progress
        val vestRightCm = if (switchVestRightNoEcho.isChecked) null else seekVestRight.progress
        val battery = if (switchBatteryUnknown.isChecked) null else seekBattery.progress

        txtCaneValue.text = formatSensorLabel("Cane Front (0x01)", caneCm)
        txtVestLeftValue.text = formatSensorLabel("Vest Left (0x02)", vestLeftCm)
        txtVestCenterValue.text = formatSensorLabel("Vest Center (0x03)", vestCenterCm)
        txtVestRightValue.text = formatSensorLabel("Vest Right (0x04)", vestRightCm)
        txtBatteryValue.text = if (battery == null) {
            "Simulated Battery: Unknown (0xFF)"
        } else {
            "Simulated Battery: $battery%"
        }

        val state = NoorBleProtocol.SensorState(
            caneEnabled = switchCaneActive.isChecked,
            vestEnabled = switchVestActive.isChecked,
            caneCm = caneCm,
            vestLeftCm = vestLeftCm,
            vestCenterCm = vestCenterCm,
            vestRightCm = vestRightCm,
            batteryPercent = battery
        )
        server.currentState = state
        if (!isAdvertising) {
            val preview = NoorBleProtocol.encodeFrame(state)
            txtTxHex.text = "TX preview: ${NoorBleProtocol.formatHex(preview)}"
        }
    }

    private fun formatSensorLabel(name: String, cm: Int?): String =
        if (cm == null) "$name: No echo" else "$name: $cm cm"

    private fun ensurePermissionsAndStart() {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN
            )
        }

        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startBleOrPromptBluetooth()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startBleOrPromptBluetooth() {
        if (!server.isBluetoothReady()) {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        server.start()
    }

    override fun onStatusChanged(advertising: Boolean, connectedCount: Int, error: String?) {
        isAdvertising = advertising
        if (error != null) {
            txtBleStatus.text = "Error: $error"
            btnToggleBle.text = "Start NOOR-SIM BLE Server"
            return
        }
        if (advertising) {
            txtBleStatus.text = "Advertising as ${NoorBleProtocol.SIM_DEVICE_NAME} · Connected: $connectedCount"
            btnToggleBle.text = "Stop NOOR-SIM BLE Server"
        } else {
            txtBleStatus.text = "Stopped"
            btnToggleBle.text = "Start NOOR-SIM BLE Server"
        }
    }

    override fun onPacketSent(bytes: ByteArray, subscriberCount: Int) {
        txtTxHex.text = "TX ($subscriberCount sub): ${NoorBleProtocol.formatHex(bytes)}"
    }

    override fun onAlertReceived(level: Int) {
        txtAlertStatus.text = NoorBleProtocol.alertLabel(level)
        val bgColor = when (level) {
            1 -> Color.parseColor("#DBEAFE") // blue
            2 -> Color.parseColor("#FEF3C7") // amber
            3 -> Color.parseColor("#FEE2E2") // red
            else -> Color.parseColor("#E5E7EB") // gray
        }
        cardAlert.setCardBackgroundColor(bgColor)

        if (switchVibrate.isChecked) {
            vibrateForLevel(level)
        }
    }

    private fun vibrateForLevel(level: Int) {
        val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        if (!vibrator.hasVibrator()) return

        when (level) {
            0 -> vibrator.cancel()
            1 -> vibrator.vibrate(VibrationEffect.createOneShot(40, 100))
            2 -> vibrator.vibrate(VibrationEffect.createOneShot(120, 180))
            3 -> vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 140, 60, 140), -1))
        }
    }
}
