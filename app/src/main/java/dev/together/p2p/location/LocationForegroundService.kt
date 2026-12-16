package dev.together.p2p.location

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import dev.together.p2p.MainActivity
import dev.together.p2p.R
import dev.together.p2p.TogetherApp
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class LocationForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefsStore: SecurePrefsStore
    private lateinit var peerChannelManager: PeerChannelManager
    private lateinit var locationTracker: SystemLocationTracker
    private lateinit var motionDetector: MotionDetector
    private val controller = TrackingModeController()
    private var dutyLoopJob: Job? = null
    private var startedActive = false
    private var lastSentLocation: Location? = null
    private var lastPublishedAtMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val container = TogetherApp.from(this).container
        prefsStore = container.prefsStore
        peerChannelManager = container.peerChannelManager
        peerChannelManager.onPingNowReceived = {
            locationTracker.requestFreshFix { fresh ->
                if (fresh != null) {
                    scope.launch { publishLocation(fresh) }
                }
            }
        }
        peerChannelManager.onPeerConnected = {
            scope.launch { publishCurrentOrFreshLocation() }
        }
        locationTracker = SystemLocationTracker(this) { loc ->
            val prev = lastSentLocation
            if (prev == null || prev.distanceTo(loc) >= 50f) {
                controller.onLocationMovedSignificantly()
            }
            lastSentLocation = loc
            scope.launch { publishLocation(loc) }
        }
        motionDetector = MotionDetector(this) {
            controller.onSignificantMotion()
            scope.launch {
                peerChannelManager.wakeFromDutyCycle()
                locationTracker.requestFreshFix { fresh ->
                    if (fresh != null) {
                        scope.launch { publishLocation(fresh) }
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundLocation()
        when (intent?.action) {
            ACTION_PAUSE -> {
                handlePause()
                return START_NOT_STICKY
            }
            ACTION_LIVE -> {
                ensureActiveRuntime()
                applyMode(TrackingMode.LIVE)
            }
            ACTION_BALANCED -> {
                ensureActiveRuntime()
                applyMode(TrackingMode.BALANCED_BACKGROUND)
            }
            else -> {
                val settings = prefsStore.loadSettings()
                if (settings.isInvisiblePaused) {
                    handlePause()
                    return START_NOT_STICKY
                }
                ensureActiveRuntime()
                val mode = if (settings.liveModeEnabled) TrackingMode.LIVE else TrackingMode.BALANCED_BACKGROUND
                applyMode(mode)
            }
        }
        return START_STICKY
    }

    private fun ensureActiveRuntime() {
        if (!startedActive) {
            startedActive = true
            peerChannelManager.startIfPaired()
            motionDetector.start()
            startDutyLoop()
            scope.launch { publishCurrentOrFreshLocation() }
        }
    }

    private fun startForegroundLocation() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun applyMode(mode: TrackingMode) {
        val decision = controller.setMode(mode)
        if (decision.shouldStopService) {
            handlePause()
            return
        }
        locationTracker.start(decision.locationPollIntervalMs, decision.minDistanceMeters)
        scope.launch { publishCurrentOrFreshLocation() }
    }

    private fun startDutyLoop() {
        dutyLoopJob?.cancel()
        dutyLoopJob = scope.launch {
            while (isActive) {
                delay(15_000L)
                val decision = controller.evaluate()
                locationTracker.start(decision.locationPollIntervalMs, decision.minDistanceMeters)
                if (!peerChannelManager.peerConnected.value && decision.torAwake) {
                    peerChannelManager.nudgeDialIfNeeded()
                }
                if (decision.mode == TrackingMode.LIVE &&
                    System.currentTimeMillis() - lastPublishedAtMs >= 12_000L
                ) {
                    locationTracker.requestFreshFix { fresh ->
                        if (fresh != null) {
                            scope.launch { publishLocation(fresh) }
                        }
                    }
                }
                when (decision.cycleAction) {
                    TorCycleAction.SLEEP -> peerChannelManager.sleepForDutyCycle()
                    TorCycleAction.WAKE_CHECKIN -> {
                        peerChannelManager.wakeFromDutyCycle()
                        peerChannelManager.nudgeDialIfNeeded()
                        // Wait up to 45s for Tor + peer connect + flush before returning to stationary sleep
                        var waited = 0L
                        while (isActive && waited < 45_000L) {
                            if (peerChannelManager.peerConnected.value) break
                            delay(1_500L)
                            waited += 1_500L
                        }
                        locationTracker.getBestLastKnownLocation()?.let { publishLocation(it) }
                        delay(4_000L)
                        controller.markCheckInCompleted()
                    }
                    TorCycleAction.STAY_AWAKE -> {
                        if (peerChannelManager.torManager.status.value == TorStatus.SLEEPING) {
                            peerChannelManager.wakeFromDutyCycle()
                        }
                    }
                }
            }
        }
    }

    private suspend fun publishCurrentOrFreshLocation() {
        val now = System.currentTimeMillis()
        if (lastPublishedAtMs > 0L && now - lastPublishedAtMs < 5_000L) {
            return
        }
        val cached = locationTracker.getBestLastKnownLocation()
        if (cached != null) {
            publishLocation(cached)
        }
        locationTracker.requestFreshFix { fresh ->
            if (fresh != null && (cached == null || fresh.time > cached.time)) {
                scope.launch { publishLocation(fresh) }
            }
        }
    }

    private suspend fun publishLocation(loc: Location) {
        val settings = prefsStore.loadSettings()
        if (settings.isInvisiblePaused) return
        lastSentLocation = loc
        lastPublishedAtMs = System.currentTimeMillis()
        val battery = locationTracker.readBatterySnapshot()
        val decision = controller.evaluate()
        val packet = PeerMessage.LocationPacket(
            seqId = prefsStore.nextSeqId(),
            lat = loc.latitude,
            lng = loc.longitude,
            accuracyMeters = if (loc.hasAccuracy()) loc.accuracy else 25f,
            speedMps = if (loc.hasSpeed()) loc.speed else 0f,
            bearing = if (loc.hasBearing()) loc.bearing else 0f,
            batteryPct = if (settings.shareBatteryLevel) battery.levelPct else null,
            isCharging = if (settings.shareBatteryLevel) battery.isCharging else false,
            activityState = locationTracker.inferActivityState(loc, decision.isStationary),
            timestampUtcMs = System.currentTimeMillis(),
            isPaused = false,
        )
        peerChannelManager.sendOrQueue(packet)
    }

    private fun handlePause() {
        dutyLoopJob?.cancel()
        motionDetector.stop()
        locationTracker.stop()
        startedActive = false
        scope.launch {
            val settings = prefsStore.loadSettings()
            prefsStore.saveSettings(settings.copy(isInvisiblePaused = true))
            val battery = locationTracker.readBatterySnapshot()
            val paused = controller.buildPausedLocationPacket(
                seqId = prefsStore.nextSeqId(),
                batteryPct = if (settings.shareBatteryLevel) battery.levelPct else null,
                isCharging = if (settings.shareBatteryLevel) battery.isCharging else false,
            )
            withTimeoutOrNull(4_000L) {
                peerChannelManager.sendOrQueue(paused)
            }
            peerChannelManager.sleepForDutyCycle()
            stopSelf()
        }
    }

    override fun onDestroy() {
        dutyLoopJob?.cancel()
        motionDetector.stop()
        locationTracker.stop()
        peerChannelManager.onPingNowReceived = null
        peerChannelManager.onPeerConnected = null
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
        const val CHANNEL_ID = "together_location_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "dev.together.p2p.ACTION_START_LOCATION"
        const val ACTION_PAUSE = "dev.together.p2p.ACTION_PAUSE_LOCATION"
        const val ACTION_LIVE = "dev.together.p2p.ACTION_LIVE_LOCATION"
        const val ACTION_BALANCED = "dev.together.p2p.ACTION_BALANCED_LOCATION"

        fun startIntent(context: Context): Intent =
            Intent(context, LocationForegroundService::class.java).apply { action = ACTION_START }
    }
}
