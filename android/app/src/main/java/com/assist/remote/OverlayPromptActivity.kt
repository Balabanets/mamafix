package com.assist.remote

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle

class OverlayPromptActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        AlertDialog.Builder(this)
            .setTitle("Запрос удаленной помощи")
            .setMessage("Разрешить подключение для настройки устройства?")
            .setCancelable(false)
            .setPositiveButton("Да") { _, _ ->
                RemoteService.instance?.reportPromptStatus(true)
                finish()
            }
            .setNegativeButton("Нет") { _, _ ->
                RemoteService.instance?.reportPromptStatus(false)
                finish()
            }
            .show()
    }
}
