package com.noor.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton

class MainActivity : AppCompatActivity(), NoorService.UiListener {

    private var service: NoorService? = null
    private var bound = false
    private var latestSnapshot = NoorService.UiSnapshot()

    private lateinit var txtModelStatus: TextView
    private lateinit var btnStartStop: MaterialButton
    private lateinit var btnDescribeNow: MaterialButton
    private lateinit var txtCameraStatus: TextView
    private lateinit var txtLastDescription: TextView
    private lateinit var editCameraUrl: EditText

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

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        startAutoMode()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        loadSavedCameraUrl()
        setupClicks()
        renderSnapshot(latestSnapshot)

        val intent = Intent(this, NoorService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        saveCameraUrl()
        service?.setUiListener(null)
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        super.onDestroy()
    }

    private fun bindViews() {
        txtModelStatus = findViewById(R.id.txtModelStatus)
        btnStartStop = findViewById(R.id.btnStartStop)
        btnDescribeNow = findViewById(R.id.btnDescribeNow)
        txtCameraStatus = findViewById(R.id.txtCameraStatus)
        txtLastDescription = findViewById(R.id.txtLastDescription)
        editCameraUrl = findViewById(R.id.editCameraUrl)
        btnLangFr = findViewById(R.id.btnLangFr)
        btnLangAr = findViewById(R.id.btnLangAr)
        btnLangEn = findViewById(R.id.btnLangEn)
    }

    private fun setupClicks() {
        btnStartStop.setOnClickListener {
            saveCameraUrl()
            if (latestSnapshot.autoRunning) {
                service?.stopAuto()
            } else {
                ensureNotificationPermissionThenStart()
            }
        }

        btnDescribeNow.setOnClickListener {
            saveCameraUrl()
            val url = editCameraUrl.text.toString().trim()
            service?.describeOnce(url)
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

    private fun ensureNotificationPermissionThenStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startAutoMode()
        }
    }

    private fun startAutoMode() {
        val url = editCameraUrl.text.toString().trim()
        val intent = Intent(this, NoorService::class.java).apply {
            action = NoorService.ACTION_START_AUTO
        }
        ContextCompat.startForegroundService(this, intent)
        service?.startAuto(url)
    }

    private fun loadSavedCameraUrl() {
        val prefs = getSharedPreferences("noor_prefs", Context.MODE_PRIVATE)
        val saved = prefs.getString("camera_url", NoorService.DEFAULT_CAMERA_URL)
        editCameraUrl.setText(saved)
    }

    private fun saveCameraUrl() {
        val prefs = getSharedPreferences("noor_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("camera_url", editCameraUrl.text.toString().trim()).apply()
    }

    override fun onSnapshotChanged(snapshot: NoorService.UiSnapshot) {
        latestSnapshot = snapshot
        renderSnapshot(snapshot)
    }

    private fun renderSnapshot(s: NoorService.UiSnapshot) {
        txtModelStatus.text = s.modelStatus
        txtModelStatus.setTextColor(
            if (s.modelLoaded) Color.parseColor("#34D399") else Color.parseColor("#F87171")
        )

        btnStartStop.text = if (s.autoRunning) "STOP AUTO" else "START AUTO"
        btnStartStop.setBackgroundColor(
            if (s.autoRunning) Color.parseColor("#EF4444") else Color.parseColor("#FACC15")
        )
        btnStartStop.setTextColor(
            if (s.autoRunning) Color.WHITE else Color.parseColor("#111827")
        )

        btnDescribeNow.isEnabled = !s.busy
        txtCameraStatus.text = "Camera: ${s.cameraStatus}"
        txtLastDescription.text = s.lastDescription.ifBlank { "--" }
    }
}
