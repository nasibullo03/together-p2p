package dev.together.p2p.updater

import android.content.Context
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.tor.TorHttpProxyConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

private object NoOpAppUpdater : AppUpdater {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    override val state: StateFlow<UpdateState> = _state.asStateFlow()

    override fun isSupported(): Boolean = false

    override suspend fun checkForUpdatesIfNeeded(maxAgeMs: Long) = Unit

    override suspend fun checkForUpdates(silentIfUpToDate: Boolean) {
        _state.value = UpdateState.Idle
    }

    override suspend fun downloadAndVerify(release: GitHubReleaseInfo) = Unit

    override fun refreshInstallPermissionIfReady() = Unit

    override fun installApk(hostContext: Context, apkFile: File): Boolean = false

    override fun openInstallPermissionSettings(hostContext: Context): Boolean = false

    override fun dismissPrompt() {
        _state.value = UpdateState.Idle
    }
}

object AppUpdaterFactory {
    fun create(
        @Suppress("UNUSED_PARAMETER") context: Context,
        @Suppress("UNUSED_PARAMETER") torProxyProvider: () -> TorHttpProxyConfig?,
        @Suppress("UNUSED_PARAMETER") useTorProvider: () -> Boolean,
        @Suppress("UNUSED_PARAMETER") diagnosticLogger: DiagnosticLogger?,
    ): AppUpdater = NoOpAppUpdater
}
