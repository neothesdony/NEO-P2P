package com.neop2p.data.p2p.routing

import com.neop2p.data.local.dao.ChatMessageDao
import com.neop2p.data.local.entity.ChatMessageEntity
import com.neop2p.data.p2p.ChatDeliveryStatus
import com.neop2p.data.p2p.ChatDeliveryStatusReducer
import com.neop2p.data.p2p.ChatDeliveryToken
import com.neop2p.data.p2p.IdentityManager
import com.neop2p.data.p2p.SignalProtocol
import com.neop2p.data.p2p.protocol.AppMessage
import com.neop2p.data.p2p.protocol.EnvelopeCodec
import com.neop2p.data.p2p.queue.OfflineQueue
import com.neop2p.ui.screens.chat.ChatMessage
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ChatRouter @Inject constructor(
    private val signal: SignalProtocol,
    private val queue: OfflineQueue,
    private val chatMessageDao: ChatMessageDao,
    private val offerDao: com.neop2p.data.local.dao.OfferDao,
    private val rnsTransport: com.neop2p.data.p2p.RnsTransport,
    private val identityManager: IdentityManager
) {
    companion object {
        private const val TAG = "ChatRouter"
        /** How long to wait for the pre-key handshake to complete before giving up. */
        private const val HANDSHAKE_TIMEOUT_MS = 5_000L
        /** Poll interval while waiting for the peer's pre-key bundle. */
        private const val HANDSHAKE_POLL_MS = 100L
    }
    /** Offer ids whose payment details were already shared this process run. */
    private val paymentDetailsShared = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** A decrypted inbound chat, with the offer it belongs to. */
    data class IncomingChat(
        val fromPeerId: String,
        val offerId: String,
        val plaintext: ByteArray
    )

    // Notification signal for inbound chat. The offer id rides along so
    // notifications group per conversation and deep-link to the right thread.
    private val _incomingChats = MutableSharedFlow<IncomingChat>(replay = 0)
    val incomingChats: SharedFlow<IncomingChat> = _incomingChats.asSharedFlow()

    private val deliveryMutex = kotlinx.coroutines.sync.Mutex()

    /** Apply an emitted delivery status to the persisted row, monotonically. */
    suspend fun applyDeliveryStatus(token: String, incomingWire: String) {
        val incoming = ChatDeliveryStatus.fromWire(incomingWire) ?: return
        deliveryMutex.withLock {
            val current = chatMessageDao.getById(token)?.delivery_status
                ?.let { ChatDeliveryStatus.fromWire(it) }
                ?: ChatDeliveryStatus.PENDING
            val next = ChatDeliveryStatusReducer.apply(current, incoming)
            if (next.wire != current.wire) chatMessageDao.updateDeliveryStatus(token, next.wire)
        }
    }
    /**
     * Encrypt the message, persist it to the offline queue for offline/relay
     * reliability, then immediately attempt a live delivery over the transport.
     *
     * If the peer is reachable the queued row is drained (deleted) on success;
     * if the peer is offline, the row stays in the offline queue and is drained
     * later by [P2POrchestrator] when the peer comes online. This fixes the bug
     * where messages to an already-known peer were enqueued but never drained
     * (no new peer-online event fired to trigger the drain), so chat silently
     * never reached the counterparty.
     */
    suspend fun sendText(peerId: String, offerId: String, plaintext: ByteArray): Result<Boolean> {
        var delivered = false
        return encryptWithHandshake(peerId, offerId, plaintext)
            .onSuccess { ct ->
                val token = ChatDeliveryToken.of(ct)
                val myPeerId = runCatching { identityManager.getOrCreateIdentity().peerId }.getOrDefault("")
                chatMessageDao.insert(
                    ChatMessageFactory.outboundText(token, offerId, myPeerId, ct, plaintext, System.currentTimeMillis())
                )
                val msg = AppMessage.Chat(peerId, offerId, ct)
                queue.send(peerId, msg)
                // Try to deliver right away; if the peer is offline, drainFor
                // returns false, the row stays queued, and the drain path retries.
                queue.drainFor(peerId) { pending ->
                    val env = EnvelopeCodec.encode(pending)
                    // LXMF DIRECT delivery once the peer has announced. Chat
                    // rows carry their ciphertext-derived token so the LXMF
                    // delivery callback can update the persisted row.
                    val tokenForPending = (pending as? AppMessage.Chat)?.let { ChatDeliveryToken.of(it.ciphertext) }
                    val ok = if (tokenForPending != null) {
                        rnsTransport.sendTracked(peerId, env.data, env.type, tokenForPending).isSuccess
                    } else {
                        rnsTransport.send(peerId, env.data, env.type).isSuccess
                    }
                    if (ok) delivered = true
                    ok
                }
            }
            // true = delivered live (peer reachable), false = queued for later
            // (peer offline). The caller shows "✓ Terkirim" vs "Menunggu rekan online".
            .map { delivered }
    }

    /**
     * Encrypt [plaintext] for [peerId], auto-establishing the E2EE session
     * when none is stored. The handshake used to run ONLY when the chat
     * screen was opened, so any E2EE send from outside chat (payment-details
     * auto-share, receipt, receipt-reject) failed with "No E2EE session —
     * exchange pre-key bundles first" and no way to exchange them. The peer's
     * PreKeyRequest handler replies with their bundle; our PreKeyBundle
     * handler stores the key in SQLCipher. Poll hasStoredSession (race-free —
     * the sessionEstablished flow has replay=0 and can be missed between the
     * request send and the subscription) for up to [HANDSHAKE_TIMEOUT_MS],
     * then retry the encrypt once.
     */
    private suspend fun encryptWithHandshake(peerId: String, offerId: String, plaintext: ByteArray): Result<ByteArray> =
        signal.encrypt(peerId, offerId, plaintext)
            .recoverCatching { err ->
                val message = err.message ?: ""
                if (!message.contains("No E2EE session") && !message.contains("No sending chain")) throw err
                android.util.Log.w(TAG, "E2EE send to $peerId broken ($message) — resetting session and re-handshaking")
                // F5 (2026-12-17): a session whose send chain never materialised
                // (responder side that never received a ratchet_init, or 0/0
                // orphan residue from an aborted handshake) is unusable for
                // sending forever — the peer's ratchet_init will never arrive
                // because the peer holds its own stale/orphaned state. Drop it
                // and run a clean handshake instead of waiting. Sessions with a
                // live send chain never reach this path.
                signal.resetOrphanedSession(peerId)
                val request = EnvelopeCodec.encode(AppMessage.PreKeyRequest(peerId))
                rnsTransport.send(peerId, request.data, request.type)
                val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    if (signal.hasStoredSession(peerId)) break
                    delay(HANDSHAKE_POLL_MS)
                }
                signal.encrypt(peerId, offerId, plaintext).getOrThrow()
            }

    /**
     * Send a file over LXMF (auto-Resource for >319B), then persist a placeholder
     * message so both sides have a record. Returns the persisted message.
     *
     * The bytes are E2EE-encrypted with [encryptWithHandshake] and framed with
     * [ChatFileEnvelope] before they hit the wire — a file attachment gets the
     * same confidentiality as chat text. The LOCAL row keeps the plaintext for
     * the sender's own bubble (the DB is SQLCipher-encrypted at rest).
     *
     * Both peers must run this build: a legacy receiver sees the framed bytes
     * as an opaque blob (there is deliberately no raw-bytes fallback).
     */
    suspend fun sendFile(
        peerId: String,
        offerId: String,
        fileName: String,
        data: ByteArray
    ): Result<ChatMessage> {
        if (!ChatAttachmentPolicy.allows(data.size)) {
            return Result.failure(
                IllegalArgumentException(
                    "Attachment ${data.size} bytes exceeds the ${ChatAttachmentPolicy.MAX_BYTES}-byte cap"
                )
            )
        }
        val ciphertext = encryptWithHandshake(peerId, offerId, data).getOrElse { return Result.failure(it) }
        val wrapped = ChatFileEnvelope.wrap(ciphertext)
        val rnsOk = rnsTransport.sendFile(peerId, fileName, wrapped).isSuccess
        if (!rnsOk) return Result.failure(Exception("LXMF file send failed"))
        val entity = ChatMessageFactory.outboundFile(
            messageId = UUID.randomUUID().toString(),
            offerId = offerId,
            peerId = peerId,
            sentAt = System.currentTimeMillis(),
            fileAttachment = data,
            plaintext = data
        )
        chatMessageDao.insert(entity)
        return Result.success(
            ChatMessage(
                messageId = entity.message_id,
                offerId = entity.offer_id,
                senderPeerId = entity.sender_peer_id,
                senderNickname = "",
                text = ChatMessageFactory.fileLabel(fileName, data.size),
                timestamp = entity.sent_at,
                isRead = entity.is_read,
                fileAttachment = true
            )
        )
    }

    suspend fun receiveChat(msg: AppMessage.Chat): Result<Unit> {
        // 2026-09-24: only a party to the offer may write into its thread.
        // Without this, any peer with a verified RNS binding could open an
        // E2EE session and overwrite trade_offers.payment_details for an
        // arbitrary offerId (redirecting the buyer's fiat to the attacker),
        // or inject arbitrary text into another trade's thread.
        val offer = offerDao.getOfferSync(msg.offerId)
        if (offer == null ||
            !ChatIngestGate.mayIngest(msg.from, offer.creator_peer_id, offer.matched_peer_id)
        ) {
            android.util.Log.w("ChatRouter", "Dropping chat for ${msg.offerId} from non-party ${msg.from}")
            return Result.success(Unit)
        }
        android.util.Log.d("ChatRouter", "receiveChat: ciphertext=${msg.ciphertext.size} bytes from ${msg.from} offer=${msg.offerId} hex=${msg.ciphertext.take(24).joinToString("") { "%02x".format(it) }}")
        // Relay-replay dedup: relays re-send every stored event on each
        // (re)connect (NIP-01 REQ replay). A message that was already
        // processed must NOT be decrypted/persisted/notified again — the
        // ciphertext is unique per plaintext+session, so an exact match in
        // chat_messages means "seen already" (the old empty payment envelope
        // was being re-delivered on every reconnect). Persisted BEFORE the
        // decryption work so a crash mid-handling can't re-trigger it.
        if (chatMessageDao.countByCiphertext(msg.ciphertext) > 0) {
            android.util.Log.d("ChatRouter", "Dropped replay chat from ${msg.from} (ciphertext already seen)")
            return Result.success(Unit)
        }
        return signal.handleIncomingMessage(msg.from, msg.offerId, msg.ciphertext)
            .onSuccess { decrypted ->
                val plain = decrypted.plaintext.toString(Charsets.UTF_8)
                android.util.Log.i("ChatRouter", "Inbound chat from ${msg.from}: ${plain.length} bytes, isPaymentDetails=${isPaymentDetailsPayload(plain)}")
                // Structured payment-details envelopes are NOT chat: they are
                // rendered from the offer row (escrow screen), never from chat
                // history. Skipping the insert keeps a backlog flush (or relay
                // replay) from spamming chat with machine payloads.
                if (isPaymentDetailsPayload(plain)) {
                    persistInboundPaymentDetails(msg.offerId, plain, msg.from)
                } else {
                    chatMessageDao.insert(
                        ChatMessageFactory.inbound(
                            messageId = UUID.randomUUID().toString(),
                            offerId = msg.offerId,
                            fromPeerId = msg.from,
                            ciphertext = msg.ciphertext,
                            plaintext = decrypted.plaintext,
                            sentAt = System.currentTimeMillis()
                        )
                    )
                    _incomingChats.emit(IncomingChat(msg.from, msg.offerId, decrypted.plaintext))
                }
            }
            .onFailure { err ->
                // F5 (2026-12-17, corrected 2026-12-19): recover a broken
                // session. A responder whose ratchet_init never arrived has
                // no sending chain and is orphaned; a live session that fails
                // AEAD authentication is equally unrecoverable under the same
                // chain. Drop it and request a fresh handshake. Only an AEAD
                // tag failure qualifies for the live-session path — replay
                // rejections and malformed envelopes must not nuke a session.
                android.util.Log.w(TAG, "Inbound decrypt failed for ${msg.from}: ${err.message}")
                val orphaned = signal.resetOrphanedSession(msg.from)
                val desynced = !orphaned &&
                    err is org.bouncycastle.crypto.InvalidCipherTextException &&
                    signal.resetDesyncedSession(msg.from)
                if (orphaned || desynced) {
                    val request = EnvelopeCodec.encode(AppMessage.PreKeyRequest(msg.from))
                    rnsTransport.send(msg.from, request.data, request.type)
                    android.util.Log.w(
                        TAG,
                        (if (orphaned) "Orphaned" else "Desynced") +
                            " session for ${msg.from} dropped — pre-key bundle re-requested"
                    )
                }
            }
            .map { Unit }
    }

    /**
     * Load persisted chat history for an offer from the locally stored
     * plaintext. A double ratchet cannot re-derive old message keys, so history
     * MUST NOT be decrypted from ciphertext on reload.
     */
    suspend fun loadHistory(offerId: String): List<ChatMessage> {
        val entities = chatMessageDao.getMessagesSync(offerId)
        return entities.mapNotNull { entity -> toChatMessage(entity) }
    }

    fun observeHistory(offerId: String): kotlinx.coroutines.flow.Flow<List<ChatMessage>> =
        chatMessageDao.getMessages(offerId).map { rows ->
            rows.mapNotNull { toChatMessage(it) }
        }.flowOn(kotlinx.coroutines.Dispatchers.IO)

    private fun toChatMessage(entity: ChatMessageEntity): ChatMessage? {
        val plaintext = entity.plaintext
        val text = if (entity.file_attachment != null) {
            "[File attachment, ${entity.file_attachment.size} bytes]"
        } else {
            plaintext?.toString(Charsets.UTF_8) ?: "[encrypted — session unavailable]"
        }
        // Structured payment-details envelopes are NOT chat messages — the
        // bank card renders from the offer row (escrow detail screen).
        // Skip them in history so old machine rows (persisted by earlier
        // builds before the skip-insert fix) never appear as cards.
        val plainText = plaintext?.toString(Charsets.UTF_8)
        if (plainText != null && isPaymentDetailsPayload(plainText)) return null
        val receipt = plainText?.let { parsePaymentReceiptPayload(it) }
        val reject = plainText?.let { parsePaymentReceiptRejectPayload(it) }
        return ChatMessage(
            messageId = entity.message_id,
            offerId = entity.offer_id,
            senderPeerId = entity.sender_peer_id,
            senderNickname = "",
            // Structured receipts/rejects render as a card, not raw JSON.
            text = if (receipt != null || reject != null) "" else text,
            timestamp = entity.sent_at,
            isRead = entity.is_read,
            fileAttachment = entity.file_attachment != null,
            paymentReceipt = receipt,
            paymentReject = reject,
            deliveryStatus = entity.delivery_status,
        )
    }

    /**
     * Auto-share the seller's bank details with the buyer over E2EE chat the
     * moment the escrow becomes FUNDED. Best-effort + once per offer per
     * process run: if the peer is offline the message stays in the offline
     * queue and drains when they reconnect; a failed/no-session send must
     * never block or crash the caller (the buyer can re-request via the chat
     * screen's manual button).
     */
    /**
     * F2 (2026-12-17): start the two-shot handshake ourselves when no E2EE
     * session exists yet. The share paths only encrypt (which fails with
     * "No sending chain yet — waiting for peer ratchet_init") and waited for
     * the peer to open chat first — a buyer that never opened chat never saw
     * the bank details. Requesting the peer's pre-key bundle lets the
     * peerId-order initiator complete the handshake and fire its ratchet_init,
     * unblocking this device's sending chain; the 60 s retry sweep re-attempts
     * the share once the session exists. Returns true when the session is
     * ready to encrypt.
     */
    private suspend fun handshakeReady(peerId: String): Boolean {
        if (signal.hasStoredSession(peerId)) return true
        runCatching {
            rnsTransport.send(
                peerId,
                EnvelopeCodec.encode(AppMessage.PreKeyRequest(peerId)).data,
                "pre_key_request"
            )
            android.util.Log.d(TAG, "Payment-details share: no E2EE session yet — sent pre_key_request to $peerId")
        }.onFailure {
            android.util.Log.w(TAG, "Payment-details share: pre_key_request to $peerId failed: ${it.message}")
        }
        return false
    }

    suspend fun autoSharePaymentDetails(
        peerId: String,
        offerId: String,
        details: Map<String, com.neop2p.domain.model.PaymentDetails>
    ) {
        if (details.isEmpty()) return
        // Mark shared ONLY after a successful encrypt — otherwise a failed
        // send (session not yet established) would permanently skip the
        // share, and the buyer would never see the bank details.
        if (paymentDetailsShared.contains(offerId)) return
        if (!handshakeReady(peerId)) return
        sendPaymentDetails(peerId, offerId, details) {
            paymentDetailsShared.add(offerId)
            android.util.Log.d("ChatRouter", "Auto-shared payment details for offer $offerId")
        }
    }

    /**
     * Re-send payment details on the periodic sweep, bypassing the in-memory
     * dedup. The relay's "send" is fire-and-forget: the frame write succeeds
     * even when the peer is offline, the drain row is deleted, and the message
     * is lost. Re-encrypting (fresh nonce) + re-queuing every sweep guarantees
     * eventual delivery; the buyer dedups by content, so no chat spam.
     */
    suspend fun resendPaymentDetails(
        peerId: String,
        offerId: String,
        details: Map<String, com.neop2p.domain.model.PaymentDetails>
    ) {
        if (details.isEmpty()) return
        // Purge any stale queued chat rows for this peer before re-queueing:
        // over hours of broken builds the FIFO queue accumulated garbage
        // envelopes that drain ONE per sweep — the fresh message behind them
        // starves. The current offer's details supersede all older rows.
        queue.purgeChatFor(peerId)
        if (!handshakeReady(peerId)) return
        sendPaymentDetails(peerId, offerId, details) {
            android.util.Log.d("ChatRouter", "Re-sent payment details for offer $offerId (sweep)")
        }
    }

    private suspend fun sendPaymentDetails(
        peerId: String,
        offerId: String,
        details: Map<String, com.neop2p.domain.model.PaymentDetails>,
        onSent: () -> Unit
    ) {
        val payload = paymentDetailsPayload(details)
        android.util.Log.d(TAG, "Auto-share payload for $offerId: ${payload.length} bytes, methods=${details.keys}, nonEmpty=${details.values.count { it.accountNumber.isNotBlank() }}/=${details.size}")
        encryptWithHandshake(peerId, offerId, payload.toByteArray(Charsets.UTF_8))
            .onSuccess { ct ->
                val msg = AppMessage.Chat(peerId, offerId, ct)
                queue.send(peerId, msg)
                queue.drainFor(peerId) { pending ->
                    val env = EnvelopeCodec.encode(pending)
                    rnsTransport.send(peerId, env.data, env.type).isSuccess
                }
                onSent()
            }
            .onFailure {
                android.util.Log.w("ChatRouter", "Auto-share payment details skipped (will retry): ${it.message}")
            }
    }

    /**
     * Persist an inbound payment-details envelope into the local offer row so
     * the BUYER's escrow detail screen can render the bank card without
     * needing the chat to be open. The payload arrived over E2EE chat (never
     * from the public relay), so storing it is consistent with P0-1. Returns
     * true when the offer row was updated.
     *
     * 2026-09-24: [senderPeerId] must be a party to the offer (creator or
     * matched peer) — otherwise any verified peer could overwrite the stored
     * bank account for an arbitrary offer and redirect the buyer's fiat.
     */
    suspend fun persistInboundPaymentDetails(offerId: String, plain: String, senderPeerId: String): Boolean {
        if (!isPaymentDetailsPayload(plain)) return false
        return runCatching {
            val entity = offerDao.getOfferSync(offerId) ?: return@runCatching false
            val parsed = inboundPaymentDetailsToPersist(
                creatorPeerId = entity.creator_peer_id,
                matchedPeerId = entity.matched_peer_id,
                plain = plain,
                senderPeerId = senderPeerId
            ) ?: run {
                android.util.Log.w("ChatRouter", "Refusing inbound payment details for $offerId from $senderPeerId")
                return@runCatching false
            }
            android.util.Log.i("ChatRouter", "Inbound payment details for $offerId: payload=${plain.length} bytes, methods=${parsed.keys}, nonEmpty=${parsed.values.count { it.accountNumber.isNotBlank() }}/=${parsed.size}")
            offerDao.upsert(
                entity.copy(
                    payment_details = com.neop2p.data.local.toPaymentDetailsJson(parsed.toMap())
                )
            )
            android.util.Log.i("ChatRouter", "Persisted inbound payment details for offer $offerId")
            true
        }.getOrDefault(false)
    }

    /**
     * Send a structured payment receipt (text card + optional E2EE image) to
     * the peer. Reuses [sendText], which E2EE-encrypts via [SignalProtocol]
     * before the message is queued/relayed — no new crypto path.
     */
    suspend fun sendReceiptMessage(
        offerId: String,
        peerId: String,
        payload: PaymentReceiptPayload
    ): Result<Boolean> = sendText(peerId, offerId, payload.toJson().toByteArray(Charsets.UTF_8))

    /**
     * Send a structured payment-receipt REJECTION to the peer over E2EE chat.
     * The escrow status does NOT change (release gate untouched — only
     * confirmReceipt releases); the rejection is advisory evidence in the
     * thread so the buyer can see WHY and resubmit or dispute.
     */
    suspend fun sendRejectMessage(
        offerId: String,
        peerId: String,
        payload: PaymentReceiptRejectPayload
    ): Result<Boolean> = sendText(peerId, offerId, payload.toJson().toByteArray(Charsets.UTF_8))
}

/** True if [plain] is our structured {"type":"payment_details",...} envelope. */
internal fun isPaymentDetailsPayload(plain: String): Boolean =
    plain.trimStart().startsWith("{\"type\":\"payment_details\"")

/**
 * Pure decision behind [ChatRouter.persistInboundPaymentDetails]: return the
 * methods to store, or null to refuse. Extracted so the e220267 party gate on
 * the payment-details path is regression-testable without Room or the P2P
 * stack. Fails closed on a malformed/non-payment payload, a blank sender, a
 * null/blank party id, a non-party sender, or an empty methods map.
 */
internal fun inboundPaymentDetailsToPersist(
    creatorPeerId: String?,
    matchedPeerId: String?,
    plain: String,
    senderPeerId: String
): Map<String, com.neop2p.domain.model.PaymentDetails>? {
    if (!isPaymentDetailsPayload(plain)) return null
    if (!ChatIngestGate.mayIngest(senderPeerId, creatorPeerId, matchedPeerId)) return null
    val parsed = parsePaymentDetailsPayload(plain) ?: return null
    if (parsed.isEmpty()) return null
    return parsed
}

/**
 * Structured E2EE payment-receipt rejection: which reference was rejected and
 * a machine reason code (JUMLAH_SALAH / NAMA_BEDA / BELUM_MASUK / LAINNYA).
 * The escrow status is NOT changed by this message — it is evidence in the
 * trade thread and an instruction to the buyer (fix + resubmit, or dispute).
 */
data class PaymentReceiptRejectPayload(
    val reference: String,
    val reason: String,
    val note: String = ""
) {
    /** I-3 (2026-12-17 audit): proper JSON escaping — the old
     *  `note.replace("\"", "'")` stripping CORRUPTED the note (quotes were
     *  silently mangled); escaping makes the stripping unnecessary. Wire
     *  field names are unchanged. */
    fun toJson(): String = buildJsonObject {
        put("type", "payment_receipt_reject")
        put("reference", reference)
        put("reason", reason)
        if (note.isNotBlank()) put("note", note)
    }.toString()
}

/**
 * Build the E2EE payment-details envelope for an offer's stored bank
 * details: {"type":"payment_details","methods":{"bca":{...}}}. Shared
 * method with ChatScreen.sharePaymentDetails so the wire format stays
 * identical for manual and automatic shares.
 */
fun paymentDetailsPayload(details: Map<String, com.neop2p.domain.model.PaymentDetails>): String {
    val methods = org.json.JSONObject()
    details.forEach { (method, d) ->
        methods.put(
            method,
            org.json.JSONObject()
                .put("accountNumber", d.accountNumber)
                .put("accountHolder", d.accountHolder)
                .put("qrisString", d.qrisString)
        )
    }
    // Outer envelope is hand-built so "type" stays FIRST (org.json's HashMap
    // ordering is not guaranteed) — the isPaymentDetailsPayload guard and the
    // parser both rely on the type-first prefix. The methods object is org.json
    // so accountNumber/accountHolder/qrisString get proper escaping.
    return "{\"type\":\"payment_details\",\"methods\":" + methods.toString() + "}"
}

/** Parse a payment_details envelope, or null when it is not one. */
fun parsePaymentDetailsPayload(plain: String): Map<String, com.neop2p.domain.model.PaymentDetails>? {
    if (!plain.trimStart().startsWith("{\"type\":\"payment_details\"")) return null
    return runCatching {
        val obj = org.json.JSONObject(plain.trimStart())
        if (obj.optString("type") != "payment_details") return null
        val methods = obj.optJSONObject("methods") ?: return null
        val parsed = mutableMapOf<String, com.neop2p.domain.model.PaymentDetails>()
        methods.keys().forEach { method ->
            val m = methods.optJSONObject(method) ?: return@forEach
            parsed[method] = com.neop2p.domain.model.PaymentDetails(
                accountNumber = m.optString("accountNumber"),
                accountHolder = m.optString("accountHolder"),
                qrisString = m.optString("qrisString")
            )
        }
        parsed
    }.getOrNull()
}

fun parsePaymentReceiptRejectPayload(json: String): PaymentReceiptRejectPayload? {
    return try {
        val obj = org.json.JSONObject(json)
        if (obj.optString("type") != "payment_receipt_reject") return null
        PaymentReceiptRejectPayload(
            reference = obj.getString("reference"),
            reason = obj.getString("reason"),
            note = obj.optString("note")
        )
    } catch (e: Exception) {
        null
    }
}

/** Structured E2EE payment receipt (text card + optional compressed screenshot). */
data class PaymentReceiptPayload(
    val reference: String,
    val amountSats: Long,
    val method: String,
    val sentAt: Long,
    val imageBase64: String? = null
) {
    /** I-3 (2026-12-17 audit): proper JSON escaping — the hand-built version
     *  appended [reference]/[method]/[imageBase64] raw, so a quote or
     *  backslash in the reference (user-typed) corrupted the payload. Wire
     *  field names are unchanged. */
    fun toJson(): String = buildJsonObject {
        put("type", "payment_receipt")
        put("reference", reference)
        put("amountSats", amountSats)
        put("method", method)
        put("sentAt", sentAt)
        imageBase64?.let { put("imageBase64", it) }
    }.toString()
}

fun parsePaymentReceiptPayload(json: String): PaymentReceiptPayload? {
    return try {
        val obj = org.json.JSONObject(json)
        if (obj.optString("type") != "payment_receipt") return null
        PaymentReceiptPayload(
            reference = obj.getString("reference"),
            amountSats = obj.getLong("amountSats"),
            method = obj.getString("method"),
            sentAt = obj.getLong("sentAt"),
            imageBase64 = obj.optString("imageBase64").takeIf { it.isNotEmpty() }
        )
    } catch (e: Exception) {
        null
    }
}
