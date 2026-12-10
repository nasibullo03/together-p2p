package dev.together.p2p.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.together.p2p.crypto.KeyStoreWrapper
import dev.together.p2p.location.LocationForegroundService
import dev.together.p2p.location.SystemLocationTracker
import dev.together.p2p.permissions.OemAutostartNavigator
import dev.together.p2p.permissions.PermissionStateChecker
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.AvatarProcessor
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorTransportManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val prefsStore = SecurePrefsStore(application, KeyStoreWrapper())
    private val database = AppDatabase.createEncrypted(application, prefsStore.getOrCreateDbPassphrase())
    private val outboxRepository = OutboxRepository(database.outboxDao())
    private val torManager = TorTransportManager(application, viewModelScope)
    private val channelManager = PeerChannelManager(
        context = application,
        scope = viewModelScope,
        prefsStore = prefsStore,
        outboxRepository = outboxRepository,
        partnerDao = database.partnerDao(),
        torManager = torManager,
    )
    private val locationTracker = SystemLocationTracker(application) { loc ->
        coordinator.updateSelfLocation(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else 20f)
    }

    val coordinator = AppStateCoordinator(prefsStore, outboxRepository, database.partnerDao())
    val state: StateFlow<AppUiState> = coordinator.state

    init {
        coordinator.ensureIdentityKeys()
        refreshPermissions()

        viewModelScope.launch {
            database.partnerDao().observePartnerState().collect { partner ->
                coordinator.updatePartnerState(partner)
            }
        }

        viewModelScope.launch {
            combine(
                torManager.status,
                torManager.socksPort,
                channelManager.peerConnected,
                channelManager.sessionFingerprint,
                channelManager.sessionCreatedAtMs,
            ) { st, sp, conn, fp, ts ->
                coordinator.updateChannelTelemetry(st, sp, conn, fp, ts)
            }.collect {}
        }

        if (prefsStore.loadPairConfig()?.sasVerified == true) {
            startPeerAndTrackingIfReady()
        }
    }

    fun refreshPermissions() {
        val status = PermissionStateChecker.check(getApplication())
        coordinator.updatePermissions(status)
        if (status.fineLocation || status.coarseLocation) {
            locationTracker.getBestLastKnownLocation()?.let { loc ->
                coordinator.updateSelfLocation(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else 20f)
            }
        }
    }

    fun startPeerAndTrackingIfReady() {
        val ctx = getApplication<Application>()
        val status = PermissionStateChecker.check(ctx)
        coordinator.updatePermissions(status)
        if (!coordinator.state.value.settings.appSettings.isInvisiblePaused &&
            (status.fineLocation || status.coarseLocation)
        ) {
            runCatching {
                ContextCompat.startForegroundService(ctx, LocationForegroundService.startIntent(ctx))
            }
            locationTracker.start(15_000L, 10f)
        }
        channelManager.startIfPaired()
    }

    fun handleAvatarPicked(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@launch
            val processed = AvatarProcessor.processToWebpCleanExif(raw)
            val dest = File(ctx.filesDir, "self_avatar.webp")
            dest.writeBytes(processed.bytes)
            coordinator.saveProfile(
                name = coordinator.state.value.profile.displayName,
                avatarSha256 = processed.sha256Hex,
                avatarPath = dest.absolutePath,
            )
            sendProfileToPartner(processed.bytes, processed.sha256Hex)
        }
    }

    fun saveDisplayNameAndSync(name: String) {
        coordinator.saveProfile(name, null, null)
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val file = File(ctx.filesDir, "self_avatar.webp")
            val avatarBytes = if (file.exists()) file.readBytes() else ByteArray(0)
            sendProfileToPartner(avatarBytes, coordinator.state.value.profile.avatarSha256)
        }
    }

    private suspend fun sendProfileToPartner(avatarBytes: ByteArray, sha256: String?) {
        val name = coordinator.state.value.profile.displayName
        val chunkSize = 16_384
        if (avatarBytes.isEmpty()) {
            channelManager.sendOrQueue(
                PeerMessage.ProfilePacket(
                    seqId = prefsStore.nextSeqId(),
                    displayName = name,
                    avatarSha256 = sha256,
                    chunkIndex = 0,
                    totalChunks = 1,
                    avatarChunk = ByteArray(0),
                )
            )
            return
        }
        val total = (avatarBytes.size + chunkSize - 1) / chunkSize
        for (i in 0 until total) {
            val start = i * chunkSize
            val end = minOf(start + chunkSize, avatarBytes.size)
            channelManager.sendOrQueue(
                PeerMessage.ProfilePacket(
                    seqId = prefsStore.nextSeqId(),
                    displayName = name,
                    avatarSha256 = sha256,
                    chunkIndex = i,
                    totalChunks = total,
                    avatarChunk = avatarBytes.copyOfRange(start, end),
                )
            )
        }
    }

    fun pingPartner() {
        viewModelScope.launch {
            coordinator.onPingPartnerClicked(
                isPeerConnected = coordinator.state.value.peerConnected,
                sendNow = { channelManager.sendOrQueue(it) },
            )
        }
    }

    fun toggleInvisiblePause() {
        val currentlyPaused = coordinator.state.value.settings.appSettings.isInvisiblePaused
        val nextPaused = !currentlyPaused
        coordinator.updateAppSettings { it.copy(isInvisiblePaused = nextPaused) }
        val ctx = getApplication<Application>()
        if (nextPaused) {
            ctx.startService(
                android.content.Intent(ctx, LocationForegroundService::class.java).apply {
                    action = LocationForegroundService.ACTION_PAUSE
                }
            )
            locationTracker.stop()
        } else {
            startPeerAndTrackingIfReady()
        }
    }

    fun toggleLiveMode() {
        val nextLive = !coordinator.state.value.settings.appSettings.liveModeEnabled
        coordinator.updateAppSettings { it.copy(liveModeEnabled = nextLive) }
        val ctx = getApplication<Application>()
        if (nextLive && !coordinator.state.value.settings.appSettings.isInvisiblePaused) {
            runCatching {
                ContextCompat.startForegroundService(
                    ctx,
                    android.content.Intent(ctx, LocationForegroundService::class.java).apply {
                        action = LocationForegroundService.ACTION_LIVE
                    }
                )
            }
        }
    }

    fun rotateTorExitForMaps() {
        viewModelScope.launch {
            torManager.rotateExitCircuit()
            coordinator.updateTorTileBlockedBanner(null)
        }
    }

    fun openOemBatteryAndAutostart(context: Context) {
        OemAutostartNavigator.launchBestSettingsScreen(context)
    }

    fun handleIncomingPairingUri(rawUri: String?) {
        if (rawUri.isNullOrBlank()) return
        if (rawUri.startsWith("tg2p://pair")) {
            coordinator.importPartnerCode(rawUri)
            if (coordinator.state.value.destination == AppDestination.MAIN_MAP) {
                coordinator.navigate(AppDestination.PAIRING)
            }
        }
    }

    fun wipeAllData() {
        viewModelScope.launch {
            channelManager.stopAll()
            locationTracker.stop()
            getApplication<Application>().stopService(LocationForegroundService.startIntent(getApplication()))
            withContext(Dispatchers.IO) {
                coordinator.wipeAll(database)
            }
            coordinator.ensureIdentityKeys()
        }
    }

    override fun onCleared() {
        locationTracker.stop()
        channelManager.stopAll()
        database.close()
        super.onCleared()
    }
}
