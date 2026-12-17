package com.neop2p.data.p2p

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5 (2026-12-17): the orphan ratchet-state predicate that gates session
 * resets. A state with neither a sent nor a received chain message is residue
 * of an aborted handshake (observed 2026-12-17: a buyer holding a 0/0 state
 * from a refused handshake could never decrypt the peer's fresh-session
 * messages, forever, because the stale state blocked re-init). Any completed
 * exchange sets one counter, so live sessions never match and are never
 * dropped — this is what makes the reset safe.
 */
class SignalProtocolOrphanStateTest {

    @Test
    fun `a state with nothing ever exchanged is orphaned`() {
        assertTrue(SignalProtocol.isOrphanedState(sendCount = 0L, recvCount = 0L))
    }

    @Test
    fun `a sent-only state is a live session and is protected`() {
        // Healthy send-only direction (e.g. seller sharing details, buyer
        // never replying): sendCount > 0 — must NOT be dropped.
        assertFalse(SignalProtocol.isOrphanedState(sendCount = 1L, recvCount = 0L))
        assertFalse(SignalProtocol.isOrphanedState(sendCount = 42L, recvCount = 0L))
    }

    @Test
    fun `a received-only state is a live session and is protected`() {
        assertFalse(SignalProtocol.isOrphanedState(sendCount = 0L, recvCount = 1L))
        assertFalse(SignalProtocol.isOrphanedState(sendCount = 0L, recvCount = 7L))
    }
}