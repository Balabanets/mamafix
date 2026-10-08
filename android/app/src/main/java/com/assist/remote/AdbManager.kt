package com.assist.remote

import android.content.Context
import android.util.Log
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.FileKeyProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

object AdbManager {
    private const val TAG = "AdbManager"
    private const val PREFS_NAME = "mamafix_adb_prefs"
    private const val KEY_CONNECT_PORT = "adb_connect_port"

    private var keyProvider: FileKeyProvider? = null
    private var client: AdbClient? = null
    private val mutex = Mutex()
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        val keyDir = File(context.filesDir, "adb")
        keyDir.mkdirs()
        val privKey = File(keyDir, "adbkey")
        val pubKey = File(keyDir, "adbkey.pub")
        keyProvider = FileKeyProvider(privKey, pubKey, "MamaFix-Client")
    }

    fun isConnected(): Boolean {
        return client != null && !(client?.isClosed ?: true)
    }

    suspend fun pair(port: Int, code: String): Result<Boolean> = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                val kp = keyProvider ?: throw IllegalStateException("AdbManager not initialized")
                Log.d(TAG, "Pairing with 127.0.0.1:$port using code $code")
                val result = AdbClient.pairTls(
                    host = "127.0.0.1",
                    port = port,
                    pairingCode = code.trim(),
                    keyProvider = kp,
                    connectTimeoutMs = 10000
                )
                if (result.isSuccess) {
                    Log.i(TAG, "Pairing successful!")
                    setPaired(true)
                    Result.success(true)
                } else {
                    val ex = result.exceptionOrNull() ?: Exception("Unknown pairing error")
                    Log.e(TAG, "Pairing failed: ${ex.message}")
                    Result.failure(ex)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Pairing exception: ${e.message}", e)
                Result.failure(e)
            }
        }
    }

    suspend fun autoConnect(): Result<Boolean> {
        if (isConnected()) return Result.success(true)
        val port = AdbMdnsManager.lastConnectPort ?: getSavedConnectPort()
        if (port <= 0) return Result.failure(IllegalStateException("Порт подключения еще не обнаружен"))
        return connect(port)
    }

    suspend fun connect(port: Int): Result<Boolean> = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                val kp = keyProvider ?: throw IllegalStateException("AdbManager not initialized")
                if (client != null && !client!!.isClosed) {
                    try { client!!.close() } catch (_: Exception) {}
                }

                val candidateHosts = mutableListOf("127.0.0.1")
                val mdnsHost = AdbMdnsManager.lastHost
                if (mdnsHost.isNotBlank() && !candidateHosts.contains(mdnsHost)) {
                    candidateHosts.add(mdnsHost)
                }

                var connectedClient: AdbClient? = null
                var lastErr: Exception? = null

                for (targetHost in candidateHosts) {
                    try {
                        Log.d(TAG, "Connecting TLS to $targetHost:$port...")
                        val newClient = AdbClient.connectTls(
                            host = targetHost,
                            port = port,
                            keyProvider = kp,
                            handshakeTimeoutMs = 8000
                        )
                        connectedClient = newClient
                        Log.i(TAG, "Connected to local ADB daemon successfully on $targetHost:$port!")
                        break
                    } catch (e: Exception) {
                        Log.w(TAG, "Connect to $targetHost:$port failed: ${e.message}")
                        lastErr = e
                    }
                }

                if (connectedClient != null) {
                    client = connectedClient
                    setPaired(true)
                    saveConnectPort(port)
                    Result.success(true)
                } else {
                    client = null
                    Result.failure(lastErr ?: Exception("ADB connect failed"))
                }
            } catch (e: Exception) {
                Log.e(TAG, "ADB Connect failed: ${e.message}", e)
                client = null
                Result.failure(e)
            }
        }
    }

    suspend fun executeShell(cmd: String): String = withContext(Dispatchers.IO) {
        if (!isConnected()) {
            autoConnect()
        }
        mutex.withLock {
            val c = client ?: throw IllegalStateException("ADB client is not connected")
            try {
                val result = c.shell(cmd)
                val out = result.stdoutText
                val err = result.stderrText
                if (err.isNotBlank()) {
                    if (out.isNotBlank()) "$out\n$err" else err
                } else {
                    out
                }
            } catch (e: Exception) {
                "Error executing command: ${e.message}"
            }
        }
    }

    suspend fun executeScreencap(): ByteArray? = withContext(Dispatchers.IO) {
        if (!isConnected()) {
            autoConnect()
        }
        mutex.withLock {
            val c = client ?: throw IllegalStateException("ADB client is not connected")
            try {
                val stream = c.open("exec:screencap -p")
                val bytes = stream.readToEnd()
                stream.close()
                bytes
            } catch (e: Exception) {
                Log.e(TAG, "Error executing screencap: ${e.message}", e)
                null
            }
        }
    }

    suspend fun installPackage(file: File, onProgress: suspend (Float, String) -> Unit = { _, _ -> }): Result<Boolean> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val c = client ?: return@withContext Result.failure(IllegalStateException("ADB client is not connected"))
            try {
                c.install.install(file, flags = listOf("-r", "-d")).collect { progress ->
                    onProgress(progress.percentage, progress.statusText)
                }
                Result.success(true)
            } catch (e: Exception) {
                Log.e(TAG, "Install failed: ${e.message}", e)
                Result.failure(e)
            }
        }
    }

    fun disconnect() {
        try {
            client?.close()
        } catch (_: Exception) {}
        client = null
    }

    fun getSavedConnectPort(): Int {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs?.getInt(KEY_CONNECT_PORT, 0) ?: 0
    }

    fun saveConnectPort(port: Int) {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs?.edit()?.putInt(KEY_CONNECT_PORT, port)?.apply()
    }

    private const val KEY_IS_PAIRED = "adb_is_paired"

    fun isPaired(): Boolean {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs?.getBoolean(KEY_IS_PAIRED, false) ?: false
    }

    fun setPaired(paired: Boolean) {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs?.edit()?.putBoolean(KEY_IS_PAIRED, paired)?.apply()
    }
}
