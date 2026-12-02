package com.example.remotesupport

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import java.util.concurrent.Executors

class UiAutomationService : AccessibilityService() {

    companion object {
        @Volatile
        private var instance: UiAutomationService? = null

        private val screenshotExecutor = Executors.newSingleThreadExecutor()

        fun isServiceEnabled(): Boolean = instance != null

        fun canTakeScreenshot(): Boolean {
            val service = instance ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            val info = service.serviceInfo ?: return false
            return (info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
        }

        fun launchActivityFromAccessibility(intent: Intent): Boolean {
            val service = instance ?: return false
            return try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                service.startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun captureScreenBitmap(
            targetWidth: Int,
            targetHeight: Int,
            onSuccess: (Bitmap) -> Unit,
            onFailure: (Int) -> Unit
        ) {
            val service = instance
            if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                onFailure(-1)
                return
            }
            captureScreenBitmapApi30(service, targetWidth, targetHeight, onSuccess, onFailure)
        }

        @RequiresApi(Build.VERSION_CODES.R)
        private fun captureScreenBitmapApi30(
            service: UiAutomationService,
            targetWidth: Int,
            targetHeight: Int,
            onSuccess: (Bitmap) -> Unit,
            onFailure: (Int) -> Unit
        ) {
            try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hardwareBuffer = screenshot.hardwareBuffer
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                                if (hwBitmap == null) {
                                    onFailure(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                                    return
                                }
                                val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap.recycle()
                                if (softBitmap == null) {
                                    onFailure(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                                    return
                                }
                                val w = targetWidth.coerceAtLeast(2)
                                val h = targetHeight.coerceAtLeast(2)
                                val output = if (softBitmap.width != w || softBitmap.height != h) {
                                    Bitmap.createScaledBitmap(softBitmap, w, h, true).also {
                                        if (it !== softBitmap) softBitmap.recycle()
                                    }
                                } else {
                                    softBitmap
                                }
                                onSuccess(output)
                            } catch (_: Exception) {
                                onFailure(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                            } finally {
                                hardwareBuffer.close()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            onFailure(errorCode)
                        }
                    }
                )
            } catch (_: Exception) {
                onFailure(-1)
            }
        }

        fun performTap(
            x: Float,
            y: Float,
            durationMs: Long = 50L,
            callback: GestureResultCallback? = null
        ): Boolean {
            val service = instance ?: return false
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(
                path,
                0L,
                durationMs.coerceAtLeast(1L)
            )
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            return service.dispatchGesture(gesture, callback, null)
        }

        fun performSwipe(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long = 300L,
            callback: GestureResultCallback? = null
        ): Boolean {
            val service = instance ?: return false
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(
                path,
                0L,
                durationMs.coerceAtLeast(1L)
            )
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            return service.dispatchGesture(gesture, callback, null)
        }

        fun triggerGlobalAction(actionId: Int): Boolean {
            val service = instance ?: return false
            return service.performGlobalAction(actionId)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val state = MirroringService.state.value
        if (state.isRunning || state.isServiceAlive) {
            try {
                startService(Intent(this, MirroringService::class.java).apply {
                    action = MirroringService.ACTION_REFRESH_TOUCH
                })
            } catch (_: Exception) {
                // Ignore if service is not running in foreground yet
            }
        } else if (NetworkHelper.isAlwaysOnFilesEnabled(this)) {
            try {
                androidx.core.content.ContextCompat.startForegroundService(
                    this,
                    Intent(this, MirroringService::class.java).apply {
                        action = MirroringService.ACTION_START_BACKGROUND
                    }
                )
            } catch (_: Exception) {
                // Ignore background start restriction if device is locked/not ready
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }
}