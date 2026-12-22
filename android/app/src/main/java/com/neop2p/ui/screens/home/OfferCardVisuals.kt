package com.neop2p.ui.screens.home

import com.neop2p.domain.model.OfferStatus
import com.neop2p.domain.model.TradeOffer

/**
 * Pure visual-state decision for [TradeOfferCard]. Extracted so the locked-offer
 * access gate and the expiry windows are unit-testable instead of living inline in
 * the composable. [canOpen] MUST keep the historical semantics exactly: an OPEN
 * offer is openable by anyone; a locked offer is openable only by its creator or
 * its matched peer (OfferDetailAccessGate). Expiry does NOT affect openability —
 * an expired-but-OPEN offer still opens (the accept gate refuses the claim).
 */
data class OfferCardVisuals(
    val isOwn: Boolean,
    val isLocked: Boolean,
    val canOpen: Boolean,
    val isExpired: Boolean,
    val expiringSoon: Boolean
) {
    companion object {
        /** Countdown shows under one hour to expiry (matches the card's prior inline cut). */
        const val EXPIRY_WARN_MS: Long = 60L * 60L * 1000L
    }
}

fun offerCardVisuals(offer: TradeOffer, myPeerId: String, nowMs: Long): OfferCardVisuals {
    val isLocked = offer.status != OfferStatus.OPEN
    val isOwn = offer.creatorPeerId == myPeerId
    val canOpen = !isLocked ||
        offer.creatorPeerId == myPeerId ||
        offer.matchedPeerId == myPeerId
    val expiresAt = offer.expiresAt
    val isExpired = expiresAt != null && expiresAt <= nowMs
    val expiringSoon =
        expiresAt != null && expiresAt > nowMs && (expiresAt - nowMs) < OfferCardVisuals.EXPIRY_WARN_MS
    return OfferCardVisuals(
        isOwn = isOwn,
        isLocked = isLocked,
        canOpen = canOpen,
        isExpired = isExpired,
        expiringSoon = expiringSoon
    )
}