package com.assist.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PairingReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "PairingReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d(TAG, "onReceive action: $action")

        when (action) {
            PairingNotificationHelper.ACTION_PAIR_INPUT -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val code = results?.getCharSequence(PairingNotificationHelper.KEY_PAIR_CODE)?.toString()?.trim() ?: ""

                if (code.length != 6 || !code.all { it.isDigit() }) {
                    PairingNotificationHelper.showPairingStatus(
                        context,
                        "❌ Ошибка",
                        "Код должен состоять из 6 цифр (получено: '$code')"
                    )
                    return
                }

                PairingNotificationHelper.showPairingStatus(
                    context,
                    "MamaFix: Сопряжение...",
                    "Выполняется сопряжение с кодом $code...",
                    isOngoing = true
                )

                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        AdbManager.init(context)

                        // Wait a little if pair port is not resolved yet
                        var pairPort = AdbMdnsManager.lastPairPort
                        var attempts = 0
                        while (pairPort == null && attempts < 10) {
                            delay(300)
                            pairPort = AdbMdnsManager.lastPairPort
                            attempts++
                        }

                        if (pairPort == null) {
                            PairingNotificationHelper.showPairingStatus(
                                context,
                                "❌ Порт не найден",
                                "Порт сопряжения не обнаружен. Убедитесь, что окно сопряжения открыто в настройках!"
                            )
                            return@launch
                        }

                        Log.d(TAG, "Pairing with port $pairPort, code $code")
                        val pairRes = AdbManager.pair(pairPort, code)

                        if (pairRes.isSuccess) {
                            PairingNotificationHelper.showPairingStatus(
                                context,
                                "✅ Сопряжено!",
                                "Подключение к ADB...",
                                isOngoing = true
                            )

                            // Try connecting to connect port
                            delay(800)
                            var connPort = AdbMdnsManager.lastConnectPort ?: AdbManager.getSavedConnectPort()
                            var cAttempts = 0
                            while (connPort <= 0 && cAttempts < 10) {
                                delay(300)
                                connPort = AdbMdnsManager.lastConnectPort ?: AdbManager.getSavedConnectPort()
                                cAttempts++
                            }

                            if (connPort > 0) {
                                val connRes = AdbManager.connect(connPort)
                                if (connRes.isSuccess) {
                                    // Start RemoteService
                                    val serviceIntent = Intent(context, RemoteService::class.java)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        context.startForegroundService(serviceIntent)
                                    } else {
                                        context.startService(serviceIntent)
                                    }

                                    PairingNotificationHelper.showPairingStatus(
                                        context,
                                        "🎉 MamaFix готов!",
                                        "ADB подключен! Служба удаленной помощи активна."
                                    )
                                    delay(4000)
                                    PairingNotificationHelper.cancelNotification(context)
                                    return@launch
                                }
                            }

                            PairingNotificationHelper.showPairingStatus(
                                context,
                                "✅ Сопряжение успешно!",
                                "Запустите службу из приложения MamaFix."
                            )
                        } else {
                            val err = pairRes.exceptionOrNull()?.message ?: "Неверный код или таймаут"
                            PairingNotificationHelper.showPairingStatus(
                                context,
                                "❌ Ошибка сопряжения",
                                "Ошибка: $err. Повторите попытку."
                            )
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Pairing exception: ${e.message}", e)
                        PairingNotificationHelper.showPairingStatus(
                            context,
                            "❌ Исключение",
                            "${e.message}"
                        )
                    }
                }
            }

            PairingNotificationHelper.ACTION_OPEN_SETTINGS -> {
                openWirelessSettings(context)
            }

            PairingNotificationHelper.ACTION_CANCEL_PAIRING -> {
                PairingNotificationHelper.cancelNotification(context)
            }
        }
    }

    private fun openWirelessSettings(context: Context) {
        val intent = Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(fallback)
            } catch (e: Exception) {
                Log.e(TAG, "Cannot open settings: ${e.message}")
            }
        }
    }
}
