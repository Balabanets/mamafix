package com.assist.remote

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput

object PairingNotificationHelper {
    const val CHANNEL_ID = "mamafix_adb_pairing"
    const val NOTIFICATION_ID = 4001
    const val KEY_PAIR_CODE = "key_pair_code"

    const val ACTION_PAIR_INPUT = "com.assist.remote.ACTION_PAIR_INPUT"
    const val ACTION_OPEN_SETTINGS = "com.assist.remote.ACTION_OPEN_SETTINGS"
    const val ACTION_CANCEL_PAIRING = "com.assist.remote.ACTION_CANCEL_PAIRING"

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MamaFix Сопряжение",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Уведомления для ввода кода сопряжения ADB"
                enableVibration(true)
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    fun showPairingNotification(context: Context, pairPort: Int? = null) {
        createNotificationChannel(context)

        val replyLabel = "6 цифр (напр. 123456)"
        val remoteInput = RemoteInput.Builder(KEY_PAIR_CODE)
            .setLabel(replyLabel)
            .build()

        val pairIntent = Intent(context, PairingReceiver::class.java).apply {
            action = ACTION_PAIR_INPUT
        }
        val pairPendingIntent = PendingIntent.getBroadcast(
            context,
            1,
            pairIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )

        val settingsIntent = Intent(context, PairingReceiver::class.java).apply {
            action = ACTION_OPEN_SETTINGS
        }
        val settingsPendingIntent = PendingIntent.getBroadcast(
            context,
            2,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(context, PairingReceiver::class.java).apply {
            action = ACTION_CANCEL_PAIRING
        }
        val cancelPendingIntent = PendingIntent.getBroadcast(
            context,
            3,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Ввести код",
            pairPendingIntent
        ).addRemoteInput(remoteInput).build()

        val contentText = if (pairPort != null) {
            "⚡ Порт $pairPort обнаружен! Введите 6 цифр кода в поле ниже:"
        } else {
            "Откройте 'Подключить с помощью кода' и введите 6 цифр:"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("MamaFix: Сопряжение ADB")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "$contentText\n(Шторку можно открыть поверх окна настроек без его закрытия)"
            ))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .addAction(replyAction)
            .addAction(android.R.drawable.ic_menu_preferences, "Настройки", settingsPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Отмена", cancelPendingIntent)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    fun showPairingStatus(context: Context, title: String, text: String, isOngoing: Boolean = false) {
        createNotificationChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(isOngoing)
            .setAutoCancel(!isOngoing)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    fun cancelNotification(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(NOTIFICATION_ID)
    }
}
