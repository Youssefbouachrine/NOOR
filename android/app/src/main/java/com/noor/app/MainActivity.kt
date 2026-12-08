package com.noor.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

class MainActivity : AppCompatActivity(), NoorService.UiListener {

    private var service: NoorService? = null
    private var bound = false
    private var latestSnapshot = NoorService.UiSnapshot()

    private lateinit var txtRustStatus: TextView
    private lateinit var btnStartStop: MaterialButton
    private lateinit var txtBleStatus: TextView
    private lateinit var cardAlert: MaterialCardView
    private lateinit var txtAlertLevel: TextView
    private lateinit var txtLastSpoken: TextView
    private lateinit var txtCaneStatus: TextView
    private lateinit var txtVestStatus: TextView

    private lateinit var btnLangFr: MaterialButton
    private lateinit var btnLangAr: MaterialButton
    private lateinit var btnLangEn: MaterialButton

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as NoorService.LocalBinder
            service = localBinder.getService().also {
                it.setUiListener(this@MainActivity)
                updateLanguageButtons(it.getLanguage())
            }
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val bleGranted = results.entries
            .filter { it.key != Manifest.permission.POST_NOTIFICATIONS }
            .all { it.value }
        if (bleGranted) {
            checkBluetoothAndStart()
        } else {
            Toast.makeText(this, "Bluetooth permissions are required", Toast.LENGTH_LONG).show()
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (isBluetoothEnabled()) {
            startNoorService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupClicks()
        renderSnapshot(latestSnapshot)

        val intent = Intent(this, NoorService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        service?.setUiListener(null)
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        super.onDestroy()
    }

    private fun bindViews() {
        txtRustStatus = findViewById(R.id.txtRustStatus)
        btnStartStop = findViewById(R.id.btnStartStop)
        txtBleStatus = findViewById(R.id.txtBleStatus)
        cardAlert = findViewById(R.id.cardAlert)
        txtAlertLevel = findViewById(R.id.txtAlertLevel)
        txtLastSpoken = findViewById(R.id.txtLastSpoken)
        txtCaneStatus = findViewById(R.id.txtCaneStatus)
        txtVestStatus = findViewById(R.id.txtVestStatus)
        btnLangFr = findViewById(R.id.btnLangFr)
        btnLangAr = findViewById(R.id.btnLangAr)
        btnLangEn = findViewById(R.id.btnLangEn)
    }

    private fun setupClicks() {
        btnStartStop.setOnClickListener {
            if (latestSnapshot.running) {
                service?.stopMonitoring()
            } else {
                ensurePermissionsAndStart()
            }
        }

        btnLangFr.setOnClickListener { selectLanguage(Speaker.Language.FRENCH) }
        btnLangAr.setOnClickListener { selectLanguage(Speaker.Language.ARABIC) }
        btnLangEn.setOnClickListener { selectLanguage(Speaker.Language.ENGLISH) }
    }

    private fun selectLanguage(language: Speaker.Language) {
        service?.setLanguage(language)
        updateLanguageButtons(language)
    }

    private fun updateLanguageButtons(selected: Speaker.Language) {
        val mapping = listOf(
            btnLangFr to Speaker.Language.FRENCH,
            btnLangAr to Speaker.Language.ARABIC,
            btnLangEn to Speaker.Language.ENGLISH
        )
        for ((btn, lang) in mapping) {
            if (lang == selected) {
                btn.setBackgroundColor(Color.parseColor("#FACC15"))
                btn.setTextColor(Color.parseColor("#111827"))
            } else {
                btn.setBackgroundColor(Color.TRANSPARENT)
                btn.setTextColor(Color.WHITE)
            }
        }
    }

    private fun ensurePermissionsAndStart() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            perms += Manifest.permission.BLUETOOTH
            perms += Manifest.permission.BLUETOOTH_ADMIN
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }

        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            checkBluetoothAndStart()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun isBluetoothEnabled(): Boolean {
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        return bm.adapter?.isEnabled == true
    }

    private fun checkBluetoothAndStart() {
        if (!isBluetoothEnabled()) {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        startNoorService()
    }

    private fun startNoorService() {
        val intent = Intent(this, NoorService::class.java).apply {
            action = NoorService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    override fun onSnapshotChanged(snapshot: NoorService.UiSnapshot) {
        latestSnapshot = snapshot
        renderSnapshot(snapshot)
    }

    private fun renderSnapshot(s: NoorService.UiSnapshot) {
        if (s.rustLoaded) {
            txtRustStatus.text = "Rust Core (JNI): Ready"
            txtRustStatus.setTextColor(Color.parseColor("#34D399"))
        } else {
            txtRustStatus.text = "Rust Core missing — run core/build-android.ps1 (${s.rustError ?: "not built"})"
            txtRustStatus.setTextColor(Color.parseColor("#F87171"))
        }

        btnStartStop.text = if (s.running) "STOP NOOR" else "START NOOR"
        btnStartStop.setBackgroundColor(
            if (s.running) Color.parseColor("#EF4444") else Color.parseColor("#FACC15")
        )
        btnStartStop.setTextColor(
            if (s.running) Color.WHITE else Color.parseColor("#111827")
        )

        txtBleStatus.text = s.bleStatus

        val core = s.coreState
        val alert = core?.caneAlert ?: RustBridge.AlertLevel.NONE
        txtAlertLevel.text = alert.name
        val cardColor = when (alert) {
            RustBridge.AlertLevel.NONE -> "#1F2937"
            RustBridge.AlertLevel.INFO -> "#1E3A8A"
            RustBridge.AlertLevel.WARNING -> "#92400E"
            RustBridge.AlertLevel.URGENT -> "#991B1B"
        }
        cardAlert.setCardBackgroundColor(Color.parseColor(cardColor))

        txtLastSpoken.text = if (s.lastSpoken.isBlank()) {
            "Last voice alert: --"
        } else {
            "Last voice alert: ${s.lastSpoken}"
        }

        txtCaneStatus.text = formatDeviceLine("Cane", core?.caneConnected == true, core?.caneBattery)
        txtVestStatus.text = formatDeviceLine("Vest", core?.vestConnected == true, core?.vestBattery)
    }

    private fun formatDeviceLine(name: String, connected: Boolean, battery: Int?): String {
        if (!connected) return "$name: Disconnected"
        val bat = battery?.let { " · Battery $it%" } ?: ""
        return "$name: Connected$bat"
    }
}
