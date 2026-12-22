package com.neop2p.ui.screens.home

import com.neop2p.domain.model.OfferStatus
import com.neop2p.domain.model.OfferType
import com.neop2p.domain.model.TradeOffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferCardVisualsTest {
    private val now = 1_000_000L

    private fun offer(
        status: OfferStatus = OfferStatus.OPEN,
        creator: String = "seller",
        matched: String? = null,
        expiresAt: Long? = null
    ) = TradeOffer(
        offerId = "o",
        creatorPeerId = creator,
        type = OfferType.SELL,
        fiatAmount = 1L,
        cryptoAmountSats = 1L,
        pricePerUnit = 1.0,
        fiatMethods = emptyList(),
        status = status,
        matchedPeerId = matched,
        expiresAt = expiresAt
    )

    @Test
    fun openOfferIsOpenableByAnyone() {
        val v = offerCardVisuals(offer(), "buyer", now)
        assertTrue(v.canOpen)
        assertFalse(v.isLocked)
        assertFalse(v.isOwn)
    }

    @Test
    fun ownOfferIsMarkedOwnAndOpenable() {
        val v = offerCardVisuals(offer(creator = "me"), "me", now)
        assertTrue(v.isOwn)
        assertTrue(v.canOpen)
    }

    @Test
    fun lockedOfferClosedToThirdParty() {
        val v = offerCardVisuals(offer(status = OfferStatus.MATCHED, creator = "seller"), "buyer", now)
        assertTrue(v.isLocked)
        assertFalse(v.canOpen)
    }

    @Test
    fun lockedOfferOpenableByCreator() {
        val v = offerCardVisuals(offer(status = OfferStatus.MATCHED, creator = "me"), "me", now)
        assertTrue(v.canOpen)
    }

    @Test
    fun lockedOfferOpenableByMatchedPeer() {
        val v = offerCardVisuals(
            offer(status = OfferStatus.MATCHED, creator = "seller", matched = "me"), "me", now
        )
        assertTrue(v.canOpen)
    }

    @Test
    fun expiredOfferFlagged() {
        val v = offerCardVisuals(offer(expiresAt = now - 1), "buyer", now)
        assertTrue(v.isExpired)
        assertFalse(v.expiringSoon)
    }

    @Test
    fun expiringSoonUnderOneHour() {
        val v = offerCardVisuals(offer(expiresAt = now + 30 * 60 * 1000), "buyer", now)
        assertTrue(v.expiringSoon)
        assertFalse(v.isExpired)
    }

    @Test
    fun notExpiringSoonBeyondOneHour() {
        val v = offerCardVisuals(offer(expiresAt = now + 2 * 60 * 60 * 1000), "buyer", now)
        assertFalse(v.expiringSoon)
        assertFalse(v.isExpired)
    }

    @Test
    fun nullExpiryNeverExpires() {
        val v = offerCardVisuals(offer(expiresAt = null), "buyer", now)
        assertFalse(v.isExpired)
        assertFalse(v.expiringSoon)
    }
}