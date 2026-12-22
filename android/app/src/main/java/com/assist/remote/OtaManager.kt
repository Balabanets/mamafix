package com.assist.remote

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

object OtaManager {
    private const val TAG = "OtaManager"
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    fun getCurrentVersionCode(context: Context): Long {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode.toLong()
            }
        } catch (_: Exception) {
            1L
        }
    }

    fun getCurrentVersionName(context: Context): String {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
    }

    suspend fun performOtaUpdate(
        context: Context,
        onProgress: suspend (String) -> Unit
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            // Адрес из команды не принимаем: обновление берём только со своего сервера
            val downloadUrl = "${Enrollment.httpBase(context)}/download/mamafix.apk"
            onProgress("Загрузка обновления...")

            val targetFile = File(context.getExternalFilesDir(null), "update.apk")
            if (targetFile.exists()) targetFile.delete()

            val request = Enrollment.authorize(context, Request.Builder().url(downloadUrl)).build()
            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                val err = "HTTP ошибка загрузки: ${response.code}"
                onProgress(err)
                return@withContext Result.failure(Exception(err))
            }

            val body = response.body ?: return@withContext Result.failure(Exception("Пустое тело ответа"))
            val inStream = body.byteStream()
            val outStream = FileOutputStream(targetFile)

            inStream.use { input ->
                outStream.use { output ->
                    input.copyTo(output)
                }
            }

            val fileSizeMb = String.format("%.2f", targetFile.length() / (1024.0 * 1024.0))
            onProgress("APK скачан ($fileSizeMb МБ). Проверка пакета...")

            // Verify downloaded APK
            val pkgInfo = context.packageManager.getPackageArchiveInfo(targetFile.absolutePath, 0)
            if (pkgInfo == null) {
                val err = "Ошибка: Скачанный файл не является корректным APK"
                onProgress(err)
                return@withContext Result.failure(Exception(err))
            }
            val newVerCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
            val currentVerCode = getCurrentVersionCode(context)
            Log.d(TAG, "Downloaded APK verCode=$newVerCode, current verCode=$currentVerCode")

            if (newVerCode in 1..currentVerCode) {
                val msg = "Скачанный APK (v$newVerCode) не новее текущего (v$currentVerCode). Обновление не требуется."
                onProgress(msg)
                return@withContext Result.success(false)
            }

            // 1. If ADB is connected, execute silent, autonomous installation via native streaming!
            if (AdbManager.isConnected()) {
                onProgress("Выполняется тихая установка в фоне через ADB...")
                val installResult = AdbManager.installPackage(targetFile) { percent, status ->
                    Log.d(TAG, "Install progress: $percent% - $status")
                }

                if (installResult.isSuccess) {
                    onProgress("Установка через ADB успешна! Перезапуск службы...")
                    return@withContext Result.success(true)
                } else {
                    val errMsg = installResult.exceptionOrNull()?.message ?: "Неизвестная ошибка"
                    onProgress("ADB install не удался: $errMsg. Открываю системный установщик...")
                }
            }

            // 2. Fallback to standard PackageInstaller via FileProvider
            withContext(Dispatchers.Main) {
                installViaSystem(context, targetFile)
            }
            onProgress("Системный установщик запущен на экране устройства.")
            Result.success(true)
        } catch (e: Exception) {
            Log.e(TAG, "OTA failed: ${e.message}", e)
            onProgress("Ошибка OTA: ${e.message}")
            Result.failure(e)
        }
    }

    private fun installViaSystem(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
