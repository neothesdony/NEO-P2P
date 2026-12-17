package com.neop2p.data.p2p

import org.junit.Assert.*
import org.junit.Test

/**
 * H-3 (2026-12-17 audit): the NP2S signaling envelope — round-trip,
 * AAD binding (type + peer ids), recipient-key binding, tamper/truncation
 * rejection, and legacy-plaintext refusal.
 */
class SignalingCryptoTest {

    private fun keypair(): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val pub = org.bouncycastle.crypto.params.X25519PrivateKeyParameters(priv, 0).generatePublicKey().encoded
        return priv to pub
    }

    @Test
    fun `seal then open round-trips`() {
        val (aPriv, aPub) = keypair()
        val (bPriv, bPub) = keypair()
        val plain = """{"escrow_id":"e1","status":"FUNDED"}""".encodeToByteArray()
        val env = SignalingCrypto.seal("peerA", "peerB", bPub, "escrow_status", plain)
        assertTrue(SignalingCrypto.isEnvelope(env))
        val opened = SignalingCrypto.open(env, bPriv, "peerA", "peerB", "escrow_status")
        assertArrayEquals(plain, opened)
    }

    @Test
    fun `open fails for wrong recipient, wrong type, swapped peers, and tampering`() {
        val (aPriv, aPub) = keypair()
        val (bPriv, bPub) = keypair()
        val (cPriv, cPub) = keypair()
        val plain = "x".encodeToByteArray()
        val env = SignalingCrypto.seal("peerA", "peerB", bPub, "escrow_status", plain)
        // Wrong recipient key.
        assertNull(SignalingCrypto.open(env, cPriv, "peerA", "peerB", "escrow_status"))
        // Wrong title (AAD-bound).
        assertNull(SignalingCrypto.open(env, bPriv, "peerA", "peerB", "dispute"))
        // Swapped peer ids (AAD-bound).
        assertNull(SignalingCrypto.open(env, bPriv, "peerB", "peerA", "escrow_status"))
        // Bit flip in the ciphertext.
        val tampered = env.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        assertNull(SignalingCrypto.open(tampered, bPriv, "peerA", "peerB", "escrow_status"))
        // Unrelated private key material as recipient.
        assertNull(SignalingCrypto.open(env, aPriv, "peerA", "peerB", "escrow_status"))
    }

    @Test
    fun `legacy plaintext and truncated envelopes are rejected, never parsed`() {
        assertNull(SignalingCrypto.open("""{"escrow_id":"e1"}""".encodeToByteArray(), ByteArray(32), "a", "b", "escrow_status"))
        val (aPriv, aPub) = keypair()
        val (bPriv, bPub) = keypair()
        val env = SignalingCrypto.seal("peerA", "peerB", bPub, "offer_status", "y".encodeToByteArray())
        assertNull(SignalingCrypto.open(env.copyOfRange(0, env.size - 1), bPriv, "peerA", "peerB", "offer_status"))
        assertNull(SignalingCrypto.open(byteArrayOf(1, 2, 3), bPriv, "peerA", "peerB", "offer_status"))
        assertFalse(SignalingCrypto.isEnvelope(byteArrayOf(0, 1)))
    }

    @Test
    fun `open needs only the recipient static key — API symmetry check`() {
        // NP2S is ephemeral-STATIC: the sender's ephemeral private half is
        // consumed inside seal(); open() derives sk from the recipient's
        // static IK priv + the envelope's ephemeral pub alone.
        val (aPriv, aPub) = keypair()
        val (bPriv, bPub) = keypair()
        val env = SignalingCrypto.seal("peerA", "peerB", bPub, "attestation", "z".encodeToByteArray())
        assertNotNull(SignalingCrypto.open(env, bPriv, "peerA", "peerB", "attestation"))
        assertNotNull(aPriv) // silence unused warnings in the harness
    }
}
