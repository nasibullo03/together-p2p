package dev.together.p2p.storage

import android.content.Context
import dev.together.p2p.crypto.ClientAuthKeyPair
import dev.together.p2p.crypto.IdentityKeys
import dev.together.p2p.crypto.MasterCipher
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
    val tilesOverTor: Boolean = false,
    val customMapStyleUrl: String = "",
    val bridgeMode: StoredBridgeMode = StoredBridgeMode.AUTO,
    val customBridgeLines: String = "",
    val onionRotationEnabled: Boolean = false,
    val shareBatteryLevel: Boolean = true,
    val liveModeEnabled: Boolean = false,
    val isInvisiblePaused: Boolean = false,
    val autostartEnabled: Boolean = false,
    val appLockEnabled: Boolean = false,
    val autoCheckUpdates: Boolean = true,
    val movementHistoryEnabled: Boolean = true,
    val historyRetentionHours: Int = 168,
    val historyShareWithPartner: Boolean = true,
    val themeMode: String = "SYSTEM",
    val relationshipStartEpochDay: Long? = null,
    val selfMoodEmoji: String = "",
    val selfMoodText: String = "",
    val selfMoodUpdatedAtUtcMs: Long = 0L,
    val selfMoodExpiresAtUtcMs: Long = 0L,
    val placeArrivalNotificationsEnabled: Boolean = true,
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
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val vaultFile: File get() = File(context.filesDir, fileName)
    private val _settingsFlow by lazy { MutableStateFlow(loadSettings()) }
    val settingsFlow: StateFlow<AppSettings> get() = _settingsFlow.asStateFlow()

    private fun readVault(): SecureVaultState = synchronized(lock) {
        if (!vaultFile.exists()) return SecureVaultState()
        return runCatching {
            val encrypted = vaultFile.readBytes()
            val plain = masterCipher.decrypt(encrypted)
            try {
                json.decodeFromString<SecureVaultState>(plain.toString(Charsets.UTF_8))
            } finally {
                plain.fill(0)
            }
        }.getOrElse {
            SecureVaultState()
        }
    }

    private fun writeVault(state: SecureVaultState) = synchronized(lock) {
        val raw = json.encodeToString(state).toByteArray(Charsets.UTF_8)
        val encrypted = masterCipher.encrypt(raw)
        raw.fill(0)
        val tmp = File(context.filesDir, "$fileName.tmp")
        tmp.writeBytes(encrypted)
        if (!tmp.renameTo(vaultFile)) {
            vaultFile.writeBytes(encrypted)
            tmp.delete()
        }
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

    fun savePairConfig(config: PairConfig) = synchronized(lock) {
        writeVault(readVault().copy(pairConfig = config))
    }

    fun loadPairConfig(): PairConfig? = readVault().pairConfig

    fun clearPairConfig() = synchronized(lock) {
        writeVault(readVault().copy(pairConfig = null))
    }

    fun getOrCreatePendingSelfNonce(): ByteArray = synchronized(lock) {
        val v = readVault()
        v.pendingSelfNonceB64?.let { return Base64.getDecoder().decode(it) }
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writeVault(v.copy(pendingSelfNonceB64 = Base64.getEncoder().encodeToString(bytes)))
        bytes
    }

    fun rotatePendingSelfNonce(): ByteArray = synchronized(lock) {
        val v = readVault()
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writeVault(v.copy(pendingSelfNonceB64 = Base64.getEncoder().encodeToString(bytes)))
        bytes
    }

    fun clearPendingSelfNonce() = synchronized(lock) {
        val v = readVault()
        if (v.pendingSelfNonceB64 != null) {
            writeVault(v.copy(pendingSelfNonceB64 = null))
        }
    }

    fun saveProfile(profile: SelfProfile) = synchronized(lock) {
        writeVault(readVault().copy(profile = profile))
    }

    fun loadProfile(): SelfProfile = readVault().profile

    fun saveSettings(settings: AppSettings) = synchronized(lock) {
        writeVault(readVault().copy(settings = settings))
        _settingsFlow.value = settings
    }

    fun loadSettings(): AppSettings = readVault().settings

    private var nextSeqCursor: Long = -1L
    private var flushedSeqLimit: Long = -1L

    fun nextSeqId(): Long = synchronized(lock) {
        if (nextSeqCursor <= 0L || nextSeqCursor >= flushedSeqLimit) {
            val v = readVault()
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
        runCatching { db?.close() }
        synchronized(lock) {
            nextSeqCursor = -1L
            flushedSeqLimit = -1L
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
            File(appContext.filesDir, "hs_v3").deleteRecursively()
            File(appContext.filesDir, "hs_client_auth").deleteRecursively()
            File(appContext.filesDir, "pt_state").deleteRecursively()
            File(appContext.filesDir, "mbgl-offline.db").delete()
            appContext.cacheDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            runCatching { appContext.getDir("TorService", Context.MODE_PRIVATE).deleteRecursively() }
            runCatching { masterCipher.deleteKey() }
            _settingsFlow.value = AppSettings()
        }
    }

    private companion object {
        const val SEQ_BLOCK_SIZE = 50L
    }
}
