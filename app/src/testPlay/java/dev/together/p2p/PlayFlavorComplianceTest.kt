package dev.together.p2p

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.updater.AppUpdaterFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayFlavorComplianceTest {

    @Test
    fun playFlavorExcludesSelfUpdaterImplementationAndDisablesSelfUpdates() {
        assertFalse("Play flavor must disable ENABLE_SELF_UPDATE", BuildConfig.ENABLE_SELF_UPDATE)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val updater = AppUpdaterFactory.create(
            context = ctx,
            torProxyProvider = { null },
            useTorProvider = { false },
            diagnosticLogger = null,
        )
        assertFalse("Play NoOpAppUpdater must report isSupported() = false", updater.isSupported())
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName("dev.together.p2p.updater.GitHubSelfUpdater")
        }
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName("dev.together.p2p.updater.ParallelApkDownloader")
        }
    }
}
