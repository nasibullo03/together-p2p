package dev.together.p2p.permissions

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.together.p2p.MainActivity
import dev.together.p2p.R
import dev.together.p2p.TogetherApp
import dev.together.p2p.location.LocationForegroundService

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
        if (!permissions.fineLocation && !permissions.coarseLocation || !permissions.backgroundLocation) {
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
        val prefs = TogetherApp.from(applicationContext).container.prefsStore
        val settings = prefs.loadSettings()
        val pair = prefs.loadPairConfig()
        val isPaired = pair != null && pair.sasVerified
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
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
            .setSmallIcon(R.drawable.ic_notification)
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
