package dev.together.p2p.permissions

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BootRestoreWorkerTest {

    @Test
    fun autostartDisabledDoesNothing() {
        var fgsAttempts = 0
        var notifCount = 0

        val outcome = BootRestoreCoordinator.restoreOnBoot(
            autostartEnabled = false,
            isPaired = true,
            isPaused = false,
            permissions = PermissionStatus(
                fineLocation = true,
                coarseLocation = true,
                backgroundLocation = true,
                notifications = true,
                activityRecognition = true,
                batteryOptimizationIgnored = true,
            ),
            startForegroundLocationService = { fgsAttempts++ },
            postResumeNotification = { notifCount++ },
        )

        assertEquals(BootRestoreOutcome.SKIPPED_DISABLED, outcome)
        assertEquals(0, fgsAttempts)
        assertEquals(0, notifCount)
    }

    @Test
    fun missingPermissionOrFgsDeniedPostsResumeNotification() {
        var fgsAttempts = 0
        var notifCount = 0

        val missingBg = BootRestoreCoordinator.restoreOnBoot(
            autostartEnabled = true,
            isPaired = true,
            isPaused = false,
            permissions = PermissionStatus(
                fineLocation = true,
                coarseLocation = true,
                backgroundLocation = false,
                notifications = true,
                activityRecognition = false,
                batteryOptimizationIgnored = false,
            ),
            startForegroundLocationService = { fgsAttempts++ },
            postResumeNotification = { notifCount++ },
        )
        assertEquals(BootRestoreOutcome.POSTED_RESUME_NOTIFICATION, missingBg)
        assertEquals(0, fgsAttempts)
        assertEquals(1, notifCount)

        val fgsDenied = BootRestoreCoordinator.restoreOnBoot(
            autostartEnabled = true,
            isPaired = true,
            isPaused = false,
            permissions = PermissionStatus(
                fineLocation = true,
                coarseLocation = true,
                backgroundLocation = true,
                notifications = true,
                activityRecognition = false,
                batteryOptimizationIgnored = true,
            ),
            startForegroundLocationService = {
                fgsAttempts++
                throw SecurityException("FGS start blocked from background")
            },
            postResumeNotification = { notifCount++ },
        )
        assertEquals(BootRestoreOutcome.POSTED_RESUME_NOTIFICATION, fgsDenied)
        assertEquals(1, fgsAttempts)
        assertEquals(2, notifCount)

        val ok = BootRestoreCoordinator.restoreOnBoot(
            autostartEnabled = true,
            isPaired = true,
            isPaused = false,
            permissions = PermissionStatus(
                fineLocation = true,
                coarseLocation = true,
                backgroundLocation = true,
                notifications = true,
                activityRecognition = true,
                batteryOptimizationIgnored = true,
            ),
            startForegroundLocationService = { fgsAttempts++ },
            postResumeNotification = { notifCount++ },
        )
        assertEquals(BootRestoreOutcome.STARTED_SERVICE, ok)
        assertEquals(2, fgsAttempts)
        assertEquals(2, notifCount)
    }

    @Test
    fun batteryIntentNeverUsesRestrictedRequestPermissionAction() {
        val intent = OemAutostartNavigator.batterySettingsIntent()
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, intent.action)
        assertNotEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, intent.action)

        val infinixGuide = OemAutostartNavigator.buildAutostartGuide("INFINIX")
        assertTrue(infinixGuide.candidateIntents.isNotEmpty())
        assertFalse(infinixGuide.stepsText.isBlank())
    }

    @Test
    fun realBootRestoreWorkerReturnsSuccessWhenUnpairedCleanEnvironment(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val worker = TestListenableWorkerBuilder<BootRestoreWorker>(ctx).build()
        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
    }
}
