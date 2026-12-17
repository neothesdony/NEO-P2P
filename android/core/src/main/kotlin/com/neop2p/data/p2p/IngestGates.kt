package com.neop2p.data.p2p

object EvidenceIngestGate {
    /** Evidence is only persisted when the escrow is known here: an existing
     *  dispute row (arbitrator side) or a local escrow (party side). */
    fun shouldPersist(hasDisputeRow: Boolean, hasLocalEscrow: Boolean): Boolean =
        hasDisputeRow || hasLocalEscrow
}

object DisputeIngestGate {
    const val MAX_UNRESOLVED_PER_SENDER = 25

    /** New disputes from one sender are capped; re-deliveries of already
     *  persisted disputes are always processed (idempotency wins). */
    fun withinCap(isNew: Boolean, unresolvedFromSender: Int): Boolean =
        !isNew || unresolvedFromSender < MAX_UNRESOLVED_PER_SENDER

    /** F4 (2026-09-12): `opened_by` is attacker-controlled on the wire and is
     *  used to key [withinCap]. A NEW party-originated dispute must carry
     *  `opened_by` equal to the authenticated sender's peerId, otherwise the
     *  count (and the persisted row) is meaningless. */
    fun openedByIsSender(openedBy: String, fromPeerId: String): Boolean =
        openedBy.isNotBlank() && openedBy == fromPeerId

    /** F4 (2026-09-12): the sender-equality rule is scoped to NEW disputes.
     *  Existing rows are idempotent re-deliveries (router retry, 60s sweep,
     *  `healDisputePsbt` republish) and MUST always be processed even when the
     *  republisher is the counterparty rather than the original opener — the
     *  heal path that repairs a blank psbt depends on it. The cap stays
     *  meaningful because every NEW dispute is forced through [openedByIsSender]. */
    fun acceptOpenedBy(isNew: Boolean, openedBy: String, fromPeerId: String): Boolean =
        !isNew || openedByIsSender(openedBy, fromPeerId)
}

object SignalingSenderGate {
    /** The authenticated author of a signaling event, or null when the sender
     *  has no verified identity binding. The result is the ONLY value that may
     *  populate `authorPeerId` downstream — never a body field. */
    fun authorOf(verifiedForSender: Boolean, fromPeerId: String): String? =
        if (verifiedForSender && fromPeerId.isNotBlank()) fromPeerId else null
}

object OfferIngestGate {
    /** A served `offer` is ingested only when it answers a digest we requested
     *  from the SAME peer now serving it: a null digest (unsolicited offer) or
     *  a digest owned by another peer is rejected. */
    fun shouldIngest(
        offerId: String?,
        digestPresent: Boolean,
        digestPeerId: String?,
        sourcePeerId: String,
    ): Boolean = !offerId.isNullOrBlank() &&
        digestPresent &&
        !digestPeerId.isNullOrBlank() &&
        digestPeerId == sourcePeerId

    /** The offer's claimed creator must be the peer that served it. */
    fun creatorIsSource(creatorPeerId: String, sourcePeerId: String): Boolean =
        creatorPeerId.isNotBlank() && creatorPeerId == sourcePeerId
}

object FileIngestGate {
    /** M-2 (2026-12-17 audit): inbound LXMF file attachments are only accepted
     *  from a sender with a VERIFIED identity binding — the same standard every
     *  signaling type already meets. Without it, a peer that merely announced
     *  a self-asserted peerId could push fake receipt screenshots into a live
     *  trade thread. Evidence persistence is unaffected: evidence images ride
     *  the base64 meta path, which the orchestrator gates separately. */
    fun mayEmitFile(verifiedSender: Boolean, withinSizeCap: Boolean): Boolean =
        verifiedSender && withinSizeCap
}

object SignalingTypes {
    /** I-12 (2026-12-17 audit): the LXMF titles routed by the raw-JSON
     *  signaling collector. Only these consume rate-limiter tokens THERE —
     *  AppMessage envelopes are handled by the envelope collector, which never
     *  reaches this set, so a single message no longer spends two tokens. */
    val TYPES: Set<String> = setOf(
        "offer_status", "offer_delete", "attestation", "escrow_status",
        "dispute", "evidence", "resolution", "offer_request", "offer"
    )

    fun isSignaling(type: String): Boolean = type in TYPES

    /** H-3 (Phase C): public-feed types served in plaintext BY DESIGN — their
     *  content is already public via the digest feed (G1). Never sealed. */
    val PUBLIC_FEED: Set<String> = setOf("offer_request", "offer")

    /** H-3: the types that MUST be NP2S-sealed once the tier is active
     *  (C4 sender / C5 receiver consume this set — not [TYPES]). */
    val SEALED: Set<String> = TYPES - PUBLIC_FEED

    fun isSealed(type: String): Boolean = type in SEALED
}
