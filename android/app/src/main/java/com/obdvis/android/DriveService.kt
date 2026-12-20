package com.obdvis.android

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*

internal data class DriveStatus(
    val device: String,
    val background: Boolean,
    val startedMs: Long? = null,
    val message: String = "Monitoring…",
    val storageWarning: String? = null,
)

class DriveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { NotificationHelper(this) }
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OBDvis:Drive")
            .apply { setReferenceCounted(false) }
    }
    private var observer: Job? = null
    private var renewal: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        observer?.cancel()
        val updates = (application as OBDVisApp).driveStatus
        // Even a connection that failed before service dispatch must fulfil startForegroundService.
        var previous = updates.value
        ServiceCompat.startForeground(
            this,
            NotificationHelper.STANDING_NOTIF_ID,
            notifications.driveNotification(previous ?: DriveStatus("OBD adapter", false, message = "Connecting…")),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        observer = scope.launch {
            updates.collect { status ->
                if (status == null) {
                    setRecordingAwake(false)
                    stopSelf(startId)
                    cancel()
                    return@collect
                }
                // Repost on background entry even if the last finding hasn't changed.
                if (previous != status) {
                    notifications.updateDriveNotification(status)
                }
                setRecordingAwake(status.background && status.startedMs != null)
                previous = status
            }
        }
        return START_NOT_STICKY
    }

    private fun setRecordingAwake(needed: Boolean) {
        if (!needed) {
            renewal?.cancel()
            renewal = null
            if (wakeLock.isHeld) wakeLock.release()
        } else if (renewal == null) {
            // Bound each acquisition even on long drives.
            renewal = scope.launch {
                while (isActive) {
                    wakeLock.acquire(10 * 60_000L)
                    delay(5 * 60_000L)
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        setRecordingAwake(false)
        super.onDestroy()
    }
}
