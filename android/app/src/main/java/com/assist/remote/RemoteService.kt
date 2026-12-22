package com.assist.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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

    // Номер текущего соединения: события от прежних соединений игнорируем
    @Volatile
    private var connection = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isDestroyed = false
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        const val TAG = "RemoteService"
        const val PREFS_NAME = "mamafix_prefs"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_UNATTENDED_ACCESS = "unattended_access"
        const val DEFAULT_SERVER_URL = "wss://mamafix.balabanets.uk"

        var isSessionApproved = true
        var instance: RemoteService? = null
        var isRunning = false

        /** Состояние связи с сервером для экрана приложения. */
        enum class Link { NO_KEY, CONNECTING, ONLINE, REJECTED }

        @Volatile
        var link = Link.CONNECTING
            private set
        var onLinkChanged: (() -> Unit)? = null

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

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        isSessionApproved = prefs.getBoolean(KEY_UNATTENDED_ACCESS, true)

        Enrollment.dropLegacyToken(this)
        acquireWakeLock()
        registerNetworkMonitor()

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

        // Listen for Accessibility Service state changes
        MamaAccessibilityService.onServiceStateChanged = { isReady ->
            sendAccessibilityStatus(isReady)
        }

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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning || webSocket == null) {
            connectWebSocket()
        }
        return START_STICKY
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

    private fun setLink(value: Link) {
        link = value
        mainHandler.post { onLinkChanged?.invoke() }
    }

    // Ключ и сведения об устройстве идут в заголовках: адреса запросов попадают в журналы
    private fun buildRequest(): Request {
        fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        val builder = Request.Builder()
            .url(Enrollment.httpBase(this) + "/")
            .header("X-Device-Name", enc(getDeviceName(this)))
            .header("X-Device-Model", enc("${Build.MANUFACTURER} ${Build.MODEL}"))
            .header("X-App-Version-Code", OtaManager.getCurrentVersionCode(this).toString())
            .header("X-App-Version", enc(OtaManager.getCurrentVersionName(this)))
            .header("X-Adb-Ready", AdbManager.isConnected().toString())
            .header("X-Accessibility-Ready", MamaAccessibilityService.isRunning.toString())
        return Enrollment.authorize(this, builder).build()
    }

    /** Подключиться заново, например сразу после получения ключа. */
    fun reconnectNow() {
        mainHandler.post { connectWebSocket() }
    }

    private fun connectWebSocket() {
        if (isDestroyed) return
        mainHandler.removeCallbacks(reconnectTask)

        val current = ++connection
        webSocket?.cancel()
        webSocket = null

        if (Enrollment.deviceKey(this) == null) {
            setLink(Link.NO_KEY)
            return
        }

        try {
            setLink(Link.CONNECTING)
            webSocket = client.newWebSocket(buildRequest(), object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    if (current != connection) return
                    Log.i(TAG, "WebSocket connected")
                    setLink(Link.ONLINE)
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    if (current == connection) handleMessage(text)
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    ws.close(1000, null)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    if (current != connection) return
                    Log.w(TAG, "WebSocket closed: $code")
                    scheduleReconnect(rejected = false)
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    if (current != connection) return
                    Log.e(TAG, "WebSocket failure: ${t.javaClass.simpleName} ${response?.code ?: ""}")
                    scheduleReconnect(rejected = response?.code == 401)
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating WebSocket: ${e.javaClass.simpleName}")
            scheduleReconnect(rejected = false)
        }
    }

    private val reconnectTask = Runnable { connectWebSocket() }

    // Ключ отозван: пробуем редко, пока на устройстве не введут новый код
    private fun scheduleReconnect(rejected: Boolean) {
        if (isDestroyed) return
        setLink(if (rejected) Link.REJECTED else Link.CONNECTING)
        mainHandler.removeCallbacks(reconnectTask)
        mainHandler.postDelayed(reconnectTask, if (rejected) 10 * 60 * 1000L else 5000L)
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
                serviceScope.launch {
                    OtaManager.performOtaUpdate(this@RemoteService) { statusMsg ->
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
                    handleScreenshotRequest()
                }
                "tap" -> {
                    val x = json.optDouble("x", -1.0).toFloat()
                    val y = json.optDouble("y", -1.0).toFloat()
                    val accService = MamaAccessibilityService.instance
                    if (accService != null && x >= 0 && y >= 0) {
                        accService.tap(x, y) {
                            mainHandler.postDelayed({ handleScreenshotRequest() }, 350)
                        }
                    } else {
                        val dm = resources.displayMetrics
                        val absX = if (x <= 1.0f) (x * dm.widthPixels).toInt() else x.toInt()
                        val absY = if (y <= 1.0f) (y * dm.heightPixels).toInt() else y.toInt()
                        executeShellCmd("input tap $absX $absY")
                        mainHandler.postDelayed({ handleScreenshotRequest() }, 500)
                    }
                }
                "swipe" -> {
                    val x1 = json.optDouble("x1", 0.0).toFloat()
                    val y1 = json.optDouble("y1", 0.0).toFloat()
                    val x2 = json.optDouble("x2", 0.0).toFloat()
                    val y2 = json.optDouble("y2", 0.0).toFloat()
                    val duration = json.optLong("duration", 300)
                    val accService = MamaAccessibilityService.instance
                    if (accService != null) {
                        accService.swipe(x1, y1, x2, y2, duration) {
                            mainHandler.postDelayed({ handleScreenshotRequest() }, 400)
                        }
                    } else {
                        val dm = resources.displayMetrics
                        val sx = if (x1 <= 1.0f) (x1 * dm.widthPixels).toInt() else x1.toInt()
                        val sy = if (y1 <= 1.0f) (y1 * dm.heightPixels).toInt() else y1.toInt()
                        val ex = if (x2 <= 1.0f) (x2 * dm.widthPixels).toInt() else x2.toInt()
                        val ey = if (y2 <= 1.0f) (y2 * dm.heightPixels).toInt() else y2.toInt()
                        executeShellCmd("input swipe $sx $sy $ex $ey $duration")
                        mainHandler.postDelayed({ handleScreenshotRequest() }, 500)
                    }
                }
                "key" -> {
                    val key = json.optString("key")
                    val accService = MamaAccessibilityService.instance
                    val handled = accService?.pressKey(key) ?: false
                    if (handled) {
                        mainHandler.postDelayed({ handleScreenshotRequest() }, 300)
                    } else {
                        val code = when (key.lowercase()) {
                            "back" -> 4
                            "home" -> 3
                            "recent", "recents" -> 187
                            "notifications", "notif" -> 83
                            else -> json.optInt("code", 0)
                        }
                        if (code > 0) {
                            executeShellCmd("input keyevent $code")
                            mainHandler.postDelayed({ handleScreenshotRequest() }, 400)
                        }
                    }
                }
                "type", "text" -> {
                    val text = json.optString("text")
                    val accService = MamaAccessibilityService.instance
                    val handled = accService?.typeText(text) ?: false
                    if (handled) {
                        mainHandler.postDelayed({ handleScreenshotRequest() }, 300)
                    } else {
                        executeShellCmd("input text '${text.replace("'", "\\'")}'")
                        mainHandler.postDelayed({ handleScreenshotRequest() }, 400)
                    }
                }
                "auto_confirm_adb" -> {
                    val accService = MamaAccessibilityService.instance
                    val clicked = accService?.autoConfirmAdbDialog() ?: false
                    val res = JSONObject().apply {
                        put("type", "shell_result")
                        put("deviceId", myId)
                        put("cmd", "auto_confirm_adb")
                        put("output", if (clicked) "[✓] Кнопка подтверждения ADB нажата автоматически через Accessibility!" else "[!] Кнопка подтверждения на экране не найдена.")
                    }
                    webSocket?.send(res.toString())
                    mainHandler.postDelayed({ handleScreenshotRequest() }, 500)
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

    fun sendAccessibilityStatus(isReady: Boolean) {
        val res = JSONObject().apply {
            put("type", "device_accessibility_status")
            put("deviceId", getDeviceId(this@RemoteService))
            put("accessibilityReady", isReady)
        }
        webSocket?.send(res.toString())
    }

    private fun handleScreenshotRequest() {
        val accService = MamaAccessibilityService.instance
        if (accService != null) {
            accService.takeScreen { b64, error ->
                if (b64 != null) {
                    val res = JSONObject().apply {
                        put("type", "screenshot")
                        put("deviceId", getDeviceId(this@RemoteService))
                        put("payload", b64)
                        put("source", "accessibility")
                    }
                    webSocket?.send(res.toString())
                } else {
                    Log.w(TAG, "Accessibility takeScreen error: $error. Falling back to ADB screencap...")
                    executeScreencap()
                }
            }
        } else {
            executeScreencap()
        }
    }

    fun reportPromptStatus(approved: Boolean) {
        isSessionApproved = approved
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_UNATTENDED_ACCESS, approved).apply()

        val res = JSONObject().apply {
            put("type", "session_status")
            put("deviceId", getDeviceId(this@RemoteService))
            put("approved", approved)
        }
        webSocket?.send(res.toString())
        Log.i(TAG, "Session status reported and saved: $approved")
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

    private fun registerNetworkMonitor() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "Network became available! Checking WebSocket...")
                    mainHandler.post {
                        if (webSocket == null || !isRunning) {
                            connectWebSocket()
                        }
                    }
                }
            }
            cm.registerNetworkCallback(request, networkCallback!!)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network monitor: ${e.message}")
        }
    }

    private fun unregisterNetworkMonitor() {
        try {
            if (networkCallback != null) {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(networkCallback!!)
                networkCallback = null
            }
        } catch (_: Exception) {}
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MamaFix:KeepAlive")
            wakeLock?.acquire(30 * 60 * 1000L) // 30 minutes safe guard
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire wake lock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                wakeLock = null
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isDestroyed = true
        isRunning = false
        instance = null
        unregisterNetworkMonitor()
        releaseWakeLock()
        serviceScope.cancel()
        try {
            webSocket?.close(1000, "Service destroyed")
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
