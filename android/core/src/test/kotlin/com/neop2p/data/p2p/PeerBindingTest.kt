package com.neop2p.data.p2p

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerBindingTest {
    private val priv = ByteArray(32) { (it + 1).toByte() }          // deterministic test key
    private val pub = KeyDerivation.ed25519Public(priv)
    private val otherPriv = ByteArray(32) { (it + 9).toByte() }

    private fun bind(): String {
        val peerId = KeyDerivation.deriveLibp2pPeerIdFromPublicKey(pub)
        return PeerBinding.sign(priv, PeerBinding.message(peerId, "AABB", "CCDD"))
    }

    @Test fun `round-trip verifies`() {
        val peerId = KeyDerivation.deriveLibp2pPeerIdFromPublicKey(pub)
        assertTrue(PeerBinding.verify(pub.toHex(), bind(), peerId, "AABB", "CCDD"))
    }

    @Test fun `wrong identity hash fails`() {
        val peerId = KeyDerivation.deriveLibp2pPeerIdFromPublicKey(pub)
        assertFalse(PeerBinding.verify(pub.toHex(), bind(), peerId, "FFFF", "CCDD"))
    }

    @Test fun `wrong dest hash fails`() {
        val peerId = KeyDerivation.deriveLibp2pPeerIdFromPublicKey(pub)
        assertFalse(PeerBinding.verify(pub.toHex(), bind(), peerId, "AABB", "FFFF"))
    }

    @Test fun `claimed peerId not derived from pubkey fails`() {
        assertFalse(PeerBinding.verify(pub.toHex(), bind(), "12D3KooWSPOOFEDSPOOFE", "AABB", "CCDD"))
    }

    @Test fun `signature from another key fails`() {
        val peerId = KeyDerivation.deriveLibp2pPeerIdFromPublicKey(pub)
        val sig = PeerBinding.sign(otherPriv, PeerBinding.message(peerId, "AABB", "CCDD"))
        assertFalse(PeerBinding.verify(pub.toHex(), sig, peerId, "AABB", "CCDD"))
    }

    @Test fun `sigkey binding verifies and rejects wrong dest, peerId, or key`() {
        // C2 (H-3): the sigkey announce binds the X25519 IK to the peerId +
        // the sigkey dest hash, signed by the libp2p Ed25519 key.
        val peerId = KeyDerivation.deriveLibp2pPeerIdFromPublicKey(pub)
        val ikPub = "c".repeat(64)
        val dest = "d".repeat(32)
        val sig = PeerBinding.sign(priv, PeerBinding.sigkeyMessage(peerId, ikPub, dest))
        assertTrue(PeerBinding.verifySigkey(pub.toHex(), sig, peerId, ikPub, dest))
        assertFalse(PeerBinding.verifySigkey(pub.toHex(), sig, peerId, ikPub, "e".repeat(32)))
        assertFalse(PeerBinding.verifySigkey(pub.toHex(), sig, "12D3KooWfake", ikPub, dest))
        assertFalse(PeerBinding.verifySigkey(pub.toHex(), "00".repeat(64), peerId, ikPub, dest))
        val otherSig = PeerBinding.sign(otherPriv, PeerBinding.sigkeyMessage(peerId, ikPub, dest))
        assertFalse(PeerBinding.verifySigkey(pub.toHex(), otherSig, peerId, ikPub, dest))
    }
}
