package com.neop2p.data.p2p

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4 pure ingest gates (2026-09-12): evidence for an unknown escrow is dropped,
 * and NEW disputes from a single sender are capped — re-deliveries of already
 * persisted disputes always pass (idempotency wins).
 */
class IngestGatesTest {

    @Test
    fun `evidence requires a known dispute row or a local escrow`() {
        assertFalse(EvidenceIngestGate.shouldPersist(hasDisputeRow = false, hasLocalEscrow = false))
        assertTrue(EvidenceIngestGate.shouldPersist(hasDisputeRow = true, hasLocalEscrow = false))
        assertTrue(EvidenceIngestGate.shouldPersist(hasDisputeRow = false, hasLocalEscrow = true))
    }

    @Test
    fun `new disputes are capped at the boundary`() {
        assertTrue(DisputeIngestGate.withinCap(isNew = true, unresolvedFromSender = 24))
        assertFalse(DisputeIngestGate.withinCap(isNew = true, unresolvedFromSender = 25))
    }

    @Test
    fun `re-delivery of a persisted dispute is never capped`() {
        assertTrue(DisputeIngestGate.withinCap(isNew = false, unresolvedFromSender = 25))
    }

    @Test
    fun `dispute opener must be the authenticated sender`() {
        assertTrue(DisputeIngestGate.openedByIsSender("peerA", "peerA"))
        assertFalse(DisputeIngestGate.openedByIsSender("peerB", "peerA"))
        assertFalse(DisputeIngestGate.openedByIsSender("", "peerA"))
    }

    @Test
    fun `sender-equality gate is scoped to new disputes so heal republish passes`() {
        // NEW dispute from a mismatched opener -> dropped.
        assertFalse(DisputeIngestGate.acceptOpenedBy(isNew = true, openedBy = "opener", fromPeerId = "other"))
        assertTrue(DisputeIngestGate.acceptOpenedBy(isNew = true, openedBy = "opener", fromPeerId = "opener"))
        // EXISTING row (re-delivery / healDisputePsbt republish by the
        // counterparty, whose peerId != opened_by) -> must always pass.
        assertTrue(DisputeIngestGate.acceptOpenedBy(isNew = false, openedBy = "opener", fromPeerId = "counterparty"))
        assertTrue(DisputeIngestGate.acceptOpenedBy(isNew = false, openedBy = "", fromPeerId = "counterparty"))
    }

    @Test
    fun `ratchet init requires a verified sender`() {
        assertNull(SignalingSenderGate.authorOf(verifiedForSender = false, fromPeerId = "peer"))
        assertEquals("peer", SignalingSenderGate.authorOf(verifiedForSender = true, fromPeerId = "peer"))
        assertNull(SignalingSenderGate.authorOf(verifiedForSender = true, fromPeerId = "  "))
    }

    @Test
    fun `M-2 files require a verified sender within the size cap`() {
        assertTrue(FileIngestGate.mayEmitFile(verifiedSender = true, withinSizeCap = true))
        assertFalse(FileIngestGate.mayEmitFile(verifiedSender = false, withinSizeCap = true))
        assertFalse(FileIngestGate.mayEmitFile(verifiedSender = true, withinSizeCap = false))
        assertFalse(FileIngestGate.mayEmitFile(verifiedSender = false, withinSizeCap = false))
    }

    @Test
    fun `I-12 signaling type set matches the raw-JSON collector routes`() {
        for (t in listOf(
            "offer_status", "offer_delete", "attestation", "escrow_status",
            "dispute", "evidence", "resolution", "offer_request", "offer"
        )) {
            assertTrue("$t must be signaling", SignalingTypes.isSignaling(t))
        }
        assertFalse(SignalingTypes.isSignaling("chat"))
        assertFalse(SignalingTypes.isSignaling("pre_key_bundle"))
        assertFalse(SignalingTypes.isSignaling("ratchet_init"))
        assertFalse(SignalingTypes.isSignaling(""))
    }

    @Test
    fun `H-3 sealed set excludes the public-feed types`() {
        assertTrue(SignalingTypes.isSealed("escrow_status"))
        assertTrue(SignalingTypes.isSealed("evidence"))
        assertFalse("offer_request is public feed", SignalingTypes.isSealed("offer_request"))
        assertFalse("offer is public feed", SignalingTypes.isSealed("offer"))
        assertEquals(SignalingTypes.TYPES.size - 2, SignalingTypes.SEALED.size)
    }
}
