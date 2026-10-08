package com.assist.remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var etDeviceName: EditText
    private lateinit var tvDeviceId: TextView
    private lateinit var tvAdbStatus: TextView
    private lateinit var btnOpenDevSettings: Button
    private lateinit var etPairPort: EditText
    private lateinit var etPairCode: EditText
    private lateinit var btnPairAdb: Button
    private lateinit var etConnectPort: EditText
    private lateinit var btnConnectAdb: Button
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnRequestOverlay: Button
    private lateinit var tvServiceStatus: TextView
    private lateinit var btnToggleService: Button
    private lateinit var etServerUrl: EditText
    private lateinit var etAuthToken: EditText
    private lateinit var btnSaveSettings: Button

    companion object {
        private const val NOTIFICATION_PERMISSION_CODE = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        AdbManager.init(this)

        etDeviceName = findViewById(R.id.etDeviceName)
        tvDeviceId = findViewById(R.id.tvDeviceId)
        tvAdbStatus = findViewById(R.id.tvAdbStatus)
        btnOpenDevSettings = findViewById(R.id.btnOpenDevSettings)
        etPairPort = findViewById(R.id.etPairPort)
        etPairCode = findViewById(R.id.etPairCode)
        btnPairAdb = findViewById(R.id.btnPairAdb)
        etConnectPort = findViewById(R.id.etConnectPort)
        btnConnectAdb = findViewById(R.id.btnConnectAdb)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnRequestOverlay = findViewById(R.id.btnRequestOverlay)
        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        btnToggleService = findViewById(R.id.btnToggleService)
        etServerUrl = findViewById(R.id.etServerUrl)
        etAuthToken = findViewById(R.id.etAuthToken)
        btnSaveSettings = findViewById(R.id.btnSaveSettings)

        loadSettings()
        requestNotificationPermission()

        btnOpenDevSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, "Не удалось открыть настройки разработчика", Toast.LENGTH_SHORT).show()
            }
        }

        btnPairAdb.setOnClickListener {
            handlePairing()
        }

        btnConnectAdb.setOnClickListener {
            handleConnect()
        }

        btnRequestOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnToggleService.setOnClickListener {
            toggleService()
        }

        btnSaveSettings.setOnClickListener {
            saveSettings()
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(RemoteService.PREFS_NAME, Context.MODE_PRIVATE)
        etDeviceName.setText(RemoteService.getDeviceName(this))
        tvDeviceId.text = "ID устройства: ${RemoteService.getDeviceId(this)}"
        etServerUrl.setText(prefs.getString(RemoteService.KEY_SERVER_URL, RemoteService.DEFAULT_SERVER_URL))
        etAuthToken.setText(prefs.getString(RemoteService.KEY_TOKEN, RemoteService.DEFAULT_TOKEN))

        val savedPort = AdbManager.getSavedConnectPort()
        if (savedPort > 0) {
            etConnectPort.setText(savedPort.toString())
        }
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences(RemoteService.PREFS_NAME, Context.MODE_PRIVATE)
        val name = etDeviceName.text.toString().trim()
        val url = etServerUrl.text.toString().trim()
        val token = etAuthToken.text.toString().trim()

        prefs.edit()
            .putString(RemoteService.KEY_DEVICE_NAME, name)
            .putString(RemoteService.KEY_SERVER_URL, url)
            .putString(RemoteService.KEY_TOKEN, token)
            .apply()

        Toast.makeText(this, "Настройки сохранены!", Toast.LENGTH_SHORT).show()

        if (RemoteService.isRunning) {
            // Restart service to apply new settings
            stopService(Intent(this, RemoteService::class.java))
            startForegroundService(Intent(this, RemoteService::class.java))
            Toast.makeText(this, "Служба перезапущена", Toast.LENGTH_SHORT).show()
        }
        updateStatus()
    }

    private fun handlePairing() {
        val portStr = etPairPort.text.toString().trim()
        val code = etPairCode.text.toString().trim()

        val port = portStr.toIntOrNull()
        if (port == null || port !in 1024..65535) {
            Toast.makeText(this, "Укажите корректный порт сопряжения (напр. 38192)", Toast.LENGTH_SHORT).show()
            return
        }
        if (code.length != 6) {
            Toast.makeText(this, "Код сопряжения должен состоять из 6 цифр", Toast.LENGTH_SHORT).show()
            return
        }

        btnPairAdb.isEnabled = false
        btnPairAdb.text = "Выполняется сопряжение..."

        lifecycleScope.launch {
            val res = AdbManager.pair(port, code)
            btnPairAdb.isEnabled = true
            btnPairAdb.text = "Выполнить сопряжение (Pair)"

            if (res.isSuccess) {
                Toast.makeText(this@MainActivity, "Сопряжение успешно выполнено!", Toast.LENGTH_LONG).show()
                updateStatus()
            } else {
                val err = res.exceptionOrNull()?.message ?: "Ошибка"
                Toast.makeText(this@MainActivity, "Ошибка сопряжения: $err", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun handleConnect() {
        val portStr = etConnectPort.text.toString().trim()
        val port = portStr.toIntOrNull()
        if (port == null || port !in 1024..65535) {
            Toast.makeText(this, "Укажите корректный порт подключения", Toast.LENGTH_SHORT).show()
            return
        }

        btnConnectAdb.isEnabled = false
        btnConnectAdb.text = "Подключение..."

        lifecycleScope.launch {
            val res = AdbManager.connect(port)
            btnConnectAdb.isEnabled = true
            btnConnectAdb.text = "Подключить"

            if (res.isSuccess) {
                Toast.makeText(this@MainActivity, "Успешно подключено к ADB!", Toast.LENGTH_SHORT).show()
                updateStatus()
            } else {
                val err = res.exceptionOrNull()?.message ?: "Ошибка"
                Toast.makeText(this@MainActivity, "Ошибка подключения: $err", Toast.LENGTH_LONG).show()
                updateStatus()
            }
        }
    }

    private fun toggleService() {
        val serviceIntent = Intent(this, RemoteService::class.java)
        if (RemoteService.isRunning) {
            stopService(serviceIntent)
            Toast.makeText(this, "Служба остановлена", Toast.LENGTH_SHORT).show()
        } else {
            startForegroundService(serviceIntent)
            Toast.makeText(this, "Служба запущена", Toast.LENGTH_SHORT).show()
        }
        updateStatus()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    NOTIFICATION_PERMISSION_CODE
                )
            }
        }
    }

    private fun updateStatus() {
        // 1. ADB Status
        if (AdbManager.isConnected()) {
            tvAdbStatus.text = "Статус ADB: Подключен (Готов к работе)"
            tvAdbStatus.setTextColor(getColor(android.R.color.holo_green_dark))
        } else {
            tvAdbStatus.text = "Статус ADB: Не подключен"
            tvAdbStatus.setTextColor(getColor(android.R.color.holo_red_dark))
        }

        // 2. Overlay permission
        if (Settings.canDrawOverlays(this)) {
            tvOverlayStatus.text = "Окно поверх экрана: Разрешено"
            tvOverlayStatus.setTextColor(getColor(android.R.color.holo_green_dark))
            btnRequestOverlay.visibility = View.GONE
        } else {
            tvOverlayStatus.text = "Окно поверх экрана: Требуется разрешение"
            tvOverlayStatus.setTextColor(getColor(android.R.color.holo_orange_dark))
            btnRequestOverlay.visibility = View.VISIBLE
        }

        // 3. Service status
        if (RemoteService.isRunning) {
            tvServiceStatus.text = "Служба: Активна (работает в фоне)"
            tvServiceStatus.setTextColor(getColor(android.R.color.holo_green_dark))
            btnToggleService.text = "Остановить фоновую службу"
            btnToggleService.setBackgroundColor(getColor(android.R.color.holo_red_dark))
        } else {
            tvServiceStatus.text = "Служба: Остановлена"
            tvServiceStatus.setTextColor(getColor(android.R.color.darker_gray))
            btnToggleService.text = "Запустить фоновую службу"
            btnToggleService.setBackgroundColor(getColor(android.R.color.holo_green_dark))
        }
    }
}
