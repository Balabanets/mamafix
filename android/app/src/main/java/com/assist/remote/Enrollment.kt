package com.assist.remote

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Подключение устройства по одноразовому коду. В приложении нет общего токена:
 * сервер выдаёт каждому устройству свой ключ, и его можно отозвать в панели.
 */
object Enrollment {
    private const val KEY_DEVICE_KEY = "device_key"
    private const val LEGACY_TOKEN = "auth_token"

    private val client = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun prefs(context: Context) =
        context.getSharedPreferences(RemoteService.PREFS_NAME, Context.MODE_PRIVATE)

    fun deviceKey(context: Context): String? =
        prefs(context).getString(KEY_DEVICE_KEY, null)?.takeIf { it.isNotBlank() }

    /** Удаляет общий токен, который сохраняли версии до 3.0. */
    fun dropLegacyToken(context: Context) {
        val prefs = prefs(context)
        if (prefs.contains(LEGACY_TOKEN)) prefs.edit().remove(LEGACY_TOKEN).apply()
    }

    /** Адрес сервера всегда с шифрованием: ключ не должен уходить открытым текстом. */
    fun httpBase(context: Context): String {
        val raw = prefs(context).getString(RemoteService.KEY_SERVER_URL, null)?.trim()
        val host = (if (raw.isNullOrBlank()) RemoteService.DEFAULT_SERVER_URL else raw)
            .substringAfter("://")
            .substringBefore("/")
            .substringBefore("?")
        return "https://$host"
    }

    fun authorize(context: Context, builder: Request.Builder): Request.Builder {
        val key = deviceKey(context) ?: return builder
        return builder
            .header("Authorization", "Bearer $key")
            .header("X-Device-Id", RemoteService.getDeviceId(context))
    }

    suspend fun enroll(context: Context, rawCode: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val code = rawCode.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }
            if (code.length != 10) {
                return@withContext Result.failure(Exception("В коде должно быть 10 символов"))
            }
            val body = JSONObject().apply {
                put("code", code)
                put("id", RemoteService.getDeviceId(context))
                put("name", RemoteService.getDeviceName(context))
                put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("os", "Android")
            }.toString().toRequestBody("application/json".toMediaType())

            val request = Request.Builder().url("${httpBase(context)}/api/enroll").post(body).build()
            client.newCall(request).execute().use { response ->
                val json = try {
                    JSONObject(response.body?.string().orEmpty())
                } catch (_: Exception) {
                    JSONObject()
                }
                val key = json.optString("deviceKey")
                if (!response.isSuccessful || key.isBlank()) {
                    val message = json.optString("error").ifBlank { "Сервер ответил: ${response.code}" }
                    return@withContext Result.failure(Exception(message))
                }
                prefs(context).edit().putString(KEY_DEVICE_KEY, key).apply()
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(Exception("Нет связи с сервером. Проверьте интернет и повторите."))
        }
    }
}
