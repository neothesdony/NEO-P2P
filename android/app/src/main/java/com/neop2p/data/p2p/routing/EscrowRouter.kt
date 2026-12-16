package com.neop2p.data.p2p.routing

import android.util.Log
import com.neop2p.NeoP2PConfig
import com.neop2p.data.escrow.EscrowCltvGate
import com.neop2p.data.escrow.EscrowScriptGate
import com.neop2p.data.escrow.EscrowScriptTemplate
import com.neop2p.data.local.dao.EscrowDao
import com.neop2p.data.local.dao.OfferDao
import com.neop2p.data.local.entity.EscrowEntity
import com.neop2p.data.p2p.IdentityManager
import com.neop2p.data.escrow.EscrowService
import com.neop2p.data.escrow.ReleaseIntegrity
import com.neop2p.data.escrow.ResolutionGuard
import com.neop2p.domain.model.EscrowStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.jsonPrimitive
import org.bitcoinj.core.NetworkParameters
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single ingestion + routing point for inbound escrow lifecycle events
 * (LXMF "escrow_status") — the 2-party counterpart of [OfferRouter].
 *
 * The seller's device creates the escrow row; the buyer's device has NO row
 * at all. Every service transition publishes an escrow_status LXMF message
 * carrying the mutable escrow fields; this router upserts them on the
 * counterparty so both devices converge on one escrow (chat unlock, receipt
 * flow, status screen).
 *
 * Safety rules (mirror the service's own state machine):
 *   - Only apply events for escrows the local identity is a party to
 *     (buyer_peer_id / seller_peer_id == myPeerId).
 *   - Never downgrade: a terminal status (RELEASED/REFUNDED/CANCELLED/
 *     DISPUTED) is locked forever; earlier states never move backwards.
 *   - The remote event may only carry status transitions the happy path
 *     allows (FUNDING→FUNDED→PAYMENT_PENDING→RECEIPT_SENT→CONFIRMING, or
 *     →DISPUTED); everything else is ignored.
 *   - Local-only fields (psbt_unsigned, signatures, arbitrator_*) are never
 *     overwritten by remote events.
 *
 * This is the ONLY DB writer for remote escrow rows; the service's own
 * transitions are the local writer (and the publisher of these events).
 */
@Singleton
class EscrowRouter @Inject constructor(
    private val escrowDao: EscrowDao,
    private val offerDao: OfferDao,
    private val escrowService: EscrowService,
    private val identityManager: IdentityManager
) {

    companion object {
        private const val TAG = "EscrowRouter"

        /** Statuses that are terminal — a remote event can never change them. */
        private val TERMINAL = setOf(
            EscrowStatus.RELEASED.name,
            EscrowStatus.REFUNDED.name,
            EscrowStatus.CANCELLED.name
            // DISPUTED is NOT terminal-locked: the arbitrator's outcome
            // (RELEASED/REFUNDED, published via LXMF escrow_status by the party that
            // applied the LXMF resolution message resolution) must close the counterparty's
            // DISPUTED row. Anything else landing on DISPUTED is still blocked
            // below (only arbitration outcomes may move it).
        )

        /**
         * Pure transition rule: return the effective new status for a remote
         * event, or null when the transition must be ignored. Mirrored by
         * EscrowRouterApplyTest.
         */
        fun applyRemoteStatus(localStatus: String?, remoteStatus: String, localIsCreator: Boolean): String? {
            if (remoteStatus !in ALLOWED_REMOTE) return null
            // F-2 (2026-09-13): CANCELLED is authored ONLY by the escrow's own device (local
            // cancel / the sweep's auto-cancel). No peer may terminate the authoritative row by
            // claiming it — pre-fix a forged escrow_status stopped the sweep from ever revisiting a
            // funded escrow. RELEASED/REFUNDED stay accepted: they are legitimate counterparty
            // outcomes after an arbitration resolution.
            if (localIsCreator && remoteStatus == EscrowStatus.CANCELLED.name) return null
            if (localStatus == null) {
                // No local row: accept FUNDING (escrow announcement) or
                // FUNDED (late join); later states without a local row are
                // unreconstructible — ignore.
                return if (remoteStatus == EscrowStatus.FUNDING.name ||
                    remoteStatus == EscrowStatus.FUNDED.name
                ) remoteStatus else null
            }
            if (localStatus in TERMINAL) return null
            if (localStatus == remoteStatus) return null
            // A remote DISPUTE may open from any non-terminal state EXCEPT
            // FUNDING (2026-09-05): the deposit is either not yet broadcast
            // (nothing to arbitrate) or in flight (unconfirmed — the
            // arbitrator's resolution would spend a nonexistent output).
            // Mirrors EscrowService.canDisputeFromStatus; a stale/forged
            // FUNDING dispute from an older build must not flip the mirrored row.
            if (remoteStatus == EscrowStatus.DISPUTED.name) {
                return if (localStatus == EscrowStatus.FUNDING.name) null else remoteStatus
            }
            // Arbitration outcomes: a DISPUTED row may only close via the
            // arbitrator's RELEASED/REFUNDED (LXMF resolution message resolution, re-synced
            // as LXMF escrow_status by the party that applied it). Anything else
            // landing on DISPUTED (CANCELLED, FUNDED, ...) is dropped.
            if (localStatus == EscrowStatus.DISPUTED.name) {
                return if (remoteStatus == EscrowStatus.RELEASED.name ||
                    remoteStatus == EscrowStatus.REFUNDED.name
                ) remoteStatus else null
            }
            // Terminal outcomes (auto-cancel / auto-refund / dispute
            // resolution) may land from any non-terminal state — the
            // seller's sweep is the authority and the buyer must converge
            // (previously the buyer's row stayed FUNDING forever with an
            // expired countdown while the seller had already cancelled).
            if (remoteStatus == EscrowStatus.CANCELLED.name ||
                remoteStatus == EscrowStatus.REFUNDED.name
            ) return remoteStatus
            // Otherwise only strictly-forward happy-path moves are allowed.
            val order = listOf(
                EscrowStatus.FUNDING.name,
                EscrowStatus.FUNDED.name,
                EscrowStatus.SIGNED.name,
                EscrowStatus.PAYMENT_PENDING.name,
                EscrowStatus.RECEIPT_SENT.name,
                EscrowStatus.CONFIRMING.name,
                EscrowStatus.RELEASED.name
            )
            val li = order.indexOf(localStatus)
            val ri = order.indexOf(remoteStatus)
            if (li == -1 || ri == -1 || ri <= li) return null
            return remoteStatus
        }

        /**
         * F-2 (2026-09-13): only the true counterparty may move an escrow row. `buyer_peer_id` /
         * `seller_peer_id` travel in the message body and are attacker-controlled, so they can never
         * be the gate. For an existing row the sender must BE one of that row's parties (and not
         * ourselves); for a brand-new row the claims must name both the sender and the local
         * identity.
         */
        fun senderIsCounterparty(
            local: EscrowEntity?,
            senderPeerId: String,
            myPeerId: String,
            claimedBuyerPeerId: String,
            claimedSellerPeerId: String
        ): Boolean {
            if (senderPeerId.isBlank() || myPeerId.isBlank()) return false
            if (senderPeerId == myPeerId) return false
            if (local != null) {
                return senderPeerId == local.buyer_peer_id || senderPeerId == local.seller_peer_id
            }
            val claimsMe = claimedBuyerPeerId == myPeerId || claimedSellerPeerId == myPeerId
            val claimsSender = claimedBuyerPeerId == senderPeerId || claimedSellerPeerId == senderPeerId
            return claimsMe && claimsSender
        }

        private val ALLOWED_REMOTE = setOf(
            EscrowStatus.FUNDING.name,
            EscrowStatus.FUNDED.name,
            EscrowStatus.SIGNED.name,
            EscrowStatus.PAYMENT_PENDING.name,
            EscrowStatus.RECEIPT_SENT.name,
            EscrowStatus.CONFIRMING.name,
            EscrowStatus.RELEASED.name,
            EscrowStatus.DISPUTED.name,
            EscrowStatus.CANCELLED.name,
            EscrowStatus.REFUNDED.name
        )

        /**
         * C1d (2026-09-11): LARGE payloads travel over LXMF escrow_status as hex
         * STRINGS; the BLOB convention in this codebase is to store the hex TEXT
         * bytes (every writer does `hex.encodeToByteArray()`, every consumer
         * does `blob.toString(UTF_8)` → `hexToBytes`). Decoding here instead
         * stored RAW binary, so the buyer's signTransaction re-encoded mojibake
         * and bitcoinj died with "Claimed value length too large". Keep the wire
         * hex as text bytes — never hexToBytes() a payload destined for a BLOB.
         */
        fun psbtHexToBlob(hex: String): ByteArray = hex.encodeToByteArray()

        /**
         * F-3 (2026-09-13): who may write `psbt_unsigned`? The CREATOR built it, so a remote event
         * must never overwrite it — this field lacked the owner guard its siblings
         * funding_script_type/funding_address have, which let a peer swap the very payout tx the
         * seller later signed and broadcast. A mirror (the buyer) may adopt one, but only after the
         * output verdict passes (see [ingestEscrowStatus]).
         */
        fun shouldAdoptRemotePsbt(localIsCreator: Boolean, remoteHex: String?): Boolean =
            !localIsCreator && !remoteHex.isNullOrBlank()

        /**
         * B (2026-09-25): a remote redeem script is only adopted when the local
         * row has none AND the script passes [EscrowScriptGate] — it must be a
         * 2-of-3 with the official arbitrator key and hash to the advertised
         * funding address. A tampered peer can no longer plant a script.
         */
        fun shouldAdoptRemoteRedeemScript(
            localScript: String?,
            remoteScript: String?,
            fundingAddress: String?,
            fundingScriptType: String?,
            expectedTemplate: EscrowScriptTemplate?,
            net: NetworkParameters,
            arbPubKeyHex: String,
            expectedSellerPubKeyHex: String? = null,
            maturityFloorMs: Long? = null,
            expectedRoleKeyHex: String? = null,
        ): Boolean {
            if (!localScript.isNullOrBlank()) return false
            if (remoteScript.isNullOrBlank()) return false
            if (fundingAddress.isNullOrBlank()) return false
            return EscrowScriptGate.verify(
                redeemScriptHex = remoteScript,
                fundingAddress = fundingAddress,
                scriptType = fundingScriptType ?: "LEGACY",
                expectedArbPubKeyHex = arbPubKeyHex,
                net = net,
                expectedTemplate = expectedTemplate ?: EscrowScriptTemplate.MULTISIG_2OF3_V0,
                expectedSellerPubKeyHex = expectedSellerPubKeyHex,
                maturityFloorMs = maturityFloorMs,
                // H-1 (2026-12-17 audit): a remote script that does not commit
                // THIS device's role key is never adopted.
                expectedRoleKeyHex = expectedRoleKeyHex,
            ).ok
        }

        /**
         * 2026-09-26: a mirror row may only be created for an offer the LOCAL
         * device already has locked with the sender as its counterparty.
         * `matched_peer_id` is the party that TOOK the offer — on the buyer's
         * device that is the buyer itself (set by `claimOffer`), so
         * "sender == matched" is wrong and would drop the legitimate buyer
         * mirror. The sender must instead be the OTHER party relative to the
         * local identity. Without this gate any peer could plant a phantom
         * escrow row by claiming itself and us as the parties.
         */
        fun canCreateMirrorRow(
            offerCreatorPeerId: String?,
            offerMatchedPeerId: String?,
            offerStatus: String?,
            senderPeerId: String,
            myPeerId: String,
        ): Boolean {
            if (senderPeerId.isBlank() || myPeerId.isBlank()) return false
            val locked = offerStatus == com.neop2p.domain.model.OfferStatus.MATCHED.name ||
                offerStatus == com.neop2p.domain.model.OfferStatus.ESCROWED.name ||
                offerStatus == com.neop2p.domain.model.OfferStatus.COMPLETED.name
            if (!locked) return false
            // The sender must be the offer's counterparty to the local device:
            //   I am the matched (buyer) and the sender is the creator (seller), or
            //   I am the creator (seller) and the sender is the matched (buyer).
            return (offerCreatorPeerId == senderPeerId && offerMatchedPeerId == myPeerId) ||
                (offerMatchedPeerId == senderPeerId && offerCreatorPeerId == myPeerId)
        }
    }

    /** Starts the router's collector. Call exactly once from the orchestrator. */
    fun startListening(scope: CoroutineScope) {
        if (started) return
        started = true
        // Phase 4: escrow status events arrive via the orchestrator's LXMF
        // routing (ingestEscrowStatus is called directly) — no collector here.
    }

    /** Ingest one escrow_status event (content JSON) into the local escrow row. */
    suspend fun ingestEscrowStatus(
        obj: kotlinx.serialization.json.JsonObject,
        senderPeerId: String
    ) {
        try {
            val escrowId = obj["escrow_id"]?.jsonPrimitive?.content ?: return
            val remoteStatus = obj["status"]?.jsonPrimitive?.content ?: return
            val buyerPeerId = obj["buyer_peer_id"]?.jsonPrimitive?.content ?: ""
            val sellerPeerId = obj["seller_peer_id"]?.jsonPrimitive?.content ?: ""
            val myPeerId = identityManager.myPeerId()

            // C9 (Phase 1): a claimed redeem-script template must be one this
            // build knows. An unknown id means the counterparty runs a
            // different build — fail closed rather than advance an escrow whose
            // script this build cannot verify. (Null = legacy V0, unchanged.)
            val remoteTemplateId = obj["script_template"]?.jsonPrimitive?.content
            if (!remoteTemplateId.isNullOrBlank() &&
                EscrowScriptTemplate.fromId(remoteTemplateId) == null
            ) {
                Log.w(TAG, "Dropped escrow_status for $escrowId: unknown script template $remoteTemplateId")
                return
            }

            val local = escrowDao.getEscrowSync(escrowId)

            // F-2 (2026-09-13): sender authentication + counterparty binding. The claimed peer ids
            // in the body are attacker-controlled and can never be the gate.
            if (!senderIsCounterparty(local, senderPeerId, myPeerId, buyerPeerId, sellerPeerId)) {
                Log.w(TAG, "Dropped escrow_status for $escrowId: sender $senderPeerId is not the counterparty")
                return
            }

            // Party gate: only escrows involving the local identity.
            if (buyerPeerId != myPeerId && sellerPeerId != myPeerId) return

            // F-2 (2026-09-13): the creator owns the row. Derive this from the
            // LOCAL row when it exists — the message's claimed peer ids are
            // attacker-controlled and must never decide who the creator is.
            val localIsCreator = (local?.seller_peer_id ?: sellerPeerId) == myPeerId
            val effective = applyRemoteStatus(local?.status, remoteStatus, localIsCreator)
            // The seller's real creation time (carried since 2026-08-27) —
            // the buyer's mirrored row must use it, not its own ingest time,
            // or the funding countdown is wrong on the buyer side.
            val remoteCreatedAt = obj["created_at"]?.jsonPrimitive?.content?.toLongOrNull()
            // The CREATOR (seller) owns the funding type/address fields: the
            // buyer's mirrored row echoes them back on every publish, and a
            // stale mirror value must never overwrite the owner's. Only the
            // mirror side adopts these from the remote. (C1d 2026-09-11: a
            // stale LEGACY echo flipped the seller's SEGWIT row and every
            // broadcast died "Witness requires empty scriptSig".)
            // localIsCreator is hoisted above applyRemoteStatus (F-2).

            if (local == null) {
                // FUNDING announcements (and late FUNDED joins) create the row.
                if (effective == null) return
                // No local row: build a minimal one from the event fields so
                // the buyer (who never creates the row) gets a status screen.
                val offerId = obj["offer_id"]?.jsonPrimitive?.content ?: return
                val localOffer = offerDao.getOfferSync(offerId)
                val offerLockedAt = localOffer?.locked_at
                if (!canCreateMirrorRow(
                        localOffer?.creator_peer_id,
                        localOffer?.matched_peer_id,
                        localOffer?.status,
                        senderPeerId,
                        myPeerId,
                    )
                ) {
                    Log.w(TAG, "Dropped escrow_status row-create for $escrowId: offer $offerId is not matched to $senderPeerId")
                    return
                }
                val entity = EscrowEntity(
                    escrow_id = escrowId,
                    offer_id = offerId,
                    type = "ON_CHAIN",
                    funding_address = obj["funding_address"]?.jsonPrimitive?.content,
                    funding_script_type = obj["funding_script_type"]?.jsonPrimitive?.content ?: "LEGACY",
                    deposit_amount_sats = obj["deposit_sats"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                    trade_amount_sats = obj["trade_sats"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                    fee_amount_sats = 0L,
                    fee_address = "",
                    buyer_peer_id = buyerPeerId,
                    seller_peer_id = sellerPeerId,
                    buyer_pubkey_hex = obj["buyer_pubkey_hex"]?.jsonPrimitive?.content,
                    seller_pubkey_hex = obj["seller_pubkey_hex"]?.jsonPrimitive?.content,
                    status = effective,
                    created_at = remoteCreatedAt ?: System.currentTimeMillis(),
                    buyer_btc_address = obj["buyer_btc_address"]?.jsonPrimitive?.content,
                    funded_at = obj["funded_at"]?.jsonPrimitive?.content?.toLongOrNull(),
                    paid_at = obj["paid_at"]?.jsonPrimitive?.content?.toLongOrNull(),
                    receipt_reference = obj["receipt_reference"]?.jsonPrimitive?.content,
                    receipt_sent_at = obj["receipt_sent_at"]?.jsonPrimitive?.content?.toLongOrNull(),
                    funding_tx_id = obj["funding_tx_id"]?.jsonPrimitive?.content,
                    funding_vout = obj["funding_vout"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                    payout_tx_id = obj["payout_tx_id"]?.jsonPrimitive?.content,
                    refund_destination = obj["refund_destination"]?.jsonPrimitive?.content,
                    seller_refund_address = obj["seller_refund_address"]?.jsonPrimitive?.content,
                    seller_refund_attestation = obj["seller_refund_attestation"]?.jsonPrimitive?.content,
                    buyer_address_attestation = obj["buyer_address_attestation"]?.jsonPrimitive?.content,
                    redeem_script_hex = obj["redeem_script_hex"]?.jsonPrimitive?.content?.takeIf {
                        shouldAdoptRemoteRedeemScript(
                            localScript = null,
                            remoteScript = it,
                            fundingAddress = obj["funding_address"]?.jsonPrimitive?.content,
                            fundingScriptType = obj["funding_script_type"]?.jsonPrimitive?.content,
                            expectedTemplate = EscrowScriptTemplate.fromId(remoteTemplateId),
                            net = escrowService.networkParameters(),
                            arbPubKeyHex = NeoP2PConfig.ARBITRATOR_PUBKEY,
                            expectedSellerPubKeyHex = obj["seller_pubkey_hex"]?.jsonPrimitive?.content,
                            maturityFloorMs = offerLockedAt,
                            // H-1: the mirror adopts a script only when it
                            // commits this device's own key.
                            expectedRoleKeyHex = identityManager.getBitcoinPubKeyHex(),
                        )
                    },
                    funded_amount_sats = obj["funded_amount_sats"]?.jsonPrimitive?.content?.toLongOrNull(),
                    disputed_at = obj["disputed_at"]?.jsonPrimitive?.content?.toLongOrNull(),
                    // C9 (Phase 1): adopt the template + maturity so the
                    // mirror's script gate and recovery view use the real
                    // script shape.
                    script_template = remoteTemplateId,
                    cltv_locktime = obj["cltv_locktime"]?.jsonPrimitive?.content?.toLongOrNull()
                )
                escrowDao.upsert(entity)
                Log.d(TAG, "Created remote escrow $escrowId status=$effective")
                return
            }

            // Existing row: advance status + refresh mutable fields (never
            // signatures / psbt / arbitrator fields). Same-status events
            // (e.g. FUNDING re-published WITH the funding txid) keep the
            // status but still refresh the mutable fields — otherwise the
            // buyer's row would never learn the txid and would stay
            // "Pending / waiting for deposit" forever.
            val updated = local.copy(
                status = effective ?: local.status,
                // Always adopt the remote creation time when present. The
                // seller publishes its own row's created_at, so for the
                // seller's row this is a no-op; for the buyer's mirrored row
                // it heals a wrong deadline (single-key model: the old
                // `seller_peer_id == myPeerId` guard matched on the buyer's
                // device too, so a stale ingest-time created_at was never
                // corrected and the funding countdown stayed wrong forever).
                created_at = remoteCreatedAt ?: local.created_at,
                // C1d (2026-09-11): adopt the funding script type (and the
                // funding address) on EVERY refresh, not just row creation.
                // The seller can switch P2SH↔P2WSH while FUNDING; a mirrored
                // row that pins the pre-switch type makes the buyer sign the
                // payout with the WRONG sighash scheme (legacy vs BIP-143) —
                // the seller then rejects the signature and the release can
                // never assemble. Same class of staleness for the address.
                // OWNER-GUARDED: only the mirror side adopts; the creator's
                // own row is never overwritten by a buyer echo.
                funding_script_type = mergeCreatorOwned(
                    obj["funding_script_type"]?.jsonPrimitive?.content, local.funding_script_type, localIsCreator
                ) ?: local.funding_script_type,
                funding_address = mergeCreatorOwned(
                    obj["funding_address"]?.jsonPrimitive?.content, local.funding_address, localIsCreator
                ),
                funding_tx_id = mergeRemoteField(obj["funding_tx_id"]?.jsonPrimitive?.content, local.funding_tx_id),
                // M-3 (2026-12-17 audit): creator-owned like its siblings —
                // a remote echo must never flip the row's recorded vout.
                funding_vout = mergeCreatorOwnedLong(
                    obj["funding_vout"]?.jsonPrimitive?.content, local.funding_vout, localIsCreator
                ),
                // Creator-owned economy fields (2026-09-27): the seller can
                // re-estimate the network fee or switch funding type while
                // FUNDING, which changes deposit_sats + trade_sats alongside
                // funding_address. A mirror that pins the creation-time deposit
                // goes stale and the buyer's on-chain funding check then
                // demands more than the seller actually deposited — markPaid
                // fails "deposit not found on-chain" though it is fully funded.
                deposit_amount_sats = mergeCreatorOwnedLong(
                    obj["deposit_sats"]?.jsonPrimitive?.content, local.deposit_amount_sats, localIsCreator
                ),
                trade_amount_sats = mergeCreatorOwnedLong(
                    obj["trade_sats"]?.jsonPrimitive?.content, local.trade_amount_sats, localIsCreator
                ),
                payout_tx_id = mergeRemoteField(obj["payout_tx_id"]?.jsonPrimitive?.content, local.payout_tx_id),
                funded_at = obj["funded_at"]?.jsonPrimitive?.content?.toLongOrNull() ?: local.funded_at,
                paid_at = obj["paid_at"]?.jsonPrimitive?.content?.toLongOrNull() ?: local.paid_at,
                receipt_reference = mergeRemoteField(obj["receipt_reference"]?.jsonPrimitive?.content, local.receipt_reference),
                receipt_sent_at = obj["receipt_sent_at"]?.jsonPrimitive?.content?.toLongOrNull() ?: local.receipt_sent_at,
                buyer_btc_address = mergeMirrorOwned(
                    obj["buyer_btc_address"]?.jsonPrimitive?.content, local.buyer_btc_address, localIsCreator
                ),
                refund_destination = mergeOnce(
                    obj["refund_destination"]?.jsonPrimitive?.content, local.refund_destination
                ),
                seller_refund_address = mergeCreatorOwned(
                    obj["seller_refund_address"]?.jsonPrimitive?.content, local.seller_refund_address, localIsCreator
                ),
                // F2: adopt the role attestations when the remote carries them;
                // never downgrade an existing local value to null on a partial
                // refresh (older counterparties omit the fields entirely).
                seller_refund_attestation = mergeCreatorOwned(
                    obj["seller_refund_attestation"]?.jsonPrimitive?.content, local.seller_refund_attestation, localIsCreator
                ),
                buyer_address_attestation = mergeMirrorOwned(
                    obj["buyer_address_attestation"]?.jsonPrimitive?.content, local.buyer_address_attestation, localIsCreator
                ),
                // Never overwrite a local redeem script with a remote blank,
                // but adopt the remote one when the local row lacks it (the
                // buyer's mirror needs it to apply arbitration resolutions).
                // B (2026-09-25): adopt ONLY when it passes EscrowScriptGate —
                // a tampered peer can no longer plant a script.
                redeem_script_hex = if (shouldAdoptRemoteRedeemScript(
                        localScript = local.redeem_script_hex,
                        remoteScript = obj["redeem_script_hex"]?.jsonPrimitive?.content,
                        fundingAddress = local.funding_address,
                        fundingScriptType = local.funding_script_type,
                        expectedTemplate = EscrowScriptTemplate.fromId(local.script_template),
                        net = escrowService.networkParameters(),
                        arbPubKeyHex = NeoP2PConfig.ARBITRATOR_PUBKEY,
                        expectedSellerPubKeyHex = local.seller_pubkey_hex,
                        maturityFloorMs = EscrowCltvGate.trustedMaturityFloorMs(
                            offerDao.getOfferSync(local.offer_id)?.locked_at,
                            local.created_at,
                            localIsCreator,
                        ),
                        // H-1: refresh adopts a script only when it commits
                        // this device's own key.
                        expectedRoleKeyHex = identityManager.getBitcoinPubKeyHex(),
                    )
                ) obj["redeem_script_hex"]?.jsonPrimitive?.content else local.redeem_script_hex,
                funded_amount_sats = obj["funded_amount_sats"]?.jsonPrimitive?.content?.toLongOrNull()
                    ?: local.funded_amount_sats,
                // F-1/D1 (2026-09-13): adopt the dispute timestamp so the
                // mirror can render the dispute age; never clear a set value.
                disputed_at = obj["disputed_at"]?.jsonPrimitive?.content?.toLongOrNull()
                    ?: local.disputed_at,
                // C9 (Phase 1): the creator owns the template + maturity (fixed
                // at creation); a mirror adopts them from the remote. Never let
                // a remote echo flip the owner's row.
                script_template = mergeCreatorOwned(remoteTemplateId, local.script_template, localIsCreator),
                cltv_locktime = obj["cltv_locktime"]?.jsonPrimitive?.content?.let { remote ->
                    mergeCreatorOwned(remote, local.cltv_locktime?.toString(), localIsCreator)?.toLongOrNull()
                } ?: local.cltv_locktime,
                // C1d: adopt the unsigned payout tx so the BUYER can sign it
                // (the buyer's mirrored row otherwise never has it). F-3
                // (2026-09-13): OWNER-GUARDED — the creator never adopts a
                // remote psbt, and a mirror adopts one only when it passes the
                // local payout-destination verdict, so a peer can no longer
                // swap the tx the seller signs and broadcasts.
                psbt_unsigned = run {
                    val remoteHex = obj["psbt_hex"]?.jsonPrimitive?.content
                    val acceptable = shouldAdoptRemotePsbt(localIsCreator, remoteHex) && runCatching {
                        val candidateTx = com.neop2p.data.escrow.EscrowCodec.parseTx(remoteHex!!)
                        val destinationsOk = ReleaseIntegrity.verdict(
                            ReleaseIntegrity.Arguments(
                                buyerBtcAddress = local.buyer_btc_address,
                                buyerPubkeyHex = local.buyer_pubkey_hex,
                                buyerAddressAttestation = local.buyer_address_attestation,
                                offerId = local.offer_id,
                                redeemScriptHex = local.redeem_script_hex,
                                feeWalletAddress = NeoP2PConfig.FEE_WALLET_ADDRESS,
                                sellerRefundAddress = local.seller_refund_address,
                                tradeSats = local.trade_amount_sats,
                                tx = candidateTx,
                                net = escrowService.networkParameters()
                            )
                        ).ok
                        // M-3 (2026-12-17 audit): the adopted psbt must spend
                        // THIS row's funding output — never any other outpoint.
                        val inputOk = ResolutionGuard.verifyInput(
                            candidateTx, local.funding_tx_id, local.funding_vout
                        ).ok
                        destinationsOk && inputOk
                    }.getOrDefault(false)
                    if (acceptable) {
                        psbtHexToBlob(remoteHex!!)
                    } else {
                        if (!localIsCreator && !remoteHex.isNullOrBlank()) {
                            Log.w(TAG, "Dropped remote psbt for $escrowId: failed the payout input/destination verdict")
                        }
                        local.psbt_unsigned
                    }
                },
                // C1d: the buyer's payout signature is VERIFIED and stored by
                // P2POrchestrator → EscrowService.storeBuyerSignature (checks
                // buyer_pubkey_hex + DER shape + full crypto verify). This raw
                // mirror is REMOVED (2026-09-11): it persisted an unverified
                // signature into the row, which would let a forged sig poison
                // the release — and it raced the verified store. The verified
                // upsert below is the single source of truth.
                buyer_signature = local.buyer_signature
            )
            escrowDao.upsert(updated)

            // Only a real transition fires the user-facing notification;
            // same-status refreshes (txid updates) are silent.
            if (effective != null) {
                escrowService.emitRemoteTransition(escrowId, effective)
            } else if (local.funding_tx_id != updated.funding_tx_id) {
                // Same-status event that carried a NEW funding txid (seller
                // bound the deposit but it is not confirmed yet): reload the
                // counterparty's open screen so it flips from "Waiting for
                // deposit" to "In progress / waiting for confirmation".
                // Status "funding_txid" is unmapped in the orchestrator, so
                // no notification is fired.
                escrowService.emitRemoteTransition(escrowId, "funding_txid")
            }

            Log.d(TAG, "Applied remote escrow $escrowId ${local.status}→${effective ?: local.status}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to ingest escrow status: ${e.message}")
        }
    }

    @Volatile
    private var started = false
}
