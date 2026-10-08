package com.assist.remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var tvShizukuStatus: TextView
    private lateinit var tvServiceStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnRequestShizuku: Button
    private lateinit var btnRequestOverlay: Button
    private lateinit var btnToggleService: Button
    private lateinit var btnSaveSettings: Button
    private lateinit var etServerUrl: EditText
    private lateinit var etAuthToken: EditText

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        updateStatus()
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Shizuku доступ разрешен!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Shizuku доступ отклонен", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val SHIZUKU_PERMISSION_CODE = 1001
        private const val NOTIFICATION_PERMISSION_CODE = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnRequestShizuku = findViewById(R.id.btnRequestShizuku)
        btnRequestOverlay = findViewById(R.id.btnRequestOverlay)
        btnToggleService = findViewById(R.id.btnToggleService)
        btnSaveSettings = findViewById(R.id.btnSaveSettings)
        etServerUrl = findViewById(R.id.etServerUrl)
        etAuthToken = findViewById(R.id.etAuthToken)

        loadSettings()
        requestNotificationPermission()

        btnRequestShizuku.setOnClickListener {
            requestShizukuPermission()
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

        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        } catch (e: Exception) {
            // Shizuku provider may not be ready yet
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        } catch (e: Exception) {}
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(RemoteService.PREFS_NAME, Context.MODE_PRIVATE)
        etServerUrl.setText(prefs.getString(RemoteService.KEY_SERVER_URL, RemoteService.DEFAULT_SERVER_URL))
        etAuthToken.setText(prefs.getString(RemoteService.KEY_TOKEN, RemoteService.DEFAULT_TOKEN))
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences(RemoteService.PREFS_NAME, Context.MODE_PRIVATE)
        val url = etServerUrl.text.toString().trim()
        val token = etAuthToken.text.toString().trim()

        prefs.edit()
            .putString(RemoteService.KEY_SERVER_URL, url)
            .putString(RemoteService.KEY_TOKEN, token)
            .apply()

        Toast.makeText(this, "Настройки сохранены!", Toast.LENGTH_SHORT).show()

        if (RemoteService.isRunning) {
            // Restart service to apply new settings
            stopService(Intent(this, RemoteService::class.java))
            startForegroundService(Intent(this, RemoteService::class.java))
            Toast.makeText(this, "Служба перезапущена с новыми параметрами", Toast.LENGTH_SHORT).show()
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

    private fun requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(this, "Shizuku не запущен на устройстве!", Toast.LENGTH_LONG).show()
                return
            }

            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Разрешение Shizuku уже предоставлено!", Toast.LENGTH_SHORT).show()
            } else if (Shizuku.shouldShowRequestPermissionRationale()) {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_CODE)
            } else {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_CODE)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка Shizuku: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateStatus() {
        // 1. Shizuku status
        try {
            if (Shizuku.pingBinder()) {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    tvShizukuStatus.text = "Shizuku: Подключен (разрешение есть)"
                    tvShizukuStatus.setTextColor(getColor(android.R.color.holo_green_dark))
                    btnRequestShizuku.visibility = View.GONE
                } else {
                    tvShizukuStatus.text = "Shizuku: Работает, но нужно разрешение"
                    tvShizukuStatus.setTextColor(getColor(android.R.color.holo_orange_dark))
                    btnRequestShizuku.visibility = View.VISIBLE
                }
            } else {
                tvShizukuStatus.text = "Shizuku: Не запущен в системе"
                tvShizukuStatus.setTextColor(getColor(android.R.color.holo_red_dark))
                btnRequestShizuku.visibility = View.VISIBLE
            }
        } catch (e: Exception) {
            tvShizukuStatus.text = "Shizuku: Не доступен (${e.message})"
            tvShizukuStatus.setTextColor(getColor(android.R.color.holo_red_dark))
            btnRequestShizuku.visibility = View.VISIBLE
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
            btnToggleService.text = "Остановить службу"
        } else {
            tvServiceStatus.text = "Служба: Остановлена"
            tvServiceStatus.setTextColor(getColor(android.R.color.darker_gray))
            btnToggleService.text = "Запустить службу"
        }
    }
}
