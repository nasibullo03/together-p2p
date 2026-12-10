package dev.together.p2p.permissions

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.together.p2p.MainActivity
import dev.together.p2p.crypto.KeyStoreWrapper
import dev.together.p2p.location.LocationForegroundService
import dev.together.p2p.storage.SecurePrefsStore

enum class BootRestoreOutcome {
    SKIPPED_DISABLED,
    SKIPPED_UNPAIRED_OR_PAUSED,
    STARTED_SERVICE,
    POSTED_RESUME_NOTIFICATION,
}

object BootRestoreCoordinator {
    fun restoreOnBoot(
        autostartEnabled: Boolean,
        isPaired: Boolean,
        isPaused: Boolean,
        permissions: PermissionStatus,
        startForegroundLocationService: () -> Unit,
        postResumeNotification: () -> Unit,
    ): BootRestoreOutcome {
        if (!autostartEnabled) return BootRestoreOutcome.SKIPPED_DISABLED
        if (!isPaired || isPaused) return BootRestoreOutcome.SKIPPED_UNPAIRED_OR_PAUSED
        if (!permissions.fineLocation || !permissions.backgroundLocation) {
            postResumeNotification()
            return BootRestoreOutcome.POSTED_RESUME_NOTIFICATION
        }
        return try {
            startForegroundLocationService()
            BootRestoreOutcome.STARTED_SERVICE
        } catch (_: Exception) {
            postResumeNotification()
            BootRestoreOutcome.POSTED_RESUME_NOTIFICATION
        }
    }
}

class BootRestoreWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = SecurePrefsStore(applicationContext, KeyStoreWrapper())
        val settings = prefs.loadSettings()
        val isPaired = prefs.loadPairConfig() != null
        val permissions = PermissionStateChecker.check(applicationContext)

        BootRestoreCoordinator.restoreOnBoot(
            autostartEnabled = settings.autostartEnabled,
            isPaired = isPaired,
            isPaused = settings.isInvisiblePaused,
            permissions = permissions,
            startForegroundLocationService = {
                ContextCompat.startForegroundService(
                    applicationContext,
                    LocationForegroundService.startIntent(applicationContext),
                )
            },
            postResumeNotification = { postResumeNotification(applicationContext) },
        )
        return Result.success()
    }

    private fun postResumeNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                RESUME_CHANNEL_ID,
                "Возобновление после перезагрузки",
                NotificationManager.IMPORTANCE_HIGH,
            )
        )
        val openPending = PendingIntent.getActivity(
            context,
            100,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, RESUME_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Together P2P")
            .setContentText("Нажмите, чтобы возобновить передачу геопозиции после перезагрузки")
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .build()
        nm.notify(RESUME_NOTIFICATION_ID, notif)
    }

    private companion object {
        const val RESUME_CHANNEL_ID = "together_boot_resume_channel"
        const val RESUME_NOTIFICATION_ID = 1002
    }
}
