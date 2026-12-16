package dev.together.p2p.crypto

import dev.together.p2p.protocol.NoiseSession
import java.net.Socket

object NoiseTestSupport {
    fun performResponder(
        socket: Socket,
        selfIdentity: IdentityKeys,
        partnerX25519Pub: ByteArray,
        pairRootSecret: ByteArray,
        eph: EphemeralSessionKey,
    ): NoiseSession = NoiseSession.performResponderHandshake(
        input = socket.getInputStream(),
        output = socket.getOutputStream(),
        selfIdentity = selfIdentity,
        partnerIdentityX25519Pub = partnerX25519Pub,
        pairRootSecret = pairRootSecret,
        ephemeralKey = eph,
    )
}
