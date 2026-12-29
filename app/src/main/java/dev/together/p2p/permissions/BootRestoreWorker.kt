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
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticResult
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
        sdkInt: Int = 29,
        fromTaskRemoved: Boolean = false,
    ): BootRestoreOutcome {
        if (!autostartEnabled) return BootRestoreOutcome.SKIPPED_DISABLED
        if (!isPaired || isPaused) return BootRestoreOutcome.SKIPPED_UNPAIRED_OR_PAUSED
        if (!permissions.fineLocation && !permissions.coarseLocation || !permissions.backgroundLocation) {
            postResumeNotification()
            return BootRestoreOutcome.POSTED_RESUME_NOTIFICATION
        }
        // Android 15+ prohibits starting location FGS directly from BOOT_COMPLETED receivers.
        if (sdkInt >= 35 && !fromTaskRemoved) {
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
        val container = TogetherApp.from(applicationContext).container
        val prefs = container.prefsStore
        if (prefs.vaultErrorFlow.value != null) {
            container.diagnosticLogger.record(
                level = DiagnosticLevel.ERROR,
                component = DiagnosticComponent.CRYPTO,
                eventId = DiagnosticEventId.KEYSTORE_ERROR,
                operation = "BOOT_RESTORE_VAULT_UNAVAILABLE",
                result = DiagnosticResult.FAILURE,
                errorCode = "VAULT_UNAVAILABLE",
            )
            return if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
        val settings = prefs.loadSettings()
        val pair = prefs.loadPairConfig()
        val isPaired = pair != null && pair.sasVerified
        val permissions = PermissionStateChecker.check(applicationContext)

        val fromTaskRemoved = inputData.getBoolean(KEY_TASK_REMOVED, false)
        val outcome = BootRestoreCoordinator.restoreOnBoot(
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
            postResumeNotification = { postResumeNotification(applicationContext, fromTaskRemoved) },
            sdkInt = Build.VERSION.SDK_INT,
            fromTaskRemoved = fromTaskRemoved,
        )
        container.diagnosticLogger.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.WORKMANAGER,
            eventId = DiagnosticEventId.BOOT_RESTORE_EVENT,
            operation = if (fromTaskRemoved) "TASK_REMOVED_RESTORE" else "BOOT_RESTORE",
            result = DiagnosticResult.STATE,
            safeDetail = "outcome=${outcome.name}",
        )
        return Result.success()
    }

    companion object {
        const val KEY_TASK_REMOVED = "task_removed"
        private const val RESUME_CHANNEL_ID = "together_boot_resume_channel"
        private const val RESUME_NOTIFICATION_ID = 1002

        internal fun postResumeNotification(context: Context, fromTaskRemoved: Boolean) {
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
            val promptText = if (fromTaskRemoved) {
                "Нажмите, чтобы возобновить фоновую передачу геопозиции"
            } else {
                "Нажмите, чтобы возобновить передачу геопозиции после перезагрузки"
            }
            val notif = NotificationCompat.Builder(context, RESUME_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Together P2P")
                .setContentText(promptText)
                .setAutoCancel(true)
                .setContentIntent(openPending)
                .build()
            nm.notify(RESUME_NOTIFICATION_ID, notif)
        }
    }
}
