package dev.together.p2p.diagnostics

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

data class DiagnosticUiErrorEntry(
    val timestampUtcMs: Long,
    val component: DiagnosticComponent,
    val eventId: DiagnosticEventId,
    val errorCode: String?,
    val safeMessage: String,
)

data class DiagnosticUiSnapshot(
    val loggingEnabled: Boolean = true,
    val sessionId: String = "00000000",
    val appState: String = "ACTIVE",
    val torState: String = "STOPPED",
    val onionServiceState: String = "Не настроен",
    val p2pState: String = "Отключён",
    val cryptoSessionState: String = "Нет активной сессии",
    val databaseState: String = "Не инициализирована",
    val keystoreVaultState: String = "OK",
    val locationState: String = "Ожидание",
    val lastSuccessfulConnectUtcMs: Long? = null,
    val lastLocationUpdateUtcMs: Long? = null,
    val reconnectCount: Int = 0,
    val totalLogBytes: Long = 0L,
    val recentErrors: List<DiagnosticUiErrorEntry> = emptyList(),
)

class DiagnosticLogger(
    private val context: Context,
    scope: CoroutineScope,
    initialEnabled: Boolean = true,
    val store: RollingDiagnosticFileStore = RollingDiagnosticFileStore(context),
) {
    val sessionId: String = generateSessionId()

    @Volatile
    private var loggingEnabled: Boolean = initialEnabled

    private val crashHandlerInstalled = AtomicBoolean(false)

    @Volatile
    var systemStateSupplier: (() -> String)? = null

    private data class PendingWrite(
        val fileName: String,
        val line: String,
        val timestampUtcMs: Long,
        val epoch: Long,
    )

    private val queueLock = Any()
    private val writeExecutionLock = Any()
    private var clearEpoch: Long = 0L
    private val pendingWrites = ArrayDeque<PendingWrite>(256)
    private val flushWaiters = mutableListOf<CompletableDeferred<Unit>>()
    private val workerSignal = Channel<Unit>(Channel.CONFLATED)

    private val _snapshot = MutableStateFlow(
        DiagnosticUiSnapshot(
            loggingEnabled = initialEnabled,
            sessionId = sessionId,
        )
    )
    val snapshot: StateFlow<DiagnosticUiSnapshot> = _snapshot.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            hydratePersistedCrashEntries()
            refreshSizeEstimate()
            for (ignored in workerSignal) {
                drainQueueOnce()
            }
        }
    }

    private fun drainQueueOnce() {
        var didWrite = false
        while (true) {
            val next: PendingWrite?
            val waitersToNotify: List<CompletableDeferred<Unit>>
            synchronized(queueLock) {
                next = if (pendingWrites.isNotEmpty()) pendingWrites.removeFirst() else null
                waitersToNotify = if (next == null && flushWaiters.isNotEmpty()) {
                    flushWaiters.toList().also { flushWaiters.clear() }
                } else {
                    emptyList()
                }
            }
            if (next == null) {
                if (didWrite) refreshSizeEstimate()
                waitersToNotify.forEach { it.complete(Unit) }
                return
            }
            synchronized(writeExecutionLock) {
                val epochMatches = synchronized(queueLock) { next.epoch == clearEpoch }
                if (epochMatches && (loggingEnabled || next.fileName == DiagnosticLogFiles.CRASH)) {
                    runCatching { store.appendLine(next.fileName, next.line, next.timestampUtcMs) }
                    didWrite = true
                }
            }
        }
    }

    suspend fun flush(timeoutMs: Long = 1_500L) {
        val ack = CompletableDeferred<Unit>()
        var immediate = false
        synchronized(queueLock) {
            if (pendingWrites.isEmpty()) {
                immediate = true
            } else {
                flushWaiters.add(ack)
            }
        }
        if (immediate) {
            refreshSizeEstimate()
            return
        }
        workerSignal.trySend(Unit)
        withTimeoutOrNull(timeoutMs) {
            ack.await()
        }
    }

    fun setLoggingEnabled(enabled: Boolean) {
        loggingEnabled = enabled
        _snapshot.update { it.copy(loggingEnabled = enabled) }
    }

    fun isLoggingEnabled(): Boolean = loggingEnabled

    fun installUncaughtExceptionHandler() {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val safeTrace = DiagnosticPrivacyFilter.sanitizeStackTrace(throwable)
                val ev = DiagnosticEvent(
                    timestampUtcMs = System.currentTimeMillis(),
                    sessionId = sessionId,
                    level = DiagnosticLevel.CRITICAL,
                    component = DiagnosticComponent.APP,
                    eventId = DiagnosticEventId.UNCAUGHT_EXCEPTION,
                    operation = "thread:${DiagnosticPrivacyFilter.sanitizeToken(thread.name)}",
                    result = DiagnosticResult.FAILURE,
                    errorCode = throwable.javaClass.simpleName,
                    safeDetail = safeTrace,
                )
                val line = ev.formatLine()
                // Always persist sanitized crash stack traces so crashes remain inspectable across restarts.
                synchronized(writeExecutionLock) {
                    store.appendLine(DiagnosticLogFiles.CRASH, line, ev.timestampUtcMs)
                    if (loggingEnabled) {
                        store.appendLine(DiagnosticLogFiles.DIAGNOSTICS, line, ev.timestampUtcMs)
                    }
                }
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    fun record(
        level: DiagnosticLevel,
        component: DiagnosticComponent,
        eventId: DiagnosticEventId,
        operation: String,
        result: DiagnosticResult,
        errorCode: String? = null,
        durationMs: Long? = null,
        safeDetail: String? = null,
    ) {
        val now = System.currentTimeMillis()
        val ev = DiagnosticEvent(
            timestampUtcMs = now,
            sessionId = sessionId,
            level = level,
            component = component,
            eventId = eventId,
            operation = operation,
            result = result,
            errorCode = errorCode,
            durationMs = durationMs,
            safeDetail = safeDetail,
        )
        updateUiSnapshotFromEvent(ev)
        val shouldPersist = loggingEnabled || eventId == DiagnosticEventId.UNCAUGHT_EXCEPTION
        if (!shouldPersist) return
        val line = ev.formatLine()
        val secondaryErrorLine = (level == DiagnosticLevel.ERROR || level == DiagnosticLevel.CRITICAL) &&
            loggingEnabled &&
            ev.categoryFileName() != DiagnosticLogFiles.DIAGNOSTICS
        synchronized(queueLock) {
            fun enqueue(fileName: String) {
                if (pendingWrites.size >= MAX_PENDING_WRITES) {
                    pendingWrites.removeFirst()
                }
                pendingWrites.addLast(PendingWrite(fileName, line, now, clearEpoch))
            }
            enqueue(ev.categoryFileName())
            if (secondaryErrorLine) {
                enqueue(DiagnosticLogFiles.DIAGNOSTICS)
            }
        }
        workerSignal.trySend(Unit)
    }

    fun updateStates(
        appState: String? = null,
        torState: String? = null,
        onionServiceState: String? = null,
        p2pState: String? = null,
        cryptoSessionState: String? = null,
        databaseState: String? = null,
        keystoreVaultState: String? = null,
        locationState: String? = null,
    ) {
        _snapshot.update { cur ->
            cur.copy(
                appState = appState ?: cur.appState,
                torState = torState ?: cur.torState,
                onionServiceState = onionServiceState ?: cur.onionServiceState,
                p2pState = p2pState ?: cur.p2pState,
                cryptoSessionState = cryptoSessionState ?: cur.cryptoSessionState,
                databaseState = databaseState ?: cur.databaseState,
                keystoreVaultState = keystoreVaultState ?: cur.keystoreVaultState,
                locationState = locationState ?: cur.locationState,
            )
        }
    }

    fun clearLogs() {
        synchronized(writeExecutionLock) {
            synchronized(queueLock) {
                clearEpoch += 1L
                pendingWrites.clear()
                flushWaiters.forEach { it.complete(Unit) }
                flushWaiters.clear()
            }
            store.clearAll()
        }
        _snapshot.update {
            it.copy(
                recentErrors = emptyList(),
                totalLogBytes = 0L,
                reconnectCount = 0,
                lastSuccessfulConnectUtcMs = null,
                lastLocationUpdateUtcMs = null,
            )
        }
    }

    fun refreshSystemSnapshotFile(): String = buildSanitizedSystemSnapshotText(persistIfEnabled = true)

    fun buildSanitizedSystemSnapshotText(persistIfEnabled: Boolean = loggingEnabled): String {
        val body = buildString {
            appendLine("=== TOGETHER P2P SYSTEM STATE (SANITIZED) ===")
            appendLine("GeneratedAtUTC=${Instant.now()}")
            appendLine("SessionId=$sessionId")
            val s = _snapshot.value
            appendLine("AppState=${s.appState}")
            appendLine("TorState=${s.torState}")
            appendLine("OnionServiceState=${s.onionServiceState}")
            appendLine("P2PState=${s.p2pState}")
            appendLine("CryptoSessionState=${s.cryptoSessionState}")
            appendLine("DatabaseState=${s.databaseState}")
            appendLine("KeystoreVaultState=${s.keystoreVaultState}")
            appendLine("LocationState=${s.locationState}")
            appendLine("ReconnectCount=${s.reconnectCount}")
            appendLine("LastSuccessfulConnectUtcMs=${s.lastSuccessfulConnectUtcMs ?: "none"}")
            appendLine("LastLocationUpdateUtcMs=${s.lastLocationUpdateUtcMs ?: "none"}")
            systemStateSupplier?.invoke()?.let { extra ->
                extra.lines().forEach { extraLine ->
                    if (extraLine.isNotBlank()) {
                        appendLine(DiagnosticPrivacyFilter.sanitizeText(extraLine).replace('\r', ' ').replace('\n', ' '))
                    }
                }
            }
        }
        val clean = DiagnosticPrivacyFilter.detectPotentialLeaks(body).let { leaks ->
            if (leaks.isEmpty()) body else DiagnosticPrivacyFilter.sanitizeText(body)
        }
        if (persistIfEnabled && loggingEnabled) {
            synchronized(writeExecutionLock) {
                store.writeOverwrite(DiagnosticLogFiles.SYSTEM_STATE, clean)
            }
            refreshSizeEstimate()
        }
        return clean
    }

    private fun updateUiSnapshotFromEvent(ev: DiagnosticEvent) {
        val safeMsg = DiagnosticPrivacyFilter.sanitizeText(ev.safeDetail.orEmpty()).ifBlank { ev.operation }
        _snapshot.update { cur ->
            val nextErrors = if (ev.level == DiagnosticLevel.ERROR || ev.level == DiagnosticLevel.CRITICAL) {
                (listOf(
                    DiagnosticUiErrorEntry(
                        timestampUtcMs = ev.timestampUtcMs,
                        component = ev.component,
                        eventId = ev.eventId,
                        errorCode = ev.errorCode,
                        safeMessage = safeMsg.take(1200),
                    )
                ) + cur.recentErrors).take(50)
            } else {
                cur.recentErrors
            }
            val nextReconnects = if (ev.eventId == DiagnosticEventId.P2P_RECONNECT_SCHEDULED) {
                cur.reconnectCount + 1
            } else {
                cur.reconnectCount
            }
            val nextLastConn = if (ev.eventId == DiagnosticEventId.P2P_CONNECTION_ESTABLISHED && ev.result == DiagnosticResult.SUCCESS) {
                ev.timestampUtcMs
            } else {
                cur.lastSuccessfulConnectUtcMs
            }
            val nextLastLoc = if (ev.eventId == DiagnosticEventId.LOCATION_FIX_UPDATED && ev.result == DiagnosticResult.SUCCESS) {
                ev.timestampUtcMs
            } else {
                cur.lastLocationUpdateUtcMs
            }
            cur.copy(
                recentErrors = nextErrors,
                reconnectCount = nextReconnects,
                lastSuccessfulConnectUtcMs = nextLastConn,
                lastLocationUpdateUtcMs = nextLastLoc,
            )
        }
    }

    private fun hydratePersistedCrashEntries() {
        val rawCrash = runCatching { store.readFileSafely(DiagnosticLogFiles.CRASH) }.getOrNull().orEmpty()
        if (rawCrash.isBlank()) return
        val restored = rawCrash.lines()
            .asReversed()
            .asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull(::parsePersistedErrorLine)
            .take(MAX_UI_ERRORS)
            .toList()
        if (restored.isNotEmpty()) {
            _snapshot.update { cur ->
                val merged = (cur.recentErrors + restored)
                    .distinctBy { "${it.timestampUtcMs}|${it.eventId}|${it.errorCode}|${it.safeMessage}" }
                    .sortedByDescending { it.timestampUtcMs }
                    .take(MAX_UI_ERRORS)
                cur.copy(recentErrors = merged)
            }
        }
    }

    private fun refreshSizeEstimate() {
        _snapshot.update { it.copy(totalLogBytes = store.totalSizeBytes()) }
    }

    private companion object {
        const val MAX_UI_ERRORS = 50
        const val MAX_PENDING_WRITES = 512

        fun generateSessionId(): String {
            val b = ByteArray(4)
            SecureRandom().nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }

        fun parsePersistedErrorLine(line: String): DiagnosticUiErrorEntry? = runCatching {
            val parts = line.split(" | ")
            if (parts.size < 5) return null
            val tsMs = Instant.parse(parts[0].trim()).toEpochMilli()
            var component = DiagnosticComponent.APP
            var eventId = DiagnosticEventId.UNCAUGHT_EXCEPTION
            var operation = "CRASH"
            var errorCode: String? = null
            var detail: String? = null
            for (part in parts.drop(1)) {
                when {
                    part.startsWith("COMPONENT=") ->
                        component = runCatching { DiagnosticComponent.valueOf(part.removePrefix("COMPONENT=").trim()) }
                            .getOrDefault(DiagnosticComponent.APP)
                    part.startsWith("EVENT=") ->
                        eventId = runCatching { DiagnosticEventId.valueOf(part.removePrefix("EVENT=").trim()) }
                            .getOrDefault(DiagnosticEventId.UNCAUGHT_EXCEPTION)
                    part.startsWith("OP=") -> operation = part.removePrefix("OP=").trim()
                    part.startsWith("ERROR_CODE=") -> errorCode = part.removePrefix("ERROR_CODE=").trim()
                    part.startsWith("DETAIL=") -> {
                        detail = line.substringAfter(" | DETAIL=", "").trim()
                        break
                    }
                }
            }
            val safeMsg = DiagnosticPrivacyFilter.sanitizeText(detail.orEmpty()).ifBlank { operation }.take(1200)
            DiagnosticUiErrorEntry(
                timestampUtcMs = tsMs,
                component = component,
                eventId = eventId,
                errorCode = errorCode,
                safeMessage = safeMsg,
            )
        }.getOrNull()
    }
}
