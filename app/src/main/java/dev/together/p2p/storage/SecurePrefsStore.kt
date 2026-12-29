package dev.together.p2p.storage

import android.content.Context
import dev.together.p2p.crypto.ClientAuthKeyPair
import dev.together.p2p.crypto.IdentityKeys
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.diagnostics.DiagnosticResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.SecureRandom
import java.util.Base64

@Serializable
data class PairConfig(
    val partnerIdentityX25519Pub: ByteArray,
    val partnerIdentityEd25519Pub: ByteArray,
    val partnerClientAuthX25519Pub: ByteArray,
    val partnerOnionAddress: String,
    val pairRootSecret: ByteArray,
    val roleTag: String,
    val sasVerified: Boolean,
) {
    fun zeroize() {
        partnerIdentityX25519Pub.fill(0)
        partnerIdentityEd25519Pub.fill(0)
        partnerClientAuthX25519Pub.fill(0)
        pairRootSecret.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PairConfig) return false
        return partnerIdentityX25519Pub.contentEquals(other.partnerIdentityX25519Pub) &&
            partnerIdentityEd25519Pub.contentEquals(other.partnerIdentityEd25519Pub) &&
            partnerClientAuthX25519Pub.contentEquals(other.partnerClientAuthX25519Pub) &&
            partnerOnionAddress == other.partnerOnionAddress &&
            pairRootSecret.contentEquals(other.pairRootSecret) &&
            roleTag == other.roleTag &&
            sasVerified == other.sasVerified
    }

    override fun hashCode(): Int {
        var result = partnerIdentityX25519Pub.contentHashCode()
        result = 31 * result + partnerIdentityEd25519Pub.contentHashCode()
        result = 31 * result + partnerClientAuthX25519Pub.contentHashCode()
        result = 31 * result + partnerOnionAddress.hashCode()
        result = 31 * result + pairRootSecret.contentHashCode()
        result = 31 * result + roleTag.hashCode()
        result = 31 * result + sasVerified.hashCode()
        return result
    }
}

@Serializable
data class SelfProfile(
    val displayName: String = "",
    val avatarSha256: String? = null,
    val avatarPath: String? = null,
)

@Serializable
enum class StoredMapProvider {
    MAPLIBRE_OPENFREEMAP_LIGHT,
    MAPLIBRE_OPENFREEMAP_DARK,
    MAPLIBRE_SATELLITE,
    MAPLIBRE_CUSTOM,
    GOOGLE_MAPS,
}

@Serializable
enum class StoredBridgeMode {
    AUTO,
    DIRECT_ONLY,
    SNOWFLAKE,
    CUSTOM_OBFS4,
}

@Serializable
data class AppSettings(
    val disclosureAccepted: Boolean = false,
    val mapProvider: StoredMapProvider = StoredMapProvider.MAPLIBRE_OPENFREEMAP_LIGHT,
    val tilesOverTor: Boolean = true,
    val customMapStyleUrl: String = "",
    val bridgeMode: StoredBridgeMode = StoredBridgeMode.AUTO,
    val customBridgeLines: String = "",
    val onionRotationEnabled: Boolean = false,
    val shareBatteryLevel: Boolean = true,
    val liveModeEnabled: Boolean = false,
    val isInvisiblePaused: Boolean = false,
    val invisibleUntilUtcMs: Long = 0L,
    val autostartEnabled: Boolean = false,
    val oemAutostartReviewed: Boolean = false,
    val appLockEnabled: Boolean = false,
    val screenCaptureProtected: Boolean = true,
    val updatesOverTor: Boolean = true,
    val diagnosticModeEnabled: Boolean = true,
    val autoCheckUpdates: Boolean = true,
    val placeArrivalNotificationsEnabled: Boolean = true,
    val placeDepartureNotificationsEnabled: Boolean = true,
    val lowBatteryAlertEnabled: Boolean = true,
    val movementHistoryEnabled: Boolean = true,
    val historyRetentionHours: Int = 168,
    val historyShareWithPartner: Boolean = true,
    val themeMode: String = "SYSTEM",
    val relationshipStartEpochDay: Long? = null,
    val selfMoodEmoji: String = "",
    val selfMoodText: String = "",
    val selfMoodUpdatedAtUtcMs: Long = 0L,
    val selfMoodExpiresAtUtcMs: Long = 0L,
    val partnerSupportsV3: Boolean = false,
    val pulseSoundEnabled: Boolean = true,
    val quietHoursEnabled: Boolean = false,
    val quietHoursStartHour: Int = 23,
    val quietHoursEndHour: Int = 8,
    val suppressAlertsInForeground: Boolean = true,
)

@Serializable
private data class StoredIdentityPayload(
    val edSeedB64: String,
    val edPubB64: String,
    val xPrivB64: String,
    val xPubB64: String,
    val caPrivB64: String,
    val caPubB64: String,
)

@Serializable
private data class SecureVaultState(
    val identity: StoredIdentityPayload? = null,
    val pairConfig: PairConfig? = null,
    val profile: SelfProfile = SelfProfile(),
    val settings: AppSettings = AppSettings(),
    val dbPassphraseB64: String? = null,
    val pendingSelfNonceB64: String? = null,
    val nextSeqId: Long = 1L,
)

class SecurePrefsStore(
    private val context: Context,
    private val masterCipher: MasterCipher,
    private val fileName: String = "together_secure_vault.enc",
    private val diagnosticLogger: DiagnosticLogger? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val vaultFile: File get() = File(context.filesDir, fileName)
    private var cachedVault: SecureVaultState? = null
    private var vaultLoadFailed: Boolean = false
    private val _settingsFlow by lazy { MutableStateFlow(loadSettings()) }
    val settingsFlow: StateFlow<AppSettings> get() = _settingsFlow.asStateFlow()
    private val _vaultErrorFlow = MutableStateFlow<String?>(null)
    val vaultErrorFlow: StateFlow<String?> = _vaultErrorFlow.asStateFlow()

    val isVaultLoadFailed: Boolean
        get() = synchronized(lock) { vaultLoadFailed }

    fun retryLoadVault(): Boolean = synchronized(lock) {
        cachedVault = null
        readVault()
        if (!vaultLoadFailed) {
            _vaultErrorFlow.value = null
            _settingsFlow.value = cachedVault?.settings ?: AppSettings()
            return true
        }
        false
    }

    private fun readVault(): SecureVaultState = synchronized(lock) {
        cachedVault?.let { return it }
        if (!vaultFile.exists()) {
            vaultLoadFailed = false
            _vaultErrorFlow.value = null
            diagnosticLogger?.updateStates(keystoreVaultState = "KEYSTORE_NEW")
            return SecureVaultState().also { cachedVault = it }
        }
        return runCatching {
            val encrypted = vaultFile.readBytes()
            val plain = masterCipher.decrypt(encrypted)
            try {
                json.decodeFromString<SecureVaultState>(plain.toString(Charsets.UTF_8))
            } finally {
                plain.fill(0)
            }
        }.onSuccess { loaded ->
            vaultLoadFailed = false
            _vaultErrorFlow.value = null
            diagnosticLogger?.updateStates(keystoreVaultState = "KEYSTORE_OK")
            cachedVault = loaded
        }.getOrElse { err ->
            // Fail closed in-memory so transient AndroidKeyStore IPC outages never clobber valid encrypted keys on disk.
            vaultLoadFailed = true
            _vaultErrorFlow.value =
                "Не удалось расшифровать защищённое хранилище Android Keystore (${err.javaClass.simpleName}). " +
                    "Существующие ключи на диске сохранены без перезаписи."
            diagnosticLogger?.updateStates(keystoreVaultState = "KEYSTORE_ERROR")
            diagnosticLogger?.record(
                level = DiagnosticLevel.ERROR,
                component = DiagnosticComponent.STORAGE,
                eventId = DiagnosticEventId.KEYSTORE_ERROR,
                operation = "READ_VAULT",
                result = DiagnosticResult.FAILURE,
                errorCode = DiagnosticPrivacyFilter.sanitizeToken(err.javaClass.simpleName),
            )
            SecureVaultState()
        }
    }

    private fun writeVault(state: SecureVaultState): Boolean = synchronized(lock) {
        if (vaultLoadFailed && vaultFile.exists()) {
            return false
        }
        val raw = json.encodeToString(state).toByteArray(Charsets.UTF_8)
        val encrypted = try {
            masterCipher.encrypt(raw)
        } catch (err: Throwable) {
            raw.fill(0)
            _vaultErrorFlow.value = "Ошибка записи в Android Keystore (${err.javaClass.simpleName})."
            diagnosticLogger?.updateStates(keystoreVaultState = "KEYSTORE_ERROR")
            diagnosticLogger?.record(
                level = DiagnosticLevel.ERROR,
                component = DiagnosticComponent.STORAGE,
                eventId = DiagnosticEventId.KEYSTORE_ERROR,
                operation = "WRITE_VAULT",
                result = DiagnosticResult.FAILURE,
                errorCode = DiagnosticPrivacyFilter.sanitizeToken(err.javaClass.simpleName),
            )
            throw err
        }
        raw.fill(0)
        val tmp = File(context.filesDir, "$fileName.tmp")
        if (tmp.exists()) tmp.delete()
        tmp.createNewFile()
        dev.together.p2p.tor.TorFilePermissions.restrictOwnerOnly(tmp, isDir = false)
        tmp.writeBytes(encrypted)
        dev.together.p2p.tor.TorFilePermissions.restrictOwnerOnly(tmp, isDir = false)
        if (!tmp.renameTo(vaultFile)) {
            if (!vaultFile.exists()) vaultFile.createNewFile()
            dev.together.p2p.tor.TorFilePermissions.restrictOwnerOnly(vaultFile, isDir = false)
            vaultFile.writeBytes(encrypted)
            tmp.delete()
        }
        dev.together.p2p.tor.TorFilePermissions.restrictOwnerOnly(vaultFile, isDir = false)
        encrypted.fill(0)
        vaultLoadFailed = false
        _vaultErrorFlow.value = null
        diagnosticLogger?.updateStates(keystoreVaultState = "KEYSTORE_OK")
        cachedVault = state
        return true
    }

    fun saveIdentityKeys(identity: IdentityKeys, clientAuth: ClientAuthKeyPair) = synchronized(lock) {
        val enc = Base64.getEncoder()
        val payload = StoredIdentityPayload(
            edSeedB64 = enc.encodeToString(identity.ed25519PrivateSeed),
            edPubB64 = enc.encodeToString(identity.ed25519Public),
            xPrivB64 = enc.encodeToString(identity.x25519Private),
            xPubB64 = enc.encodeToString(identity.x25519Public),
            caPrivB64 = enc.encodeToString(clientAuth.privateKey),
            caPubB64 = enc.encodeToString(clientAuth.publicKey),
        )
        writeVault(readVault().copy(identity = payload))
    }

    fun loadIdentityKeys(): Pair<IdentityKeys, ClientAuthKeyPair>? {
        val id = readVault().identity ?: return null
        val dec = Base64.getDecoder()
        return IdentityKeys(
            ed25519PrivateSeed = dec.decode(id.edSeedB64),
            ed25519Public = dec.decode(id.edPubB64),
            x25519Private = dec.decode(id.xPrivB64),
            x25519Public = dec.decode(id.xPubB64),
        ) to ClientAuthKeyPair(
            privateKey = dec.decode(id.caPrivB64),
            publicKey = dec.decode(id.caPubB64),
        )
    }

    fun savePairConfig(config: PairConfig): Boolean = synchronized(lock) {
        writeVault(readVault().copy(pairConfig = config))
    }

    fun loadPairConfig(): PairConfig? = readVault().pairConfig?.let {
        it.copy(
            partnerIdentityX25519Pub = it.partnerIdentityX25519Pub.copyOf(),
            partnerIdentityEd25519Pub = it.partnerIdentityEd25519Pub.copyOf(),
            partnerClientAuthX25519Pub = it.partnerClientAuthX25519Pub.copyOf(),
            pairRootSecret = it.pairRootSecret.copyOf(),
        )
    }

    fun saveIdentityKeysSafely(identity: IdentityKeys, clientAuth: ClientAuthKeyPair): Boolean = synchronized(lock) {
        readVault()
        if (vaultLoadFailed && vaultFile.exists()) return@synchronized false
        saveIdentityKeys(identity, clientAuth)
        true
    }

    fun clearPairConfig(): Boolean = synchronized(lock) {
        val current = readVault()
        if (vaultLoadFailed && vaultFile.exists()) return@synchronized false
        current.pairConfig?.zeroize()
        writeVault(current.copy(pairConfig = null))
    }

    fun getOrCreatePendingSelfNonce(): ByteArray = synchronized(lock) {
        val v = readVault()
        if (vaultLoadFailed && vaultFile.exists()) {
            throw IllegalStateException("Vault is locked due to Keystore read failure")
        }
        v.pendingSelfNonceB64?.let { return Base64.getDecoder().decode(it) }
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        if (!writeVault(v.copy(pendingSelfNonceB64 = Base64.getEncoder().encodeToString(bytes)))) {
            throw IllegalStateException("Vault write rejected")
        }
        bytes
    }

    fun rotatePendingSelfNonce(): ByteArray = synchronized(lock) {
        val v = readVault()
        if (vaultLoadFailed && vaultFile.exists()) {
            throw IllegalStateException("Vault is locked due to Keystore read failure")
        }
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        if (!writeVault(v.copy(pendingSelfNonceB64 = Base64.getEncoder().encodeToString(bytes)))) {
            throw IllegalStateException("Vault write rejected")
        }
        bytes
    }

    fun clearPendingSelfNonce(): Boolean = synchronized(lock) {
        val v = readVault()
        if (v.pendingSelfNonceB64 != null) {
            writeVault(v.copy(pendingSelfNonceB64 = null))
        } else {
            !(vaultLoadFailed && vaultFile.exists())
        }
    }

    fun saveProfile(profile: SelfProfile): Boolean = synchronized(lock) {
        writeVault(readVault().copy(profile = profile))
    }

    fun loadProfile(): SelfProfile = readVault().profile

    fun saveSettings(settings: AppSettings): Boolean = synchronized(lock) {
        if (!writeVault(readVault().copy(settings = settings))) {
            return@synchronized false
        }
        _settingsFlow.value = settings
        true
    }

    fun encryptAuxiliaryBytes(plaintext: ByteArray): ByteArray = masterCipher.encrypt(plaintext)

    fun decryptAuxiliaryBytes(blob: ByteArray): ByteArray = masterCipher.decrypt(blob)

    fun loadSettings(): AppSettings = readVault().settings

    private var nextSeqCursor: Long = -1L
    private var flushedSeqLimit: Long = -1L

    fun nextSeqId(): Long = synchronized(lock) {
        if (vaultLoadFailed && vaultFile.exists()) {
            // Avoid colliding with seqId 1, 2, ... on existing encrypted DB rows when vault is temporarily locked
            if (nextSeqCursor <= 0L) {
                nextSeqCursor = System.currentTimeMillis() * 1_000L
            }
            val seq = nextSeqCursor
            nextSeqCursor = seq + 1L
            return@synchronized seq
        }
        if (nextSeqCursor <= 0L || nextSeqCursor >= flushedSeqLimit) {
            val v = readVault()
            if (vaultLoadFailed && vaultFile.exists()) {
                if (nextSeqCursor <= 0L) {
                    nextSeqCursor = System.currentTimeMillis() * 1_000L
                }
                val seq = nextSeqCursor
                nextSeqCursor = seq + 1L
                return@synchronized seq
            }
            val base = v.nextSeqId.coerceAtLeast(1L)
            val newLimit = base + SEQ_BLOCK_SIZE
            writeVault(v.copy(nextSeqId = newLimit))
            nextSeqCursor = base
            flushedSeqLimit = newLimit
        }
        val seq = nextSeqCursor
        nextSeqCursor = seq + 1L
        seq
    }

    fun getOrCreateDbPassphrase(): ByteArray = synchronized(lock) {
        val v = readVault()
        if (vaultLoadFailed && vaultFile.exists()) {
            throw IllegalStateException("Android Keystore vault unavailable: refusing ephemeral DB passphrase")
        }
        if (v.dbPassphraseB64 != null) {
            return Base64.getDecoder().decode(v.dbPassphraseB64)
        }
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        writeVault(v.copy(dbPassphraseB64 = Base64.getEncoder().encodeToString(bytes)))
        return bytes
    }

    suspend fun wipeAll(db: AppDatabase?, appContext: Context = context) {
        runCatching { db?.partnerDao()?.clear() }
        runCatching { db?.outboxDao()?.clear() }
        runCatching { db?.movementHistoryDao()?.clearAll() }
        runCatching { db?.historySyncDao()?.clear() }
        runCatching { db?.sharedPlaceDao()?.clear() }
        runCatching { db?.openHelper?.writableDatabase?.query("PRAGMA wal_checkpoint(TRUNCATE)")?.close() }
        runCatching { db?.openHelper?.writableDatabase?.execSQL("VACUUM") }
        runCatching { db?.close() }
        synchronized(lock) {
            cachedVault?.pairConfig?.zeroize()
            cachedVault = null
            vaultLoadFailed = false
            _vaultErrorFlow.value = null
            nextSeqCursor = -1L
            flushedSeqLimit = -1L
            runCatching { dev.together.p2p.map.MapTileCacheProvider.resetAndDelete(appContext) }
            runCatching { appContext.deleteDatabase(AppDatabase.DB_NAME) }
            val dbFile = appContext.getDatabasePath(AppDatabase.DB_NAME)
            listOf(
                dbFile,
                File("${dbFile.absolutePath}-wal"),
                File("${dbFile.absolutePath}-shm"),
                File("${dbFile.absolutePath}-journal"),
            ).forEach { runCatching { it.delete() } }

            if (vaultFile.exists()) {
                vaultFile.writeBytes(ByteArray(vaultFile.length().toInt().coerceAtLeast(16)))
                vaultFile.delete()
            }
            File(appContext.filesDir, "$fileName.tmp").delete()
            File(appContext.filesDir, "self_avatar.webp").delete()
            File(appContext.filesDir, "partner_avatar.webp").delete()
            File(appContext.filesDir, "self_avatar.enc").delete()
            File(appContext.filesDir, "partner_avatar.enc").delete()
            File(appContext.filesDir, "hs_v3").deleteRecursively()
            File(appContext.filesDir, "hs_client_auth").deleteRecursively()
            File(appContext.filesDir, "tor_sock").deleteRecursively()
            File(appContext.filesDir, "pt_state").deleteRecursively()
            File(appContext.filesDir, "diagnostics").deleteRecursively()
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                File(appContext.filesDir, "mbgl-offline.db$suffix").delete()
            }
            appContext.cacheDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            runCatching { appContext.getDir("TorService", Context.MODE_PRIVATE).deleteRecursively() }
            runCatching { masterCipher.deleteKey() }
            diagnosticLogger?.clearLogs()
            _settingsFlow.value = AppSettings()
        }
    }

    private companion object {
        const val SEQ_BLOCK_SIZE = 50L
    }
}
