package dev.together.p2p.location

import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.PeerMessage

enum class TrackingMode {
    LIVE,
    BALANCED_BACKGROUND,
    PAUSED,
}

enum class TorCycleAction {
    STAY_AWAKE,
    WAKE_CHECKIN,
    SLEEP,
}

data class TrackingDecision(
    val mode: TrackingMode,
    val isStationary: Boolean,
    val torAwake: Boolean,
    val cycleAction: TorCycleAction,
    val locationPollIntervalMs: Long,
    val minDistanceMeters: Float,
    val checkInWindowIntervalMs: Long,
    val shouldStopService: Boolean,
)

/**
 * State machine implementing Option 1 ("Always-On Warm Tor"):
 * Tor stays continuously connected (`STAY_AWAKE`) across LIVE and BALANCED_BACKGROUND
 * modes even when stationary, while slowing down GPS polling in stationary background
 * to conserve battery. Tor disconnects (`SLEEP`) ONLY when explicitly PAUSED (Invisible).
 */
class TrackingModeController(
    initialNowMs: Long = System.currentTimeMillis(),
    private val stationaryThresholdMs: Long = DEFAULT_STATIONARY_THRESHOLD_MS,
    private val checkInIntervalMs: Long = DEFAULT_KEEPALIVE_INTERVAL_MS,
) {
    private val stateLock = Any()
    private var currentMode: TrackingMode = TrackingMode.BALANCED_BACKGROUND
    private var lastMovementUtcMs: Long = initialNowMs
    private var lastCheckInUtcMs: Long = initialNowMs

    fun setMode(mode: TrackingMode, nowUtcMs: Long = System.currentTimeMillis()): TrackingDecision =
        synchronized(stateLock) {
            currentMode = mode
            if (mode == TrackingMode.LIVE || mode == TrackingMode.BALANCED_BACKGROUND) {
                lastMovementUtcMs = nowUtcMs
                lastCheckInUtcMs = nowUtcMs
            }
            evaluateLocked(nowUtcMs)
        }

    fun onSignificantMotion(nowUtcMs: Long = System.currentTimeMillis()) = synchronized(stateLock) {
        lastMovementUtcMs = nowUtcMs
    }

    fun onLocationMovedSignificantly(nowUtcMs: Long = System.currentTimeMillis()) = synchronized(stateLock) {
        lastMovementUtcMs = nowUtcMs
    }

    fun markCheckInCompleted(nowUtcMs: Long = System.currentTimeMillis()) = synchronized(stateLock) {
        lastCheckInUtcMs = nowUtcMs
    }

    fun evaluate(nowUtcMs: Long = System.currentTimeMillis()): TrackingDecision = synchronized(stateLock) {
        evaluateLocked(nowUtcMs)
    }

    fun buildPausedLocationPacket(
        seqId: Long,
        nowUtcMs: Long = System.currentTimeMillis(),
        batteryPct: Int? = null,
        isCharging: Boolean = false,
    ): PeerMessage.LocationPacket = PeerMessage.LocationPacket(
        seqId = seqId,
        lat = 0.0,
        lng = 0.0,
        accuracyMeters = 0f,
        speedMps = 0f,
        bearing = 0f,
        batteryPct = batteryPct,
        isCharging = isCharging,
        activityState = ActivityState.STILL,
        timestampUtcMs = nowUtcMs,
        isPaused = true,
        protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
    )

    private fun evaluateLocked(nowUtcMs: Long): TrackingDecision {
        return when (currentMode) {
            TrackingMode.PAUSED -> TrackingDecision(
                mode = TrackingMode.PAUSED,
                isStationary = true,
                torAwake = false,
                cycleAction = TorCycleAction.SLEEP,
                locationPollIntervalMs = 0L,
                minDistanceMeters = 0f,
                checkInWindowIntervalMs = 0L,
                shouldStopService = true,
            )

            TrackingMode.LIVE -> TrackingDecision(
                mode = TrackingMode.LIVE,
                isStationary = false,
                torAwake = true,
                cycleAction = TorCycleAction.STAY_AWAKE,
                locationPollIntervalMs = 5_000L,
                minDistanceMeters = 5f,
                checkInWindowIntervalMs = checkInIntervalMs,
                shouldStopService = false,
            )

            TrackingMode.BALANCED_BACKGROUND -> {
                val idleMs = (nowUtcMs - lastMovementUtcMs).coerceAtLeast(0L)
                val stationary = idleMs >= stationaryThresholdMs
                TrackingDecision(
                    mode = TrackingMode.BALANCED_BACKGROUND,
                    isStationary = stationary,
                    torAwake = true,
                    cycleAction = TorCycleAction.STAY_AWAKE,
                    locationPollIntervalMs = if (stationary) 180_000L else 15_000L,
                    minDistanceMeters = if (stationary) 60f else 15f,
                    checkInWindowIntervalMs = checkInIntervalMs,
                    shouldStopService = false,
                )
            }
        }
    }

    companion object {
        const val DEFAULT_STATIONARY_THRESHOLD_MS = 5 * 60_000L
        const val DEFAULT_KEEPALIVE_INTERVAL_MS = 180_000L
    }
}
