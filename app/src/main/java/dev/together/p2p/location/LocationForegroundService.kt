package dev.together.p2p.location

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dev.together.p2p.MainActivity
import dev.together.p2p.R
import dev.together.p2p.TogetherApp
import dev.together.p2p.permissions.BootRestoreWorker
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.MovementHistoryRecorder
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorTransportManager
import dev.together.p2p.tor.WakeScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Foreground location and Tor keepalive service (Option 1: Always-On Warm Tor).
 * Shares `SharedLocationEngine` with UI, persists offline movement points before
 * dispatching over Tor, and disconnects Tor only when the user enables Invisible Pause.
 */
class LocationForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var prefsStore: SecurePrefsStore
    private lateinit var peerChannelManager: PeerChannelManager
    private lateinit var torManager: TorTransportManager
    private lateinit var locationEngine: SharedLocationEngine
    private lateinit var historyRecorder: MovementHistoryRecorder
    private lateinit var wakeScheduler: WakeScheduler
    private lateinit var motionDetector: MotionDetector

    private val controller = TrackingModeController()
    private var dutyLoopJob: Job? = null
    private var pauseJob: Job? = null
    private var removeLocationListener: (() -> Unit)? = null
    private var startedActive = false

    @Volatile
    private var anchorLat: Double? = null

    @Volatile
    private var anchorLng: Double? = null

    @Volatile
    private var lastPublishedAtMs = 0L

    @Volatile
    private var lastAppliedIntervalMs = -1L

    @Volatile
    private var lastAppliedDistanceM = -1f

    override fun onCreate() {
        super.onCreate()
        val container = TogetherApp.from(this).container
        prefsStore = container.prefsStore
        peerChannelManager = container.peerChannelManager
        torManager = container.torManager
        locationEngine = container.locationEngine
        historyRecorder = container.movementHistoryRecorder()
        wakeScheduler = container.wakeScheduler

        peerChannelManager.onPingNowReceived = {
            scope.launch {
                val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                val wl = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TogetherP2P:PingNow")?.apply {
                    setReferenceCounted(false)
                    runCatching { acquire(12_000L) }
                }
                locationEngine.requestFreshFix(notifyListeners = false) { fresh ->
                    scope.launch {
                        try {
                            publishSmoothedFix(fresh, force = true)
                        } finally {
                            if (wl?.isHeld == true) runCatching { wl.release() }
                        }
                    }
                }
            }
        }

        removeLocationListener = locationEngine.addFixListener { smoothed ->
            scope.launch {
                val movedFar = checkAndUpdateAnchor(smoothed.lat, smoothed.lng)
                if (movedFar) {
                    controller.onLocationMovedSignificantly(System.currentTimeMillis())
                }
                publishSmoothedFix(smoothed, force = movedFar)
            }
        }

        motionDetector = MotionDetector(this) {
            controller.onSignificantMotion(System.currentTimeMillis())
            applyCurrentPollProfile()
            locationEngine.requestFreshFix(notifyListeners = false) { fresh ->
                scope.launch { publishSmoothedFix(fresh, force = true) }
            }
        }

        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_PAUSE -> {
                if (!startedActive && !startForegroundLocation()) {
                    return START_NOT_STICKY
                }
                handlePause()
                return START_NOT_STICKY
            }
            ACTION_RESTORE_PROFILE -> {
                lastAppliedIntervalMs = -1L
                lastAppliedDistanceM = -1f
                if (startedActive) {
                    applyCurrentPollProfile()
                    return START_STICKY
                }
            }
            ACTION_LIVE -> {
                if (!ensureActiveRuntime()) return START_NOT_STICKY
                applyMode(TrackingMode.LIVE)
            }
            ACTION_BALANCED -> {
                if (!ensureActiveRuntime()) return START_NOT_STICKY
                applyMode(TrackingMode.BALANCED_BACKGROUND)
            }
            else -> {
                val settings = prefsStore.loadSettings()
                val pair = prefsStore.loadPairConfig()
                if (settings.isInvisiblePaused || pair == null || !pair.sasVerified) {
                    if (!startedActive && !startForegroundLocation()) {
                        return START_NOT_STICKY
                    }
                    handlePause()
                    return START_NOT_STICKY
                }
                if (!ensureActiveRuntime()) return START_NOT_STICKY
                applyMode(if (settings.liveModeEnabled) TrackingMode.LIVE else TrackingMode.BALANCED_BACKGROUND)
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val settings = prefsStore.loadSettings()
        val pair = prefsStore.loadPairConfig()
        if (settings.autostartEnabled && !settings.isInvisiblePaused && pair != null && pair.sasVerified) {
            wakeScheduler.scheduleKeepalive(60_000L)
            runCatching {
                WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                    "together_task_removed_restore",
                    ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<BootRestoreWorker>().build(),
                )
            }
        }
    }

    private fun ensureActiveRuntime(): Boolean {
        pauseJob?.cancel()
        pauseJob = null
        if (!startedActive) {
            if (!startForegroundLocation()) {
                return false
            }
            motionDetector.start()
            peerChannelManager.startIfPaired()
            startedActive = true
        }
        scope.launch {
            torManager.wakeNetwork()
            peerChannelManager.wakeFromDutyCycle()
        }
        wakeScheduler.scheduleKeepalive()
        if (dutyLoopJob?.isActive != true) {
            startDutyLoop()
        }
        return true
    }

    private fun startForegroundLocation(): Boolean =
        runCatching {
            startForeground(NOTIFICATION_ID, buildNotification())
            true
        }.getOrElse { err ->
            Log.e(TAG, "Unable to enter foreground", err)
            stopSelf()
            false
        }

    private fun applyMode(mode: TrackingMode) {
        val decision = controller.setMode(mode, System.currentTimeMillis())
        if (decision.shouldStopService) {
            handlePause()
            return
        }
        scope.launch {
            torManager.wakeNetwork()
            peerChannelManager.wakeFromDutyCycle()
        }
        applyPollProfile(decision.locationPollIntervalMs, decision.minDistanceMeters)
        scope.launch {
            publishCurrentOrFreshFix()
        }
    }

    private fun applyCurrentPollProfile() {
        val decision = controller.evaluate(System.currentTimeMillis())
        if (!decision.shouldStopService) {
            applyPollProfile(decision.locationPollIntervalMs, decision.minDistanceMeters)
        }
    }

    private fun applyPollProfile(intervalMs: Long, minDistanceM: Float) {
        if (intervalMs <= 0L) return
        if (lastAppliedIntervalMs == intervalMs && lastAppliedDistanceM == minDistanceM) return
        lastAppliedIntervalMs = intervalMs
        lastAppliedDistanceM = minDistanceM
        locationEngine.ensureStarted(intervalMs, minDistanceM)
    }

    private fun startDutyLoop() {
        dutyLoopJob?.cancel()
        dutyLoopJob = scope.launch {
            var lastPruneAtMs = 0L
            while (isActive) {
                delay(20_000L)
                val settings = prefsStore.loadSettings()
                if (settings.isInvisiblePaused || prefsStore.loadPairConfig() == null) {
                    handlePause()
                    break
                }
                val now = System.currentTimeMillis()
                val decision = controller.evaluate(now)
                if (decision.shouldStopService) {
                    handlePause()
                    break
                }

                // Warm Always-On Tor: keep network alive without resetting connected circuits
                torManager.forceWakeActiveSignal()
                val torSt = torManager.status.value
                if (torSt == dev.together.p2p.tor.TorStatus.SLEEPING ||
                    torSt == dev.together.p2p.tor.TorStatus.STOPPED ||
                    torSt == dev.together.p2p.tor.TorStatus.ERROR
                ) {
                    torManager.wakeNetwork()
                }
                applyPollProfile(decision.locationPollIntervalMs, decision.minDistanceMeters)

                if (now - lastPublishedAtMs >= decision.locationPollIntervalMs.coerceAtLeast(30_000L)) {
                    locationEngine.requestFreshFix(notifyListeners = false) { fresh ->
                        scope.launch { publishSmoothedFix(fresh, force = true) }
                    }
                    val fallback = locationEngine.latestFix.value ?: locationEngine.seedFromLastKnownIfEmpty()
                    if (fallback != null && now - lastPublishedAtMs >= 180_000L) {
                        publishSmoothedFix(fallback, force = false)
                    }
                }

                if (now - lastPruneAtMs >= PRUNE_INTERVAL_MS) {
                    lastPruneAtMs = now
                    historyRecorder.pruneExpired(settings.historyRetentionHours, now)
                }
            }
        }
    }

    private suspend fun publishCurrentOrFreshFix() {
        val existing = locationEngine.latestFix.value ?: locationEngine.seedFromLastKnownIfEmpty()
        if (existing != null) {
            publishSmoothedFix(existing, force = true)
        }
        locationEngine.requestFreshFix(notifyListeners = false) { fresh ->
            scope.launch { publishSmoothedFix(fresh, force = true) }
        }
    }

    private suspend fun publishSmoothedFix(fix: SmoothedFix, force: Boolean) {
        val settings = prefsStore.loadSettings()
        if (settings.isInvisiblePaused) return
        val now = System.currentTimeMillis()
        if (!force && (now - lastPublishedAtMs) < MIN_PUBLISH_GAP_MS) {
            return
        }
        lastPublishedAtMs = now

        val seqId = prefsStore.nextSeqId()
        historyRecorder.recordSelfPoint(
            lat = fix.lat,
            lng = fix.lng,
            accuracyMeters = fix.accuracyMeters,
            speedMps = fix.speedMps,
            bearingDeg = fix.bearingDeg,
            activityState = fix.activityState,
            timestampUtcMs = fix.timestampUtcMs,
            seqId = seqId,
            isPaused = false,
            enabled = settings.movementHistoryEnabled,
            shareWithPartner = settings.historyShareWithPartner,
        )

        val battery = locationEngine.readBatterySnapshot()
        val pkt = PeerMessage.LocationPacket(
            seqId = seqId,
            lat = fix.lat,
            lng = fix.lng,
            accuracyMeters = fix.accuracyMeters,
            speedMps = fix.speedMps,
            bearing = fix.bearingDeg,
            batteryPct = if (settings.shareBatteryLevel) battery.levelPct else null,
            isCharging = settings.shareBatteryLevel && battery.isCharging,
            activityState = fix.activityState,
            timestampUtcMs = fix.timestampUtcMs,
            isPaused = false,
            protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
        )
        peerChannelManager.sendOrQueue(pkt)
    }

    private fun checkAndUpdateAnchor(lat: Double, lng: Double): Boolean {
        val prevLat = anchorLat
        val prevLng = anchorLng
        if (prevLat == null || prevLng == null) {
            anchorLat = lat
            anchorLng = lng
            return true
        }
        val moved = GeoMath.distanceMeters(prevLat, prevLng, lat, lng)
        if (moved >= SIGNIFICANT_ANCHOR_MOVE_METERS) {
            anchorLat = lat
            anchorLng = lng
            return true
        }
        return false
    }

    private fun handlePause() {
        dutyLoopJob?.cancel()
        motionDetector.stop()
        locationEngine.stopTracking()
        wakeScheduler.cancel()
        lastAppliedIntervalMs = -1L
        lastAppliedDistanceM = -1f
        startedActive = false

        val pausedSettings = prefsStore.loadSettings().copy(isInvisiblePaused = true, liveModeEnabled = false)
        prefsStore.saveSettings(pausedSettings)
        val seqId = prefsStore.nextSeqId()
        val battery = locationEngine.readBatterySnapshot()
        val pausedPkt = controller.buildPausedLocationPacket(
            seqId = seqId,
            nowUtcMs = System.currentTimeMillis(),
            batteryPct = if (pausedSettings.shareBatteryLevel) battery.levelPct else null,
            isCharging = pausedSettings.shareBatteryLevel && battery.isCharging,
        )
        pauseJob?.cancel()
        pauseJob = scope.launch {
            try {
                historyRecorder.recordSelfPoint(
                    lat = 0.0,
                    lng = 0.0,
                    accuracyMeters = 0f,
                    speedMps = 0f,
                    bearingDeg = 0f,
                    activityState = dev.together.p2p.protocol.ActivityState.STILL,
                    timestampUtcMs = System.currentTimeMillis(),
                    seqId = seqId,
                    isPaused = true,
                    enabled = pausedSettings.movementHistoryEnabled,
                    shareWithPartner = pausedSettings.historyShareWithPartner,
                )
                withTimeoutOrNull(4_000L) {
                    peerChannelManager.sendOrQueue(pausedPkt)
                    peerChannelManager.flushOutboxNow()
                    delay(800L)
                }
            } finally {
                if (isActive && !startedActive) {
                    peerChannelManager.sleepForDutyCycle()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        dutyLoopJob?.cancel()
        removeLocationListener?.invoke()
        removeLocationListener = null
        motionDetector.stop()
        locationEngine.stopTracking()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, LocationForegroundService::class.java).apply { action = ACTION_PAUSE },
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Together P2P")
            .setContentText("Передача геолокации партнёру активна · Tor E2EE")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Пауза", pauseIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Передача геолокации",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Индикатор фоновой передачи геопозиции по зашифрованному Tor-каналу"
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "LocationFgService"
        private const val MIN_PUBLISH_GAP_MS = 4_500L
        private const val SIGNIFICANT_ANCHOR_MOVE_METERS = 25.0
        private const val PRUNE_INTERVAL_MS = 3_600_000L

        const val CHANNEL_ID = "together_location_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "dev.together.p2p.ACTION_START_LOCATION"
        const val ACTION_PAUSE = "dev.together.p2p.ACTION_PAUSE_LOCATION"
        const val ACTION_LIVE = "dev.together.p2p.ACTION_LIVE_LOCATION"
        const val ACTION_BALANCED = "dev.together.p2p.ACTION_BALANCED_LOCATION"
        const val ACTION_RESTORE_PROFILE = "dev.together.p2p.ACTION_RESTORE_PROFILE"

        fun startIntent(context: Context): Intent =
            Intent(context, LocationForegroundService::class.java).apply { action = ACTION_START }
    }
}
