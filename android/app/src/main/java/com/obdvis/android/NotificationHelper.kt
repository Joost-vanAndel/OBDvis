package com.obdvis.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.obdvis.android.domain.health.DiagnosticFinding

class NotificationHelper(context: Context) {
    private val ctx = context.applicationContext
    private val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var notifId = 0

    companion object {
        const val CHANNEL_ID = "obdvis_health"
        const val CHANNEL_ID_STANDING = "obdvis_standing"
        const val STANDING_NOTIF_ID = Int.MAX_VALUE
        private const val DEMO_NOTIF_ID = Int.MAX_VALUE - 1
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val alertChannel = NotificationChannel(
                CHANNEL_ID,
                "Vehicle Health Alerts",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = "Background vehicle health check alerts" }
            manager.createNotificationChannel(alertChannel)

            val standingChannel = NotificationChannel(
                CHANNEL_ID_STANDING,
                "Connection Status",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shown while OBDvis is connected"
                setShowBadge(false)
            }
            manager.createNotificationChannel(standingChannel)
        }
    }

    internal fun driveNotification(status: DriveStatus): android.app.Notification {
        val launchIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            ctx, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(ctx, CHANNEL_ID_STANDING)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(if (status.startedMs == null) "Connecting to ${status.device}" else "Connected to ${status.device}")
            .setContentText(status.storageWarning?.let { "$it · ${status.message}" } ?: status.message)
            .apply { status.startedMs?.let { setWhen(it).setUsesChronometer(true) } }
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .build()
    }

    internal fun updateDriveNotification(status: DriveStatus) {
        manager.notify(STANDING_NOTIF_ID, driveNotification(status))
    }

    internal fun showDemoNotification(startedMs: Long) {
        val status = DriveStatus("Demo Mode", background = true, startedMs = startedMs, message = "Simulating sensor data")
        manager.notify(DEMO_NOTIF_ID, driveNotification(status))
    }

    internal fun cancelDemoNotification() = manager.cancel(DEMO_NOTIF_ID)

    fun notifyFindings(findings: List<DiagnosticFinding>) {
        if (findings.isEmpty()) return
        val worst = findings.maxByOrNull { it.severity.ordinal } ?: return
        val body = if (findings.size > 1) "${findings.size} findings detected" else worst.description

        val launchIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            ctx, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(worst.title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(++notifId, notification)
    }
}
