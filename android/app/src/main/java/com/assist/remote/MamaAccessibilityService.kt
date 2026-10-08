package com.assist.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

class MamaAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "MamaAccessibility"
        @Volatile
        var instance: MamaAccessibilityService? = null
        val isRunning: Boolean get() = instance != null

        // Notification / state listener for UI updates
        var onServiceStateChanged: ((Boolean) -> Unit)? = null
    }

    private val executor = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "MamaAccessibilityService connected and ready!")
        onServiceStateChanged?.invoke(true)

        if (!RemoteService.isRunning) {
            val serviceIntent = android.content.Intent(this, RemoteService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Listening for system dialogs if needed
    }

    override fun onInterrupt() {
        Log.w(TAG, "MamaAccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) {
            instance = null
        }
        onServiceStateChanged?.invoke(false)
        Log.i(TAG, "MamaAccessibilityService destroyed")
    }

    /**
     * Silent native screenshot without MediaProjection prompts (Android 11+ / API 30+)
     */
    fun takeScreen(onResult: (String?, String?) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: ScreenshotResult) {
                        executor.execute {
                            try {
                                val hardwareBuffer = screenshotResult.hardwareBuffer
                                val colorSpace = screenshotResult.colorSpace
                                val bitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                                if (bitmap != null) {
                                    val softwareBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    hardwareBuffer.close()
                                    bitmap.recycle()

                                    val outputStream = ByteArrayOutputStream()
                                    softwareBitmap.compress(Bitmap.CompressFormat.JPEG, 70, outputStream)
                                    val bytes = outputStream.toByteArray()
                                    softwareBitmap.recycle()

                                    val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                                    onResult(base64, null)
                                } else {
                                    hardwareBuffer.close()
                                    onResult(null, "Не удалось создать Bitmap из hardwareBuffer")
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Error compressing screenshot: ${e.message}", e)
                                onResult(null, "Ошибка сжатия: ${e.message}")
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(TAG, "takeScreenshot failed with code $errorCode")
                        onResult(null, "takeScreenshot failed, code: $errorCode")
                    }
                })
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot exception: ${e.message}", e)
                onResult(null, e.message)
            }
        } else {
            onResult(null, "Снятие скриншота через Accessibility поддерживается на Android 11+ (API 30+)")
        }
    }

    /**
     * Simulate tap at relative (0.0..1.0) or absolute coordinates
     */
    fun tap(x: Float, y: Float, callback: ((Boolean) -> Unit)? = null) {
        val dm = resources.displayMetrics
        val absX = if (x <= 1.0f) x * dm.widthPixels else x
        val absY = if (y <= 1.0f) y * dm.heightPixels else y

        val path = Path().apply { moveTo(absX, absY) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Tap completed at ($absX, $absY)")
                callback?.invoke(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Tap cancelled at ($absX, $absY)")
                callback?.invoke(false)
            }
        }, null)
    }

    /**
     * Simulate swipe between two points
     */
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long = 300, callback: ((Boolean) -> Unit)? = null) {
        val dm = resources.displayMetrics
        val startX = if (x1 <= 1.0f) x1 * dm.widthPixels else x1
        val startY = if (y1 <= 1.0f) y1 * dm.heightPixels else y1
        val endX = if (x2 <= 1.0f) x2 * dm.widthPixels else x2
        val endY = if (y2 <= 1.0f) y2 * dm.heightPixels else y2

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gestureDuration = duration.coerceIn(50, 1000)
        val stroke = GestureDescription.StrokeDescription(path, 0, gestureDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Swipe completed: ($startX,$startY) -> ($endX,$endY)")
                callback?.invoke(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Swipe cancelled")
                callback?.invoke(false)
            }
        }, null)
    }

    /**
     * Simulate hardware / system keys
     */
    fun pressKey(key: String): Boolean {
        return when (key.lowercase()) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recent", "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications", "notif" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings", "settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "power", "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            } else false
            else -> false
        }
    }

    /**
     * Type text into currently focused input field
     */
    fun typeText(text: String): Boolean {
        try {
            val root = rootInActiveWindow ?: return false
            val focusNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focusNode != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val success = focusNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (success) return true
            }

            // Fallback via clipboard
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("MamaFix", text))
            if (focusNode != null) {
                return focusNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error typing text: ${e.message}")
        }
        return false
    }

    /**
     * Automatically find and confirm ADB dialogs ("Allow", "Pair", "Разрешить", "Сопряжение")
     */
    fun autoConfirmAdbDialog(): Boolean {
        try {
            val root = rootInActiveWindow ?: return false

            // Check "Always allow" checkbox if present
            findAndCheckAlwaysAllowBox(root)

            // Look for positive button text
            val targetKeywords = listOf(
                "разрешить", "подтвердить", "сопряжение", "сопрячь", 
                "allow", "pair", "ok", "да", "подключить"
            )

            for (kw in targetKeywords) {
                val nodes = root.findAccessibilityNodeInfosByText(kw)
                for (node in nodes) {
                    if (node.isClickable) {
                        Log.i(TAG, "Found clickable node with text '${node.text}', clicking...")
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        return true
                    }
                    val parent = node.parent
                    if (parent != null && parent.isClickable) {
                        Log.i(TAG, "Found clickable parent node with text '${node.text}', clicking...")
                        parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        return true
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "autoConfirmAdbDialog error: ${e.message}")
        }
        return false
    }

    private fun findAndCheckAlwaysAllowBox(node: AccessibilityNodeInfo) {
        if (node.isCheckable && !node.isChecked) {
            val text = (node.text ?: "").toString().lowercase()
            if (text.contains("всегда") || text.contains("always")) {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findAndCheckAlwaysAllowBox(child)
        }
    }
}
