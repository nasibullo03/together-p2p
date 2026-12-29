package dev.together.p2p.diagnostics

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

enum class DiagnosticLevel {
    INFO,
    WARN,
    ERROR,
    CRITICAL,
}

enum class DiagnosticComponent {
    APP,
    TOR,
    NETWORK,
    CRYPTO,
    STORAGE,
    LOCATION,
    WORKMANAGER,
    PERMISSIONS,
}

enum class DiagnosticResult {
    SUCCESS,
    FAILURE,
    TIMEOUT,
    SKIPPED,
    STATE,
}

enum class DiagnosticEventId {
    APP_STARTED,
    APP_TERMINATED,
    ANDROID_LIFECYCLE_CHANGED,
    TOR_STATE_CHANGED,
    TOR_START_INITIATED,
    TOR_BOOTSTRAP_COMPLETED,
    TOR_ERROR_OCCURRED,
    ONION_SERVICE_CONFIGURED,
    P2P_STATE_CHANGED,
    P2P_DIAL_ATTEMPTED,
    P2P_CONNECTION_ESTABLISHED,
    P2P_CONNECTION_LOST,
    P2P_RECONNECT_SCHEDULED,
    NETWORK_INTERFACE_CHANGED,
    NETWORK_TRANSPORT_SWITCHED,
    NETWORK_IO_ERROR,
    CRYPTO_SESSION_STATE_CHANGED,
    CRYPTO_AUTH_SUCCEEDED,
    CRYPTO_AUTH_FAILED,
    CRYPTO_AEAD_ERROR,
    CRYPTO_INTEGRITY_ERROR,
    DATABASE_STATE_CHANGED,
    SQLCIPHER_ERROR,
    KEYSTORE_ERROR,
    PERMISSION_STATE_CHANGED,
    LOCATION_STATE_CHANGED,
    LOCATION_FIX_UPDATED,
    LOCATION_PROVIDER_ERROR,
    FOREGROUND_SERVICE_ERROR,
    WORKMANAGER_EVENT,
    BOOT_RESTORE_EVENT,
    UNCAUGHT_EXCEPTION,
}

data class DiagnosticEvent(
    val timestampUtcMs: Long,
    val sessionId: String,
    val level: DiagnosticLevel,
    val component: DiagnosticComponent,
    val eventId: DiagnosticEventId,
    val operation: String,
    val result: DiagnosticResult,
    val errorCode: String? = null,
    val durationMs: Long? = null,
    val safeDetail: String? = null,
) {
    fun formatLine(): String {
        val ts = ISO_UTC.format(Instant.ofEpochMilli(timestampUtcMs))
        val sb = StringBuilder()
        sb.append(ts)
            .append(" | SESSION=").append(sessionId)
            .append(" | LEVEL=").append(level.name)
            .append(" | COMPONENT=").append(component.name)
            .append(" | EVENT=").append(eventId.name)
            .append(" | OP=").append(DiagnosticPrivacyFilter.sanitizeToken(operation))
            .append(" | RESULT=").append(result.name)
        if (!errorCode.isNullOrBlank()) {
            sb.append(" | ERROR_CODE=").append(DiagnosticPrivacyFilter.sanitizeToken(errorCode))
        }
        if (durationMs != null && durationMs >= 0L) {
            sb.append(" | DURATION_MS=").append(durationMs)
        }
        if (!safeDetail.isNullOrBlank()) {
            val maxLen = if (eventId == DiagnosticEventId.UNCAUGHT_EXCEPTION) 1200 else 240
            val singleLineDetail = DiagnosticPrivacyFilter.sanitizeText(safeDetail)
                .replace('\r', ' ')
                .replace('\n', ' ')
                .take(maxLen)
            sb.append(" | DETAIL=").append(singleLineDetail)
        }
        return sb.toString()
    }

    fun categoryFileName(): String = when (eventId) {
        DiagnosticEventId.UNCAUGHT_EXCEPTION -> DiagnosticLogFiles.CRASH
        DiagnosticEventId.TOR_STATE_CHANGED,
        DiagnosticEventId.TOR_START_INITIATED,
        DiagnosticEventId.TOR_BOOTSTRAP_COMPLETED,
        DiagnosticEventId.TOR_ERROR_OCCURRED,
        DiagnosticEventId.ONION_SERVICE_CONFIGURED -> DiagnosticLogFiles.TOR
        DiagnosticEventId.P2P_STATE_CHANGED,
        DiagnosticEventId.P2P_DIAL_ATTEMPTED,
        DiagnosticEventId.P2P_CONNECTION_ESTABLISHED,
        DiagnosticEventId.P2P_CONNECTION_LOST,
        DiagnosticEventId.P2P_RECONNECT_SCHEDULED,
        DiagnosticEventId.NETWORK_INTERFACE_CHANGED,
        DiagnosticEventId.NETWORK_TRANSPORT_SWITCHED,
        DiagnosticEventId.NETWORK_IO_ERROR,
        DiagnosticEventId.CRYPTO_SESSION_STATE_CHANGED,
        DiagnosticEventId.CRYPTO_AUTH_SUCCEEDED,
        DiagnosticEventId.CRYPTO_AUTH_FAILED,
        DiagnosticEventId.CRYPTO_AEAD_ERROR,
        DiagnosticEventId.CRYPTO_INTEGRITY_ERROR -> DiagnosticLogFiles.NETWORK
        DiagnosticEventId.LOCATION_STATE_CHANGED,
        DiagnosticEventId.LOCATION_FIX_UPDATED,
        DiagnosticEventId.LOCATION_PROVIDER_ERROR,
        DiagnosticEventId.FOREGROUND_SERVICE_ERROR -> DiagnosticLogFiles.LOCATION
        else -> DiagnosticLogFiles.DIAGNOSTICS
    }

    companion object {
        private val ISO_UTC: DateTimeFormatter =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneOffset.UTC)
    }
}

object DiagnosticLogFiles {
    const val DIAGNOSTICS = "diagnostics.log"
    const val CRASH = "crash.log"
    const val TOR = "tor.log"
    const val NETWORK = "network.log"
    const val LOCATION = "location_diagnostics.log"
    const val SYSTEM_STATE = "system_state.log"

    val ALL_EXPORT_NAMES = listOf(
        DIAGNOSTICS,
        CRASH,
        TOR,
        NETWORK,
        LOCATION,
        SYSTEM_STATE,
    )
}
