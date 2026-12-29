package dev.together.p2p.tor

import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.IdentityKeys
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.StoredBridgeMode
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import java.io.File

enum class TorStatus {
    STOPPED,
    BOOTSTRAPPING,
    CONNECTED_DIRECT,
    CONNECTED_SNOWFLAKE,
    CONNECTED_OBFS4,
    SLEEPING,
    ERROR,
}

sealed interface TransportStep {
    data object DIRECT : TransportStep
    data object SNOWFLAKE : TransportStep
    data class OBFS4(val bridgeLines: List<String>) : TransportStep
}

object TorBootstrapCascadePolicy {
    const val DEFAULT_DIRECT_TIMEOUT_MS = 30_000L

    fun selectTransport(
        mode: StoredBridgeMode,
        directElapsedMs: Long,
        directTimeoutMs: Long = DEFAULT_DIRECT_TIMEOUT_MS,
        customBridges: List<String>,
    ): TransportStep = when (mode) {
        StoredBridgeMode.DIRECT_ONLY -> TransportStep.DIRECT
        StoredBridgeMode.SNOWFLAKE -> TransportStep.SNOWFLAKE
        StoredBridgeMode.CUSTOM_OBFS4 -> {
            val clean = customBridges.map { it.trim() }.filter { it.isNotEmpty() }
            if (clean.isNotEmpty()) TransportStep.OBFS4(clean) else TransportStep.SNOWFLAKE
        }
        StoredBridgeMode.AUTO -> {
            if (directElapsedMs <= directTimeoutMs) {
                TransportStep.DIRECT
            } else {
                val clean = customBridges.map { it.trim() }.filter { it.isNotEmpty() }
                if (clean.isNotEmpty()) TransportStep.OBFS4(clean) else TransportStep.SNOWFLAKE
            }
        }
    }

    fun selectResumeTransport(
        mode: StoredBridgeMode,
        lastWorkingStep: TransportStep?,
        customBridges: List<String>,
    ): TransportStep {
        if (mode == StoredBridgeMode.AUTO && lastWorkingStep != null) {
            return when (lastWorkingStep) {
                is TransportStep.OBFS4 -> {
                    val clean = customBridges.map { it.trim() }.filter { it.isNotEmpty() }
                    if (clean.isNotEmpty()) TransportStep.OBFS4(clean) else TransportStep.SNOWFLAKE
                }
                else -> lastWorkingStep
            }
        }
        return selectTransport(mode = mode, directElapsedMs = 0L, customBridges = customBridges)
    }

    fun stepKey(step: TransportStep): String = when (step) {
        TransportStep.DIRECT -> "DIRECT"
        TransportStep.SNOWFLAKE -> "SNOWFLAKE"
        is TransportStep.OBFS4 -> "OBFS4"
    }

    /**
     * Selects the next untried transport in `AUTO` cascade so dead custom obfs4 bridges
     * or an expired cached `lastWorkingStep` automatically fail over to built-in Snowflake
     * (and direct fallback if bridges fail).
     */
    fun nextCascadeStep(
        mode: StoredBridgeMode,
        triedKeys: Set<String>,
        customBridges: List<String>,
    ): TransportStep? {
        if (mode != StoredBridgeMode.AUTO) return null
        val cleanCustom = customBridges.map { it.trim() }.filter { it.isNotEmpty() }
        val candidates = buildList {
            if (cleanCustom.isNotEmpty()) add(TransportStep.OBFS4(cleanCustom))
            add(TransportStep.SNOWFLAKE)
            add(TransportStep.DIRECT)
        }
        return candidates.firstOrNull { stepKey(it) !in triedKeys }
    }
}

data class HiddenServiceSpec(
    val epochIndex: Long,
    val onionSeed32: ByteArray,
    val onionAddress: String,
    val partnerClientAuthPub32: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HiddenServiceSpec) return false
        return epochIndex == other.epochIndex &&
            onionSeed32.contentEquals(other.onionSeed32) &&
            onionAddress == other.onionAddress &&
            partnerClientAuthPub32.contentEquals(other.partnerClientAuthPub32)
    }

    override fun hashCode(): Int {
        var result = epochIndex.hashCode()
        result = 31 * result + onionSeed32.contentHashCode()
        result = 31 * result + onionAddress.hashCode()
        result = 31 * result + partnerClientAuthPub32.contentHashCode()
        return result
    }
}

data class HiddenServicePlan(
    val selfServices: List<HiddenServiceSpec>,
    val partnerAddresses: List<String>,
)

object HiddenServicePlanner {
    private const val EPOCH_PERIOD_SECONDS = 86_400L

    fun plan(
        selfIdentity: IdentityKeys,
        pairConfig: PairConfig,
        onionRotationEnabled: Boolean,
        nowUtcMs: Long = System.currentTimeMillis(),
    ): HiddenServicePlan {
        if (!onionRotationEnabled) {
            val selfAddr = CryptoEngine.ed25519SeedToTorV3Address(selfIdentity.ed25519PrivateSeed)
            return HiddenServicePlan(
                selfServices = listOf(
                    HiddenServiceSpec(
                        epochIndex = 0L,
                        onionSeed32 = selfIdentity.ed25519PrivateSeed.copyOf(),
                        onionAddress = selfAddr,
                        partnerClientAuthPub32 = pairConfig.partnerClientAuthX25519Pub.copyOf(),
                    )
                ),
                partnerAddresses = listOf(pairConfig.partnerOnionAddress),
            )
        }

        val selfRole = pairConfig.roleTag
        val partnerRole = if (selfRole == "roleA") "roleB" else "roleA"
        val epochs = CryptoEngine.activeEpochIndices(nowUtcMs, EPOCH_PERIOD_SECONDS)

        val selfSpecs = epochs.map { epoch ->
            val seed = CryptoEngine.deriveEpochOnionSeed(pairConfig.pairRootSecret, epoch, selfRole)
            HiddenServiceSpec(
                epochIndex = epoch,
                onionSeed32 = seed,
                onionAddress = CryptoEngine.ed25519SeedToTorV3Address(seed),
                partnerClientAuthPub32 = pairConfig.partnerClientAuthX25519Pub,
            )
        }
        val partnerTargets = epochs.map { epoch ->
            val partnerSeed = CryptoEngine.deriveEpochOnionSeed(pairConfig.pairRootSecret, epoch, partnerRole)
            CryptoEngine.ed25519SeedToTorV3Address(partnerSeed).also { partnerSeed.fill(0) }
        }
        return HiddenServicePlan(selfServices = selfSpecs, partnerAddresses = partnerTargets)
    }
}

object TorHiddenServiceFiles {
    private val SECRET_HEADER = "== ed25519v1-secret: type0 ==".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0, 0)
    private val PUBLIC_HEADER = "== ed25519v1-public: type0 ==".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0, 0)

    fun prepareDirectory(hsDir: File, spec: HiddenServiceSpec) {
        if (!hsDir.exists()) hsDir.mkdirs()
        restrictOwnerOnly(hsDir, isDir = true)

        val authDir = File(hsDir, "authorized_clients")
        if (!authDir.exists()) authDir.mkdirs()
        restrictOwnerOnly(authDir, isDir = true)

        val expanded = ByteArray(64)
        val sha512 = SHA512Digest()
        sha512.update(spec.onionSeed32, 0, spec.onionSeed32.size)
        sha512.doFinal(expanded, 0)
        expanded[0] = (expanded[0].toInt() and 0xF8).toByte()
        expanded[31] = ((expanded[31].toInt() and 0x7F) or 0x40).toByte()

        val pubKey = Ed25519PrivateKeyParameters(spec.onionSeed32, 0).generatePublicKey().encoded

        val secretFile = File(hsDir, "hs_ed25519_secret_key")
        TorFilePermissions.writeOwnerOnlyBytes(secretFile, SECRET_HEADER + expanded)
        expanded.fill(0)

        val publicFile = File(hsDir, "hs_ed25519_public_key")
        TorFilePermissions.writeOwnerOnlyBytes(publicFile, PUBLIC_HEADER + pubKey)

        val hostFile = File(hsDir, "hostname")
        TorFilePermissions.writeOwnerOnlyBytes(hostFile, "${spec.onionAddress}\n".toByteArray(Charsets.US_ASCII))

        val authFile = File(authDir, "partner.auth")
        val authLine = "descriptor:x25519:${CryptoEngine.x25519KeyToTorBase32(spec.partnerClientAuthPub32)}\n"
        TorFilePermissions.writeOwnerOnlyBytes(authFile, authLine.toByteArray(Charsets.US_ASCII))
    }

    private fun restrictOwnerOnly(file: File, isDir: Boolean) =
        TorFilePermissions.restrictOwnerOnly(file, isDir)
}

internal object TorFilePermissions {
    fun writeOwnerOnlyBytes(target: File, bytes: ByteArray) {
        target.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
            restrictOwnerOnly(parent, isDir = true)
        }
        val tmp = File(target.parentFile, "${target.name}.tmp")
        if (tmp.exists()) tmp.delete()
        tmp.createNewFile()
        restrictOwnerOnly(tmp, isDir = false)
        tmp.writeBytes(bytes)
        restrictOwnerOnly(tmp, isDir = false)
        if (!tmp.renameTo(target)) {
            if (!target.exists()) target.createNewFile()
            restrictOwnerOnly(target, isDir = false)
            target.writeBytes(bytes)
            tmp.delete()
        }
        restrictOwnerOnly(target, isDir = false)
    }

    fun restrictOwnerOnly(file: File, isDir: Boolean) {
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        if (isDir) {
            file.setExecutable(false, false)
            file.setExecutable(true, true)
        } else {
            file.setExecutable(false, false)
        }
    }
}

object TorClientAuthFiles {
    fun prepareDirectory(
        authDir: File,
        partnerOnionAddresses: List<String>,
        selfClientAuthPrivateKey32: ByteArray,
    ) {
        if (!authDir.exists()) authDir.mkdirs()
        TorFilePermissions.restrictOwnerOnly(authDir, isDir = true)

        val hosts = partnerOnionAddresses
            .map { it.lowercase().removeSuffix(".onion") }
            .filter { it.length == 56 }
            .distinct()
        val expectedNames = hosts.map { "$it.auth_private" }.toSet()

        authDir.listFiles()
            ?.filter { it.name.endsWith(".auth_private") && it.name !in expectedNames }
            ?.forEach { it.delete() }

        val b32Priv = CryptoEngine.x25519KeyToTorBase32(selfClientAuthPrivateKey32)
        for (host56 in hosts) {
            val file = File(authDir, "$host56.auth_private")
            TorFilePermissions.writeOwnerOnlyBytes(
                file,
                "$host56:descriptor:x25519:$b32Priv\n".toByteArray(Charsets.US_ASCII),
            )
        }
    }
}

object BuiltInBridges {
    const val SNOWFLAKE_BROKER_URL = "https://snowflake-broker.torproject.net.global.prod.fastly.net/"
    const val SNOWFLAKE_FRONT_DOMAINS = "github.githubassets.com,www.shazam.com"
    const val SNOWFLAKE_ICE_SERVERS =
        "stun:stun.l.google.com:19302,stun:stun.antisip.com:3478,stun:stun.bluesip.net:3478," +
            "stun:stun.dus.net:3478,stun:stun.epygi.com:3478,stun:stun.sonetel.com:3478," +
            "stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.voys.nl:3478"
    const val SNOWFLAKE_BRIDGE_LINE =
        "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
            "fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
            "url=$SNOWFLAKE_BROKER_URL fronts=$SNOWFLAKE_FRONT_DOMAINS " +
            "ice=$SNOWFLAKE_ICE_SERVERS utls-imitate=hellorandomizedalpn"
}
