package com.assist.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

class RemoteService : Service() {

    private var webSocket: WebSocket? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isDestroyed = false
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    companion object {
        const val TAG = "RemoteService"
        const val PREFS_NAME = "mamafix_prefs"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_TOKEN = "auth_token"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_DEVICE_NAME = "device_name"
        const val DEFAULT_SERVER_URL = "wss://mamafix.balabanets.uk"
        const val DEFAULT_TOKEN = "REDACTED_OLD_TOKEN"

        var isSessionApproved = false
        var instance: RemoteService? = null
        var isRunning = false

        fun getDeviceId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            var id = prefs.getString(KEY_DEVICE_ID, null)
            if (id.isNullOrBlank()) {
                val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                id = if (!androidId.isNullOrBlank() && androidId != "9774d56d682e549c") {
                    androidId
                } else {
                    UUID.randomUUID().toString().substring(0, 8)
                }
                prefs.edit().putString(KEY_DEVICE_ID, id).apply()
            }
            return id
        }

        fun getDeviceName(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedName = prefs.getString(KEY_DEVICE_NAME, null)
            if (!savedName.isNullOrBlank()) return savedName
            return "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true
        isDestroyed = false
        AdbManager.init(this)
        startForegroundNotification()
        connectWebSocket()

        // Start mDNS discovery and auto-connect to ADB
        AdbMdnsManager.startDiscovery(this)
        AdbMdnsManager.addListener(object : AdbMdnsManager.MdnsListener {
            override fun onConnectPortFound(port: Int) {
                if (!AdbManager.isConnected()) {
                    serviceScope.launch {
                        Log.d(TAG, "mDNS found active connect port $port. Auto-connecting...")
                        val res = AdbManager.connect(port)
                        if (res.isSuccess) {
                            sendAdbStatus(true)
                        }
                    }
                }
            }
        })

        // Auto-connect to ADB if a port was previously saved
        serviceScope.launch {
            val savedPort = AdbManager.getSavedConnectPort()
            if (savedPort > 0 && !AdbManager.isConnected()) {
                Log.d(TAG, "Attempting auto-connect to saved ADB port: $savedPort")
                val res = AdbManager.connect(savedPort)
                if (res.isSuccess) {
                    sendAdbStatus(true)
                }
            }
        }
    }

    private fun startForegroundNotification() {
        val channelId = "assist_channel"
        val channel = NotificationChannel(
            channelId,
            "MamaFix Remote Assist",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Фоновая служба удаленной помощи"
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)

        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("MamaFix: Служба активна (v${OtaManager.getCurrentVersionName(this)})")
            .setContentText("Устройство: ${getDeviceName(this)}")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        startForeground(1, notification)
    }

    private fun getWebSocketUrl(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var baseUrl = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)?.trim() ?: DEFAULT_SERVER_URL
        val token = prefs.getString(KEY_TOKEN, DEFAULT_TOKEN)?.trim() ?: DEFAULT_TOKEN
        val deviceId = getDeviceId(this)
        val deviceName = getDeviceName(this)
        val model = "${Build.MANUFACTURER} ${Build.MODEL}"
        val verCode = OtaManager.getCurrentVersionCode(this)
        val verName = OtaManager.getCurrentVersionName(this)

        if (!baseUrl.startsWith("ws://") && !baseUrl.startsWith("wss://")) {
            baseUrl = if (baseUrl.startsWith("http://")) {
                baseUrl.replaceFirst("http://", "ws://")
            } else if (baseUrl.startsWith("https://")) {
                baseUrl.replaceFirst("https://", "wss://")
            } else {
                "wss://$baseUrl"
            }
        }

        val separator = if (baseUrl.contains("?")) "&" else "?"
        val encName = URLEncoder.encode(deviceName, "UTF-8")
        val encModel = URLEncoder.encode(model, "UTF-8")
        val encVerName = URLEncoder.encode(verName, "UTF-8")

        val adbReady = AdbManager.isConnected()
        return "$baseUrl${separator}type=device&token=$token&id=$deviceId&name=$encName&model=$encModel&verCode=$verCode&verName=$encVerName&adbReady=$adbReady"
    }

    private fun connectWebSocket() {
        if (isDestroyed) return

        try {
            webSocket?.cancel()
            val url = getWebSocketUrl()
            Log.d(TAG, "Connecting to WebSocket: $url")

            val request = Request.Builder().url(url).build()
            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    Log.i(TAG, "WebSocket connected successfully to server")
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    Log.d(TAG, "Received message: $text")
                    handleMessage(text)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    Log.w(TAG, "WebSocket closed: $code / $reason")
                    scheduleReconnect()
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    Log.e(TAG, "WebSocket failure: ${t.message}")
                    scheduleReconnect()
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating WebSocket: ${e.message}")
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (isDestroyed) return
        mainHandler.postDelayed({
            if (!isDestroyed) {
                Log.d(TAG, "Attempting WebSocket reconnection...")
                connectWebSocket()
            }
        }, 5000)
    }

    private fun handleMessage(jsonStr: String) {
        try {
            val json = JSONObject(jsonStr)
            val action = json.optString("action")
            val targetDeviceId = json.optString("targetDeviceId")
            val myId = getDeviceId(this)

            // If message targeted to specific device and doesn't match ours, ignore
            if (targetDeviceId.isNotEmpty() && targetDeviceId != myId) {
                return
            }

            // OTA Update command can be executed even without prompt (or admin triggered)
            if (action == "ota_update") {
                val apkUrl = json.optString("url", "https://mamafix.balabanets.uk/download/mamafix.apk")
                serviceScope.launch {
                    OtaManager.performOtaUpdate(this@RemoteService, apkUrl) { statusMsg ->
                        val res = JSONObject().apply {
                            put("type", "ota_status")
                            put("deviceId", myId)
                            put("status", statusMsg)
                        }
                        webSocket?.send(res.toString())
                    }
                }
                return
            }

            if (action == "set_device_name") {
                val newName = json.optString("name")
                if (newName.isNotBlank()) {
                    val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    prefs.edit().putString(KEY_DEVICE_NAME, newName).apply()
                    startForegroundNotification()
                    Log.i(TAG, "Device name updated from server to: $newName")
                }
                return
            }

            if (action == "reconnect_adb") {
                serviceScope.launch {
                    val res = AdbManager.autoConnect()
                    sendAdbStatus(res.isSuccess)
                    val out = if (res.isSuccess) {
                        "✅ ADB успешно подключен на устройстве!"
                    } else {
                        "❌ Ошибка подключения ADB: ${res.exceptionOrNull()?.message}"
                    }
                    val resJson = JSONObject().apply {
                        put("type", "shell_result")
                        put("deviceId", myId)
                        put("cmd", "reconnect_adb")
                        put("output", out)
                    }
                    webSocket?.send(resJson.toString())
                }
                return
            }

            if (action == "start_auto_pair") {
                serviceScope.launch {
                    AdbMdnsManager.startDiscovery(this@RemoteService)
                    PairingNotificationHelper.showPairingNotification(this@RemoteService, AdbMdnsManager.lastPairPort)
                    if (Settings.canDrawOverlays(this@RemoteService)) {
                        startService(Intent(this@RemoteService, FloatingPairingService::class.java))
                    }
                    val intent = Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(intent)
                    } catch (_: Exception) {
                        val fb = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        try { startActivity(fb) } catch (_: Exception) {}
                    }
                    val resJson = JSONObject().apply {
                        put("type", "shell_result")
                        put("deviceId", myId)
                        put("cmd", "start_auto_pair")
                        put("output", "[*] Запущено авто-сопряжение на телефоне! Экран настроек открыт, форма ввода отправлена в шторку уведомлений.")
                    }
                    webSocket?.send(resJson.toString())
                }
                return
            }

            if (action == "request_prompt") {
                val intent = Intent(this, OverlayPromptActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(intent)
                return
            }

            // If user hasn't approved the session, block commands
            if (!isSessionApproved) {
                Log.w(TAG, "Command $action rejected: session not approved")
                val myName = getDeviceName(this)
                val err = JSONObject().apply {
                    put("type", "error")
                    put("deviceId", myId)
                    put("message", "Сессия не подтверждена на «$myName». Сначала запросите подтверждение сессии.")
                }
                webSocket?.send(err.toString())
                return
            }

            when (action) {
                "screenshot" -> {
                    executeScreencap()
                }
                "shell" -> {
                    val cmd = json.optString("cmd")
                    executeShellCmd(cmd)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling message: ${e.message}")
        }
    }

    fun sendAdbStatus(isConnected: Boolean) {
        val res = JSONObject().apply {
            put("type", "device_adb_status")
            put("deviceId", getDeviceId(this@RemoteService))
            put("adbReady", isConnected)
        }
        webSocket?.send(res.toString())
    }

    fun reportPromptStatus(approved: Boolean) {
        isSessionApproved = approved
        val res = JSONObject().apply {
            put("type", "session_status")
            put("deviceId", getDeviceId(this@RemoteService))
            put("approved", approved)
        }
        webSocket?.send(res.toString())
        Log.i(TAG, "Session status reported: $approved")
    }

    private fun executeShellCmd(cmd: String) {
        serviceScope.launch {
            try {
                if (!AdbManager.isConnected()) {
                    Log.d(TAG, "ADB not connected. Trying autoConnect before shell...")
                    AdbManager.autoConnect()
                }

                if (!AdbManager.isConnected()) {
                    val err = JSONObject().apply {
                        put("type", "shell_result")
                        put("deviceId", getDeviceId(this@RemoteService))
                        put("cmd", cmd)
                        put("output", "Ошибка: ADB не подключен на телефоне!\n1) Убедитесь, что 'Беспроводная отладка' включена в настройках.\n2) В веб-панели нажмите '⚡ Запустить сопряжение' или '🔄 Переподключить ADB'.")
                    }
                    webSocket?.send(err.toString())
                    sendAdbStatus(false)
                    return@launch
                }

                sendAdbStatus(true)
                val output = AdbManager.executeShell(cmd)
                val res = JSONObject().apply {
                    put("type", "shell_result")
                    put("deviceId", getDeviceId(this@RemoteService))
                    put("cmd", cmd)
                    put("output", output)
                }
                webSocket?.send(res.toString())
            } catch (e: Exception) {
                val err = JSONObject().apply {
                    put("type", "shell_result")
                    put("deviceId", getDeviceId(this@RemoteService))
                    put("cmd", cmd)
                    put("output", "Error: ${e.message}")
                }
                webSocket?.send(err.toString())
            }
        }
    }

    private fun executeScreencap() {
        serviceScope.launch {
            try {
                if (!AdbManager.isConnected()) {
                    Log.d(TAG, "ADB not connected. Trying autoConnect before screencap...")
                    AdbManager.autoConnect()
                }

                if (!AdbManager.isConnected()) {
                    val err = JSONObject().apply {
                        put("type", "error")
                        put("deviceId", getDeviceId(this@RemoteService))
                        put("message", "ADB не подключен на телефоне. Нажмите '⚡ Запустить сопряжение' или '🔄 Переподключить ADB'.")
                    }
                    webSocket?.send(err.toString())
                    sendAdbStatus(false)
                    return@launch
                }

                sendAdbStatus(true)
                val bytes = AdbManager.executeScreencap()
                if (bytes != null && bytes.isNotEmpty()) {
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    val res = JSONObject().apply {
                        put("type", "screenshot")
                        put("deviceId", getDeviceId(this@RemoteService))
                        put("payload", b64)
                    }
                    webSocket?.send(res.toString())
                } else {
                    val err = JSONObject().apply {
                        put("type", "error")
                        put("deviceId", getDeviceId(this@RemoteService))
                        put("message", "Команда screencap не вернула данные изображения")
                    }
                    webSocket?.send(err.toString())
                }
            } catch (e: Exception) {
                val err = JSONObject().apply {
                    put("type", "error")
                    put("deviceId", getDeviceId(this@RemoteService))
                    put("message", "Ошибка снятия скриншота: ${e.message}")
                }
                webSocket?.send(err.toString())
            }
        }
    }

    override fun onDestroy() {
        isDestroyed = true
        isRunning = false
        instance = null
        serviceScope.cancel()
        try {
            webSocket?.close(1000, "Service destroyed")
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
