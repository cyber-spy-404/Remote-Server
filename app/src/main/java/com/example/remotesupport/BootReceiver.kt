package com.example.remotesupport

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val RECOVERY_CHANNEL_ID = "remote_support_recovery"
        private const val RECOVERY_NOTIFICATION_ID = 1002
    }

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
            // Android 15/16+ may defer background FGS start after BOOT_COMPLETED; post 1-tap restore notification
            postBootRecoveryNotification(appContext)
        }
    }

    private fun postBootRecoveryNotification(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            RECOVERY_CHANNEL_ID,
            "Remote Support Startup",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Prompt to re-arm Remote Support after device restart"
        }
        manager.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            context,
            RECOVERY_NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, RECOVERY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_remote)
            .setContentTitle("Remote Support • Tap to Resume Background Access")
            .setContentText("Device restarted. Open once to re-arm Files, Camera & Mic.")
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()

        manager.notify(RECOVERY_NOTIFICATION_ID, notification)
    }
}
