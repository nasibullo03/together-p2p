package dev.together.p2p.updater

import android.content.Context
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.tor.TorHttpProxyConfig

object AppUpdaterFactory {
    fun create(
        context: Context,
        torProxyProvider: () -> TorHttpProxyConfig?,
        useTorProvider: () -> Boolean,
        diagnosticLogger: DiagnosticLogger?,
    ): AppUpdater = GitHubSelfUpdater(
        context = context,
        torProxyProvider = torProxyProvider,
        useTorProvider = useTorProvider,
        diagnosticLogger = diagnosticLogger,
    )
}
