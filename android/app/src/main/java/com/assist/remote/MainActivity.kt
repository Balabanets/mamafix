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
import android.widget.LinearLayout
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
    private lateinit var tvMdnsStatus: TextView
    private lateinit var btnAutoPair: Button
    private lateinit var btnOpenDevSettings: Button
    private lateinit var btnAutoConnect: Button
    private lateinit var tvToggleManual: TextView
    private lateinit var layoutManual: LinearLayout

    private lateinit var etPairPort: EditText
    private lateinit var etPairCode: EditText
    private lateinit var btnPairAdb: Button
    private lateinit var etConnectPort: EditText
    private lateinit var btnConnectAdb: Button

    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnRequestOverlay: Button
    private lateinit var tvServiceStatus: TextView
    private lateinit var btnToggleService: Button
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var btnEnableAccessibility: Button
    private lateinit var etServerUrl: EditText
    private lateinit var tvLinkStatus: TextView
    private lateinit var etEnrollCode: EditText
    private lateinit var btnEnroll: Button
    private lateinit var btnSaveSettings: Button

    companion object {
        private const val NOTIFICATION_PERMISSION_CODE = 1002
    }

    private val mdnsListener = object : AdbMdnsManager.MdnsListener {
        override fun onPairingPortFound(port: Int) {
            tvMdnsStatus.post {
                tvMdnsStatus.text = "⚡ Порт сопряжения: $port (готов к вводу кода)"
                tvMdnsStatus.setTextColor(getColor(android.R.color.holo_blue_light))
            }
        }

        override fun onConnectPortFound(port: Int) {
            tvMdnsStatus.post {
                tvMdnsStatus.text = "🟢 Активный порт ADB: $port"
                tvMdnsStatus.setTextColor(getColor(android.R.color.holo_green_light))
            }
            if (AdbManager.isPaired() && !AdbManager.isConnected()) {
                lifecycleScope.launch {
                    val res = AdbManager.connect(port)
                    if (res.isSuccess) {
                        updateStatus()
                    }
                }
            }
        }

        override fun onDiscoveryStatus(message: String) {
            tvMdnsStatus.post {
                tvMdnsStatus.text = message
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        AdbManager.init(this)

        etDeviceName = findViewById(R.id.etDeviceName)
        tvDeviceId = findViewById(R.id.tvDeviceId)
        tvAdbStatus = findViewById(R.id.tvAdbStatus)
        tvMdnsStatus = findViewById(R.id.tvMdnsStatus)
        btnAutoPair = findViewById(R.id.btnAutoPair)
        btnOpenDevSettings = findViewById(R.id.btnOpenDevSettings)
        btnAutoConnect = findViewById(R.id.btnAutoConnect)
        tvToggleManual = findViewById(R.id.tvToggleManual)
        layoutManual = findViewById(R.id.layoutManual)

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
        tvLinkStatus = findViewById(R.id.tvLinkStatus)
        etEnrollCode = findViewById(R.id.etEnrollCode)
        btnEnroll = findViewById(R.id.btnEnroll)
        btnSaveSettings = findViewById(R.id.btnSaveSettings)

        loadSettings()
        requestNotificationPermission()

        // Auto-start remote assistance service immediately on launch
        if (!RemoteService.isRunning) {
            val serviceIntent = Intent(this, RemoteService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        }

        btnEnroll.setOnClickListener { handleEnroll(etEnrollCode.text.toString()) }
        handleEnrollLink(intent)

        // 1-Click Auto Pairing
        btnAutoPair.setOnClickListener {
            startOneClickAutoPair()
        }

        // Direct Developer / Wireless Debugging Settings
        btnOpenDevSettings.setOnClickListener {
            openWirelessSettings()
        }

        // Auto-Connect button
        btnAutoConnect.setOnClickListener {
            handleAutoConnect()
        }

        // Toggle Manual section
        tvToggleManual.setOnClickListener {
            if (layoutManual.visibility == View.VISIBLE) {
                layoutManual.visibility = View.GONE
                tvToggleManual.text = "▶ Ввести порты вручную (если нужно)"
            } else {
                layoutManual.visibility = View.VISIBLE
                tvToggleManual.text = "▼ Скрыть ручной ввод"
            }
        }

        // Manual Fallback buttons
        btnPairAdb.setOnClickListener {
            handleManualPairing()
        }

        btnConnectAdb.setOnClickListener {
            handleManualConnect()
        }

        // Overlay permission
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

        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        btnEnableAccessibility = findViewById(R.id.btnEnableAccessibility)
        btnEnableAccessibility.setOnClickListener {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }

        btnSaveSettings.setOnClickListener {
            saveSettings()
        }
    }

    override fun onResume() {
        super.onResume()
        RemoteService.onLinkChanged = { updateLinkStatus() }
        AdbMdnsManager.startDiscovery(this)
        AdbMdnsManager.addListener(mdnsListener)
        updateStatus()
    }

    override fun onPause() {
        super.onPause()
        RemoteService.onLinkChanged = null
        AdbMdnsManager.removeListener(mdnsListener)
    }

    private fun startOneClickAutoPair() {
        requestNotificationPermission()

        // 1. Start discovery
        AdbMdnsManager.startDiscovery(this)

        // 2. Show inline reply notification in status bar
        PairingNotificationHelper.showPairingNotification(this, AdbMdnsManager.lastPairPort)

        // 3. If overlay permission granted, launch floating on-screen widget too!
        if (Settings.canDrawOverlays(this)) {
            startService(Intent(this, FloatingPairingService::class.java))
        }

        // 4. Open Developer Settings directly
        openWirelessSettings()

        Toast.makeText(
            this,
            "Нажмите «Подключить с помощью кода» в настройках и введите 6 цифр в уведомление MamaFix в шторке!",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun openWirelessSettings() {
        val intent = Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(fallback)
            } catch (e: Exception) {
                Toast.makeText(this, "Не удалось открыть настройки: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleEnrollLink(intent)
    }

    /** Кнопка «Подключить этот телефон» на странице приглашения: mamafix://enroll?code=… */
    private fun handleEnrollLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW || uri.scheme != "mamafix" || uri.host != "enroll") return
        intent.data = null // при повороте экрана код не отправляем второй раз
        val code = uri.getQueryParameter("code").orEmpty()
        etEnrollCode.setText(code)
        handleEnroll(code)
    }

    private fun handleEnroll(code: String) {
        if (!btnEnroll.isEnabled) return
        btnEnroll.isEnabled = false
        btnEnroll.text = "Подключение..."

        lifecycleScope.launch {
            val res = Enrollment.enroll(this@MainActivity, code)
            btnEnroll.isEnabled = true
            btnEnroll.text = "Подключить"

            if (res.isSuccess) {
                etEnrollCode.setText("")
                val service = RemoteService.instance
                if (service != null) {
                    service.reconnectNow()
                } else {
                    startForegroundService(Intent(this@MainActivity, RemoteService::class.java))
                }
                Toast.makeText(this@MainActivity, "Телефон подключён", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@MainActivity, res.exceptionOrNull()?.message, Toast.LENGTH_LONG).show()
            }
            updateStatus()
        }
    }

    private fun updateLinkStatus() {
        val hasKey = Enrollment.deviceKey(this) != null
        val (text, color) = when {
            !hasKey -> "Не подключено. Нажмите кнопку на странице из ссылки или введите код." to android.R.color.holo_orange_light
            !RemoteService.isRunning -> "Служба остановлена" to android.R.color.darker_gray
            RemoteService.link == RemoteService.Companion.Link.ONLINE -> "На связи" to android.R.color.holo_green_light
            RemoteService.link == RemoteService.Companion.Link.REJECTED -> "Доступ отключён. Попросите новую ссылку." to android.R.color.holo_red_light
            else -> "Подключение к серверу..." to android.R.color.holo_orange_light
        }
        tvLinkStatus.text = text
        tvLinkStatus.setTextColor(getColor(color))
        val needCode = !hasKey || RemoteService.link == RemoteService.Companion.Link.REJECTED
        etEnrollCode.visibility = if (needCode) View.VISIBLE else View.GONE
        btnEnroll.visibility = if (needCode) View.VISIBLE else View.GONE
    }

    private fun handleAutoConnect() {
        btnAutoConnect.isEnabled = false
        btnAutoConnect.text = "Подключение..."

        lifecycleScope.launch {
            val res = AdbManager.autoConnect()
            btnAutoConnect.isEnabled = true
            btnAutoConnect.text = "🔄 Авто-подключение к ADB"

            if (res.isSuccess) {
                Toast.makeText(this@MainActivity, "Успешно подключено к ADB!", Toast.LENGTH_SHORT).show()
            } else {
                val err = res.exceptionOrNull()?.message ?: "Не удалось подключиться"
                Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
            }
            updateStatus()
        }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(RemoteService.PREFS_NAME, Context.MODE_PRIVATE)
        etDeviceName.setText(RemoteService.getDeviceName(this))
        tvDeviceId.text = "ID: ${RemoteService.getDeviceId(this)}"
        etServerUrl.setText(prefs.getString(RemoteService.KEY_SERVER_URL, RemoteService.DEFAULT_SERVER_URL))

        val savedPort = AdbManager.getSavedConnectPort()
        if (savedPort > 0) {
            etConnectPort.setText(savedPort.toString())
        }
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences(RemoteService.PREFS_NAME, Context.MODE_PRIVATE)
        val name = etDeviceName.text.toString().trim()
        val url = etServerUrl.text.toString().trim()

        prefs.edit()
            .putString(RemoteService.KEY_DEVICE_NAME, name)
            .putString(RemoteService.KEY_SERVER_URL, url)
            .apply()

        Toast.makeText(this, "Настройки сохранены!", Toast.LENGTH_SHORT).show()

        if (RemoteService.isRunning) {
            stopService(Intent(this, RemoteService::class.java))
            startForegroundService(Intent(this, RemoteService::class.java))
            Toast.makeText(this, "Служба перезапущена", Toast.LENGTH_SHORT).show()
        }
        updateStatus()
    }

    private fun handleManualPairing() {
        val portStr = etPairPort.text.toString().trim()
        val code = etPairCode.text.toString().trim()

        val port = portStr.toIntOrNull()
        if (port == null || port !in 1024..65535) {
            Toast.makeText(this, "Укажите корректный порт сопряжения", Toast.LENGTH_SHORT).show()
            return
        }
        if (code.length != 6) {
            Toast.makeText(this, "Код сопряжения должен состоять из 6 цифр", Toast.LENGTH_SHORT).show()
            return
        }

        btnPairAdb.isEnabled = false
        btnPairAdb.text = "Сопряжение..."

        lifecycleScope.launch {
            val res = AdbManager.pair(port, code)
            btnPairAdb.isEnabled = true
            btnPairAdb.text = "Выполнить сопряжение (вручную)"

            if (res.isSuccess) {
                Toast.makeText(this@MainActivity, "Сопряжение успешно выполнено!", Toast.LENGTH_LONG).show()
                updateStatus()
            } else {
                val err = res.exceptionOrNull()?.message ?: "Ошибка"
                Toast.makeText(this@MainActivity, "Ошибка сопряжения: $err", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun handleManualConnect() {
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
            } else {
                val err = res.exceptionOrNull()?.message ?: "Ошибка"
                Toast.makeText(this@MainActivity, "Ошибка подключения: $err", Toast.LENGTH_LONG).show()
            }
            updateStatus()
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
        updateLinkStatus()

        // 1. ADB Status
        if (AdbManager.isConnected()) {
            tvAdbStatus.text = "Статус ADB: 🟢 Подключен (Готов к работе)"
            tvAdbStatus.setTextColor(getColor(android.R.color.holo_green_dark))
            btnAutoPair.text = "✅ Устройство уже сопряжено"
            btnAutoPair.setBackgroundColor(getColor(android.R.color.holo_green_dark))
        } else if (AdbManager.isPaired()) {
            tvAdbStatus.text = "Статус ADB: 🟡 Сопряжен (Ожидание соединения)"
            tvAdbStatus.setTextColor(getColor(android.R.color.holo_orange_dark))
            btnAutoPair.text = "⚡ Повторить сопряжение (при смене сети)"
            btnAutoPair.setBackgroundColor(getColor(android.R.color.holo_blue_dark))
        } else {
            tvAdbStatus.text = "Статус ADB: 🔴 Не подключен (Требуется сопряжение)"
            tvAdbStatus.setTextColor(getColor(android.R.color.holo_red_dark))
            btnAutoPair.text = "⚡ Начать сопряжение в 1 клик"
            btnAutoPair.setBackgroundColor(getColor(android.R.color.holo_blue_dark))
        }

        // 2. Overlay permission
        if (Settings.canDrawOverlays(this)) {
            tvOverlayStatus.text = "Окно поверх экрана: Разрешено"
            tvOverlayStatus.setTextColor(getColor(android.R.color.holo_green_dark))
            btnRequestOverlay.visibility = View.GONE
        } else {
            tvOverlayStatus.text = "Окно поверх экрана: Не включено (рекомендуется)"
            tvOverlayStatus.setTextColor(getColor(android.R.color.holo_orange_dark))
            btnRequestOverlay.visibility = View.VISIBLE
        }

        // 3. Service status
        if (RemoteService.isRunning) {
            tvServiceStatus.text = "Служба: 🟢 Активна (работает в фоне)"
            tvServiceStatus.setTextColor(getColor(android.R.color.holo_green_dark))
            btnToggleService.text = "Остановить фоновую службу"
            btnToggleService.setBackgroundColor(getColor(android.R.color.holo_red_dark))
        } else {
            tvServiceStatus.text = "Служба: ⚪ Остановлена"
            tvServiceStatus.setTextColor(getColor(android.R.color.darker_gray))
            btnToggleService.text = "Запустить фоновую службу"
            btnToggleService.setBackgroundColor(getColor(android.R.color.holo_green_dark))
        }

        // 4. Accessibility status
        if (MamaAccessibilityService.isRunning) {
            tvAccessibilityStatus.text = "Статус: 🟢 Включена (Удаленное управление активно)"
            tvAccessibilityStatus.setTextColor(getColor(android.R.color.holo_green_dark))
            btnEnableAccessibility.text = "✓ Служба активна (Настройки)"
            btnEnableAccessibility.setBackgroundColor(getColor(android.R.color.darker_gray))
        } else {
            tvAccessibilityStatus.text = "Статус: 🔴 Отключена (Требуется включить)"
            tvAccessibilityStatus.setTextColor(getColor(android.R.color.holo_red_dark))
            btnEnableAccessibility.text = "🛡️ Включить службу спец. возможностей"
            btnEnableAccessibility.setBackgroundColor(getColor(android.R.color.holo_green_dark))
        }
    }
}
