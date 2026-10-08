package com.assist.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

class RemoteService : Service() {

    private var webSocket: WebSocket? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isDestroyed = false

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    companion object {
        const val TAG = "RemoteService"
        const val PREFS_NAME = "mamafix_prefs"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_TOKEN = "auth_token"
        const val DEFAULT_SERVER_URL = "wss://mamafix.balabanets.uk"
        const val DEFAULT_TOKEN = "REDACTED_OLD_TOKEN"

        var isSessionApproved = false
        var instance: RemoteService? = null
        var isRunning = false
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true
        isDestroyed = false
        startForegroundNotification()
        connectWebSocket()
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
            .setContentTitle("MamaFix: Удаленная помощь активна")
            .setContentText("Связь с сервером установлена")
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
        return "$baseUrl${separator}type=device&token=$token"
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
                    Log.i(TAG, "WebSocket connected successfully")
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

            if (action == "request_prompt") {
                // Запуск прозрачного диалога поверх экрана
                val intent = Intent(this, OverlayPromptActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(intent)
                return
            }

            // Если мама еще не нажала "Да", дальнейшие действия блокируются
            if (!isSessionApproved) {
                Log.w(TAG, "Command $action rejected: session not approved")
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

    fun reportPromptStatus(approved: Boolean) {
        isSessionApproved = approved
        val res = JSONObject().apply {
            put("type", "session_status")
            put("approved", approved)
        }
        webSocket?.send(res.toString())
        Log.i(TAG, "Session status reported: $approved")
    }

    private fun newShizukuProcess(cmd: Array<String>): java.lang.Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        method.isAccessible = true
        return method.invoke(null, cmd, null, null) as java.lang.Process
    }

    private fun executeShellCmd(cmd: String) {
        Thread {
            try {
                if (!Shizuku.pingBinder()) {
                    throw IllegalStateException("Shizuku service is not running")
                }
                // Вызов через Shizuku Process
                val process = newShizukuProcess(arrayOf("sh", "-c", cmd))
                val output = process.inputStream.bufferedReader().readText()
                val errOutput = process.errorStream.bufferedReader().readText()
                process.waitFor()

                val fullOutput = if (errOutput.isNotEmpty()) {
                    if (output.isNotEmpty()) "$output\n$errOutput" else errOutput
                } else {
                    output
                }

                val res = JSONObject().apply {
                    put("type", "shell_result")
                    put("cmd", cmd)
                    put("output", fullOutput)
                }
                webSocket?.send(res.toString())
            } catch (e: Exception) {
                val err = JSONObject().apply {
                    put("type", "shell_result")
                    put("cmd", cmd)
                    put("output", "Error: ${e.message}")
                }
                webSocket?.send(err.toString())
            }
        }.start()
    }

    private fun executeScreencap() {
        Thread {
            try {
                if (!Shizuku.pingBinder()) {
                    throw IllegalStateException("Shizuku service is not running")
                }
                // Получаем бинарный скриншот через screencap -p
                val process = newShizukuProcess(arrayOf("screencap", "-p"))
                val bytes = process.inputStream.readBytes()
                process.waitFor()

                if (bytes.isNotEmpty()) {
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    val res = JSONObject().apply {
                        put("type", "screenshot")
                        put("payload", b64)
                    }
                    webSocket?.send(res.toString())
                } else {
                    Log.e(TAG, "Screenshot empty")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error executing screencap: ${e.message}")
            }
        }.start()
    }

    override fun onDestroy() {
        isDestroyed = true
        isRunning = false
        instance = null
        try {
            webSocket?.close(1000, "Service destroyed")
        } catch (e: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
