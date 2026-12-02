package com.example.remotesupport

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        if (!NetworkHelper.isAlwaysOnFilesEnabled(appContext)) return

        try {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, MirroringService::class.java).apply {
                    this.action = MirroringService.ACTION_START_BACKGROUND
                }
            )
        } catch (_: Exception) {
            // On Android 14+ if FGS start from BOOT_COMPLETED is blocked, UiAutomationService or app launch starts it
        }
    }
}
