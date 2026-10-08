package com.assist.remote

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class FloatingPairingService : Service() {

    private var windowManager: WindowManager? = null
    private var floatView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (floatView == null) {
            setupFloatingView()
        }
        return START_STICKY
    }

    private fun setupFloatingView() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 120
        }

        // Programmatically build modern dark container
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dpToPx(12)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B")) // Slate 800
                cornerRadius = dpToPx(16).toFloat()
                setStroke(dpToPx(2), Color.parseColor("#38BDF8")) // Neon sky blue border
            }
            elevation = dpToPx(8).toFloat()
        }

        // Header with drag handle and title
        val headerLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val tvTitle = TextView(this).apply {
            text = "⚡ MamaFix: Код сопряжения"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnClose = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dpToPx(6), 0, dpToPx(6), 0)
            setOnClickListener {
                stopSelf()
            }
        }

        headerLayout.addView(tvTitle)
        headerLayout.addView(btnClose)
        rootLayout.addView(headerLayout)

        // Status text
        val tvStatus = TextView(this).apply {
            text = "Ожидание открытия окна сопряжения..."
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dpToPx(4), 0, dpToPx(8))
        }
        rootLayout.addView(tvStatus)

        // Input row
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val etCode = EditText(this).apply {
            hint = "6 цифр"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = dpToPx(8).toFloat()
                setStroke(dpToPx(1), Color.parseColor("#475569"))
            }
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
            val p = LinearLayout.LayoutParams(dpToPx(110), LinearLayout.LayoutParams.WRAP_CONTENT)
            p.marginEnd = dpToPx(8)
            layoutParams = p
        }

        val btnSubmit = Button(this).apply {
            text = "Сопрячь"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0284C7"))
                cornerRadius = dpToPx(8).toFloat()
            }
            setPadding(dpToPx(12), dpToPx(6), dpToPx(12), dpToPx(6))
        }

        inputRow.addView(etCode)
        inputRow.addView(btnSubmit)
        rootLayout.addView(inputRow)

        // Drag listener on rootLayout
        rootLayout.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        windowManager?.updateViewLayout(rootLayout, params)
                        return true
                    }
                }
                return false
            }
        })

        // mDNS listener to update tvStatus with discovered port
        val mdnsListener = object : AdbMdnsManager.MdnsListener {
            override fun onPairingPortFound(port: Int) {
                tvStatus.post {
                    tvStatus.text = "⚡ Порт $port готов! Введите 6 цифр:"
                    tvStatus.setTextColor(Color.parseColor("#4ADE80")) // Green
                }
            }

            override fun onConnectPortFound(port: Int) {
                // Connect port also found
            }
        }
        AdbMdnsManager.addListener(mdnsListener)

        btnSubmit.setOnClickListener {
            val code = etCode.text.toString().trim()
            if (code.length != 6 || !code.all { it.isDigit() }) {
                Toast.makeText(this, "Введите ровно 6 цифр", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val pairPort = AdbMdnsManager.lastPairPort
            if (pairPort == null) {
                Toast.makeText(this, "Порт сопряжения еще не найден! Откройте 'Подключить с помощью кода'", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            btnSubmit.isEnabled = false
            btnSubmit.text = "..."
            tvStatus.text = "Сопряжение..."

            CoroutineScope(Dispatchers.IO).launch {
                val res = AdbManager.pair(pairPort, code)
                if (res.isSuccess) {
                    tvStatus.post {
                        tvStatus.text = "✅ Сопряжено! Подключение к ADB..."
                    }
                    delay(800)
                    val connPort = AdbMdnsManager.lastConnectPort ?: AdbManager.getSavedConnectPort()
                    if (connPort > 0) {
                        AdbManager.connect(connPort)
                    }

                    // Start service
                    val sIntent = Intent(this@FloatingPairingService, RemoteService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(sIntent)
                    } else {
                        startService(sIntent)
                    }

                    tvStatus.post {
                        tvStatus.text = "🎉 Готово! Служба активна."
                        Toast.makeText(this@FloatingPairingService, "MamaFix: Сопряжение успешно выполнено!", Toast.LENGTH_LONG).show()
                    }
                    delay(2000)
                    stopSelf()
                } else {
                    val err = res.exceptionOrNull()?.message ?: "Ошибка"
                    tvStatus.post {
                        btnSubmit.isEnabled = true
                        btnSubmit.text = "Сопрячь"
                        tvStatus.text = "❌ $err"
                        tvStatus.setTextColor(Color.parseColor("#F87171"))
                    }
                }
            }
        }

        windowManager?.addView(rootLayout, params)
        floatView = rootLayout
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (floatView != null) {
            windowManager?.removeView(floatView)
            floatView = null
        }
    }
}
