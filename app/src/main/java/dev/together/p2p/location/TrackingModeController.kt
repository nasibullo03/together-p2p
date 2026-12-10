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

class TrackingModeController(
    initialNowMs: Long = System.currentTimeMillis(),
    private val stationaryThresholdMs: Long = 5 * 60_000L,
    private val checkInIntervalMs: Long = 7 * 60_000L,
) {
    private val stateLock = Any()
    private var currentMode: TrackingMode = TrackingMode.BALANCED_BACKGROUND
    private var lastMovementUtcMs: Long = initialNowMs
    private var lastCheckInUtcMs: Long = initialNowMs

    fun setMode(mode: TrackingMode, nowUtcMs: Long = System.currentTimeMillis()): TrackingDecision = synchronized(stateLock) {
        currentMode = mode
        if (mode != TrackingMode.PAUSED) {
            lastMovementUtcMs = nowUtcMs
            lastCheckInUtcMs = nowUtcMs
        }
        return evaluate(nowUtcMs)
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
        return when (currentMode) {
            TrackingMode.PAUSED -> TrackingDecision(
                mode = TrackingMode.PAUSED,
                isStationary = true,
                torAwake = false,
                cycleAction = TorCycleAction.SLEEP,
                locationPollIntervalMs = 0L,
                minDistanceMeters = 0f,
                checkInWindowIntervalMs = checkInIntervalMs,
                shouldStopService = true,
            )
            TrackingMode.LIVE -> TrackingDecision(
                mode = TrackingMode.LIVE,
                isStationary = false,
                torAwake = true,
                cycleAction = TorCycleAction.STAY_AWAKE,
                locationPollIntervalMs = 10_000L,
                minDistanceMeters = 10f,
                checkInWindowIntervalMs = checkInIntervalMs,
                shouldStopService = false,
            )
            TrackingMode.BALANCED_BACKGROUND -> {
                val idleMs = (nowUtcMs - lastMovementUtcMs).coerceAtLeast(0L)
                val isStationary = idleMs >= stationaryThresholdMs
                if (!isStationary) {
                    TrackingDecision(
                        mode = TrackingMode.BALANCED_BACKGROUND,
                        isStationary = false,
                        torAwake = true,
                        cycleAction = TorCycleAction.STAY_AWAKE,
                        locationPollIntervalMs = 60_000L,
                        minDistanceMeters = 50f,
                        checkInWindowIntervalMs = checkInIntervalMs,
                        shouldStopService = false,
                    )
                } else {
                    val sinceCheckIn = (nowUtcMs - lastCheckInUtcMs).coerceAtLeast(0L)
                    val dueForCheckIn = sinceCheckIn >= checkInIntervalMs
                    TrackingDecision(
                        mode = TrackingMode.BALANCED_BACKGROUND,
                        isStationary = true,
                        torAwake = dueForCheckIn,
                        cycleAction = if (dueForCheckIn) TorCycleAction.WAKE_CHECKIN else TorCycleAction.SLEEP,
                        locationPollIntervalMs = 300_000L,
                        minDistanceMeters = 100f,
                        checkInWindowIntervalMs = checkInIntervalMs,
                        shouldStopService = false,
                    )
                }
            }
        }
    }

    fun buildPausedLocationPacket(
        seqId: Long,
        nowUtcMs: Long = System.currentTimeMillis(),
        batteryPct: Int?,
        isCharging: Boolean,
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
    )
}
