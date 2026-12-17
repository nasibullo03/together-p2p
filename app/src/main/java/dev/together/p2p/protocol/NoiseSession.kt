package dev.together.p2p.protocol

import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.EphemeralSessionKey
import dev.together.p2p.crypto.IdentityKeys
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

class NoiseSession private constructor(
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
    private val fingerprint: String,
) : Closeable {

    private val sendCounter = AtomicLong(0L)
    private val recvCounter = AtomicLong(0L)
    private val encryptLock = Any()
    private val decryptLock = Any()
    @Volatile private var closed = false

    fun keyFingerprint(): String = fingerprint

    fun encryptMessage(message: PeerMessage): ByteArray = synchronized(encryptLock) {
        check(!closed) { "Session is closed" }
        val seq = sendCounter.getAndIncrement()
        val padded = FrameCodec.padToBucket(PeerMessage.encode(message))
        val nonce = counterToNonce(seq)
        val ad = counterToAd(seq)

        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(sendKey), 128, nonce, ad))
        val ciphertext = ByteArray(cipher.getOutputSize(padded.size))
        val len = cipher.processBytes(padded, 0, padded.size, ciphertext, 0)
        cipher.doFinal(ciphertext, len)
        padded.fill(0)

        return ByteBuffer.allocate(8 + ciphertext.size)
            .putLong(seq)
            .put(ciphertext)
            .array()
    }

    fun decryptMessage(frame: ByteArray): PeerMessage = synchronized(decryptLock) {
        check(!closed) { "Session is closed" }
        if (frame.size < 8 + 16) {
            throw SecurityException("Encrypted frame too short")
        }
        val seq = ByteBuffer.wrap(frame, 0, 8).long
        val expected = recvCounter.get()
        if (seq != expected) {
            throw SecurityException("Replay or out-of-order frame: got $seq expected $expected")
        }

        val ciphertext = frame.copyOfRange(8, frame.size)
        val nonce = counterToNonce(seq)
        val ad = counterToAd(seq)

        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(recvKey), 128, nonce, ad))
        val plaintext = ByteArray(cipher.getOutputSize(ciphertext.size))
        val len = try {
            val l1 = cipher.processBytes(ciphertext, 0, ciphertext.size, plaintext, 0)
            l1 + cipher.doFinal(plaintext, l1)
        } catch (e: Exception) {
            plaintext.fill(0)
            throw SecurityException("AEAD verification failed", e)
        }

        if (!recvCounter.compareAndSet(expected, expected + 1L)) {
            plaintext.fill(0)
            throw SecurityException("Concurrent replay detected")
        }

        val unpadded = FrameCodec.unpad(plaintext.copyOf(len))
        plaintext.fill(0)
        return PeerMessage.decode(unpadded)
    }

    override fun close() {
        synchronized(encryptLock) {
            synchronized(decryptLock) {
                closed = true
                sendKey.fill(0)
                recvKey.fill(0)
            }
        }
    }

    private fun counterToNonce(seq: Long): ByteArray =
        ByteBuffer.allocate(12).putInt(0).putLong(seq).array()

    private fun counterToAd(seq: Long): ByteArray =
        ByteBuffer.allocate(8).putLong(seq).array()

    companion object {
        private const val HANDSHAKE_FRAME_LEN = 96

        fun performInitiatorHandshake(
            input: InputStream,
            output: OutputStream,
            selfIdentity: IdentityKeys,
            partnerIdentityX25519Pub: ByteArray,
            pairRootSecret: ByteArray,
            ephemeralKey: EphemeralSessionKey,
        ): NoiseSession {
            val tagA = hmacSha256(
                key = pairRootSecret,
                data = "init|".toByteArray(Charsets.US_ASCII) +
                    selfIdentity.x25519Public +
                    partnerIdentityX25519Pub +
                    ephemeralKey.x25519Public +
                    ephemeralKey.sessionNonce,
            )
            val msgA = ephemeralKey.x25519Public + ephemeralKey.sessionNonce + tagA
            FrameCodec.writeFrame(output, msgA)

            val msgB = FrameCodec.readFrame(input, maxBytes = 1024)
            if (msgB.size != HANDSHAKE_FRAME_LEN) {
                throw SecurityException("Unexpected responder handshake length: ${msgB.size}")
            }
            val ephPubB = msgB.copyOfRange(0, 32)
            val nonceB = msgB.copyOfRange(32, 64)
            val tagB = msgB.copyOfRange(64, 96)

            val expectedTagB = hmacSha256(
                key = pairRootSecret,
                data = "resp|".toByteArray(Charsets.US_ASCII) +
                    partnerIdentityX25519Pub +
                    selfIdentity.x25519Public +
                    ephPubB +
                    nonceB +
                    ephemeralKey.x25519Public +
                    ephemeralKey.sessionNonce,
            )
            if (!MessageDigest.isEqual(expectedTagB, tagB)) {
                throw SecurityException("Responder handshake authentication failed")
            }

            val keys = deriveSessionKeys(
                selfIdentityPriv = selfIdentity.x25519Private,
                partnerIdentityPub = partnerIdentityX25519Pub,
                selfEphPriv = ephemeralKey.x25519Private,
                partnerEphPub = ephPubB,
                pairRootSecret = pairRootSecret,
                nonceA = ephemeralKey.sessionNonce,
                nonceB = nonceB,
            )
            return NoiseSession(
                sendKey = keys.initToRespKey,
                recvKey = keys.respToInitKey,
                fingerprint = keys.fingerprint,
            )
        }

        fun performResponderHandshake(
            input: InputStream,
            output: OutputStream,
            selfIdentity: IdentityKeys,
            partnerIdentityX25519Pub: ByteArray,
            pairRootSecret: ByteArray,
            ephemeralKey: EphemeralSessionKey,
        ): NoiseSession {
            val msgA = FrameCodec.readFrame(input, maxBytes = 1024)
            if (msgA.size != HANDSHAKE_FRAME_LEN) {
                throw SecurityException("Unexpected initiator handshake length: ${msgA.size}")
            }
            val ephPubA = msgA.copyOfRange(0, 32)
            val nonceA = msgA.copyOfRange(32, 64)
            val tagA = msgA.copyOfRange(64, 96)

            val expectedTagA = hmacSha256(
                key = pairRootSecret,
                data = "init|".toByteArray(Charsets.US_ASCII) +
                    partnerIdentityX25519Pub +
                    selfIdentity.x25519Public +
                    ephPubA +
                    nonceA,
            )
            if (!MessageDigest.isEqual(expectedTagA, tagA)) {
                throw SecurityException("Initiator handshake authentication failed")
            }

            val tagB = hmacSha256(
                key = pairRootSecret,
                data = "resp|".toByteArray(Charsets.US_ASCII) +
                    selfIdentity.x25519Public +
                    partnerIdentityX25519Pub +
                    ephemeralKey.x25519Public +
                    ephemeralKey.sessionNonce +
                    ephPubA +
                    nonceA,
            )
            val msgB = ephemeralKey.x25519Public + ephemeralKey.sessionNonce + tagB
            FrameCodec.writeFrame(output, msgB)

            val keys = deriveSessionKeys(
                selfIdentityPriv = selfIdentity.x25519Private,
                partnerIdentityPub = partnerIdentityX25519Pub,
                selfEphPriv = ephemeralKey.x25519Private,
                partnerEphPub = ephPubA,
                pairRootSecret = pairRootSecret,
                nonceA = nonceA,
                nonceB = ephemeralKey.sessionNonce,
            )
            return NoiseSession(
                sendKey = keys.respToInitKey,
                recvKey = keys.initToRespKey,
                fingerprint = keys.fingerprint,
            )
        }

        private data class DerivedKeys(
            val initToRespKey: ByteArray,
            val respToInitKey: ByteArray,
            val fingerprint: String,
        )

        private fun deriveSessionKeys(
            selfIdentityPriv: ByteArray,
            partnerIdentityPub: ByteArray,
            selfEphPriv: ByteArray,
            partnerEphPub: ByteArray,
            pairRootSecret: ByteArray,
            nonceA: ByteArray,
            nonceB: ByteArray,
        ): DerivedKeys {
            val ephSS = CryptoEngine.x25519Agree(selfEphPriv, partnerEphPub)
            val staticSS = CryptoEngine.x25519Agree(selfIdentityPriv, partnerIdentityPub)
            val ikm = ephSS + staticSS + pairRootSecret
            val salt = nonceA + nonceB
            val material = CryptoEngine.hkdfSha256(
                ikm = ikm,
                salt = salt,
                info = "together-noise-session-v1".toByteArray(Charsets.US_ASCII),
                length = 96,
            )
            ephSS.fill(0)
            staticSS.fill(0)
            ikm.fill(0)

            val k1 = material.copyOfRange(0, 32)
            val k2 = material.copyOfRange(32, 64)
            val fpBytes = material.copyOfRange(64, 72)
            material.fill(0)
            val fp = fpBytes.joinToString(":") { "%02X".format(it) }
            return DerivedKeys(initToRespKey = k1, respToInitKey = k2, fingerprint = fp)
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val hmac = HMac(SHA256Digest())
            hmac.init(KeyParameter(key))
            hmac.update(data, 0, data.size)
            return ByteArray(hmac.macSize).also { hmac.doFinal(it, 0) }
        }
    }
}
