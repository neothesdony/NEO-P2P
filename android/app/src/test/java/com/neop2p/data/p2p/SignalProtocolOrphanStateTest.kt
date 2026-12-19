package com.neop2p.data.p2p

import com.neop2p.data.p2p.ratchet.DoubleRatchet
import com.neop2p.data.p2p.ratchet.RatchetHeader
import com.neop2p.data.p2p.ratchet.RatchetEnvelope
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5 (2026-12-17, corrected 2026-12-19): the orphan ratchet-state predicate
 * that gates session resets. An orphan is a responder whose `ratchet_init`
 * never arrived — it has no sending chain and can never send. A freshly
 * established live session legitimately has 0/0 counters (both the initiator
 * and the initialized responder), so counters must NOT be used: treating a
 * fresh initiator as orphaned made it rebuild on the request/reply bundle
 * echo and emit a second `ratchet_init`, double-ratcheting the responder and
 * breaking every later AEAD message.
 */
class SignalProtocolOrphanStateTest {

    private val sk = ByteArray(32) { 7 }

    @Test
    fun `a responder that never received ratchet_init is orphaned`() {
        val (spkPriv, spkPub) = DoubleRatchet.generateDhKeyPair()
        val responder = DoubleRatchet.responderState(sk, spkPriv, spkPub)
        assertTrue(SignalProtocol.isOrphanedState(responder))
    }

    @Test
    fun `a freshly established initiator with 0-0 counters is not orphaned`() {
        val (dhPriv, dhPub) = DoubleRatchet.generateDhKeyPair()
        val (_, remoteSpkPub) = DoubleRatchet.generateDhKeyPair()
        val initiator = DoubleRatchet.initiatorState(sk, dhPriv, dhPub, remoteSpkPub)
        // Regression: counters are 0/0 until the first chat message, but the
        // initiator already holds a sending chain and is a live session.
        org.junit.Assert.assertEquals(0L, initiator.sendCount)
        org.junit.Assert.assertEquals(0L, initiator.recvCount)
        assertFalse(SignalProtocol.isOrphanedState(initiator))
    }

    @Test
    fun `a responder after processing ratchet_init is not orphaned`() {
        val (spkPriv, spkPub) = DoubleRatchet.generateDhKeyPair()
        val (dhPriv, dhPub) = DoubleRatchet.generateDhKeyPair()
        val initiator = DoubleRatchet.initiatorState(sk, dhPriv, dhPub, spkPub)
        val responder = DoubleRatchet.processRatchetInit(
            DoubleRatchet.responderState(sk, spkPriv, spkPub),
            "alice|bob",
            "alice",
            RatchetEnvelope.encodeHeader(RatchetHeader(initiator.dhSelfPub, 0, 0)),
        )
        org.junit.Assert.assertEquals(0L, responder.sendCount)
        org.junit.Assert.assertEquals(0L, responder.recvCount)
        assertFalse(SignalProtocol.isOrphanedState(responder))
    }

    @Test
    fun `live sessions that exchanged messages are protected`() {
        val (dhPriv, dhPub) = DoubleRatchet.generateDhKeyPair()
        val (_, remoteSpkPub) = DoubleRatchet.generateDhKeyPair()
        val initiator = DoubleRatchet.initiatorState(sk, dhPriv, dhPub, remoteSpkPub)
        val (sent, _) = DoubleRatchet.encrypt(
            initiator, "alice|bob", "alice", "offer", "hi".toByteArray()
        )
        assertFalse(SignalProtocol.isOrphanedState(sent))
        assertFalse(SignalProtocol.isOrphanedState(initiator.copy(sendCount = 0, recvCount = 7)))
    }
}
