package com.neop2p.data.p2p

import com.neop2p.NeoP2PConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import network.reticulum.common.DestinationDirection
import network.reticulum.common.DestinationType
import network.reticulum.destination.Destination
import network.reticulum.identity.Identity
import network.reticulum.lxmf.LXMFConstants
import network.reticulum.lxmf.LXMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.msgpack.core.MessagePack
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/**
 * C4 (H-3, 2026-12-17 audit): outbound signaling sealing.
 *
 * Reticulum is a JVM-wide singleton (two sessions cannot exchange real
 * packets in-process — see RnsSessionTest's header), so these tests drive
 * the REAL seal/queue/resend code paths and observe the outbound payload
 * through the internal test seams ([RnsSession.lastSealedSignaling],
 * [RnsSession.pendingResendDataFor]) — the same seam style as
 * handleInbound/deliverToSession. The peer's announces are hand-fed via
 * the internal handlers (RnsSessionBindingTest pattern).
 *
 * Coverage:
 *  - sealed send: SEALED types go out NP2S-framed and open with the
 *    recipient's static IK (AAD binds peers + title);
 *  - fail-closed: a peer without a sigkey never receives plaintext —
 *    the send fails with must-upgrade and the PLAINTEXT json is queued
 *    (B-3 queue invariant);
 *  - resend: the queued plaintext is sealed EXACTLY ONCE at resend time
 *    (B-3 — no double-seal, no plaintext leak);
 *  - B-3 branch fix: the in-sendSignaling failure branches (arbitrator
 *    unverified) queue plaintext, never sealed bytes;
 *  - legacy seam: a session without signalIkPriv keeps plaintext (existing
 *    JVM tests rely on this).
 */
class RnsSignalingCryptoTest {

    private val ourLibp2pPriv = ByteArray(32) { (it + 11).toByte() }
    private val ourPeerId =
        KeyDerivation.deriveLibp2pPeerIdFromPublicKey(KeyDerivation.ed25519Public(ourLibp2pPriv))

    private val peerLibp2pPriv = ByteArray(32) { (it + 23).toByte() }
    private val peerId =
        KeyDerivation.deriveLibp2pPeerIdFromPublicKey(KeyDerivation.ed25519Public(peerLibp2pPriv))

    /** The RECIPIENT's (peer's) signaling X25519 keypair — announced via sigkey. */
    private val peerIkPriv = ByteArray(32) { (it + 31).toByte() }
    private val peerIkPubHex = x25519Public(peerIkPriv).toHex()

    /** OUR signaling X25519 private key (the session's signalIkPriv). */
    private val ourIkPriv = ByteArray(32) { (it + 47).toByte() }

    private fun x25519Public(priv: ByteArray): ByteArray =
        org.bouncycastle.crypto.params.X25519PrivateKeyParameters(priv, 0).generatePublicKey().encoded

    private fun newSession(signalIkPriv: ByteArray?): RnsSession {
        val configDir = Files.createTempDirectory("rns-sigcrypto-test-").toFile()
        val session = RnsSession(
            configDir = configDir.absolutePath,
            seed = ByteArray(64) { (it + 5).toByte() },
            myPeerId = ourPeerId,
            signalIkPriv = signalIkPriv,
        )
        session.start().getOrThrow()
        return session
    }

    private fun peerRnsIdentity(seedByte: Int): Identity =
        Identity.fromPrivateKey(KeyDerivation.rnsIdentity(ByteArray(64) { (it + seedByte).toByte() }))

    private fun destHash(seedByte: Int): ByteArray = ByteArray(32) { (it + seedByte).toByte() }

    private fun peerDestHash(identity: Identity): ByteArray =
        Destination.hashFromNameAndIdentity("lxmf.delivery", identity)

    private fun packDeliveryAnnounce(displayName: String): ByteArray {
        val buffer = ByteArrayOutputStream()
        MessagePack.newDefaultPacker(buffer).use { packer ->
            packer.packArrayHeader(2)
            val nameBytes = displayName.toByteArray(Charsets.UTF_8)
            packer.packBinaryHeader(nameBytes.size)
            packer.writePayload(nameBytes)
            packer.packNil()
        }
        return buffer.toByteArray()
    }

    private fun bindingAppData(libp2pPriv: ByteArray, peerId: String, identity: Identity, destHex: String): ByteArray {
        val sig = PeerBinding.sign(libp2pPriv, PeerBinding.message(peerId, identity.hexHash, destHex))
        val buffer = ByteArrayOutputStream()
        MessagePack.newDefaultPacker(buffer).use { packer ->
            packer.packArrayHeader(3)
            packer.packString(peerId)
            packer.packString(KeyDerivation.ed25519Public(libp2pPriv).toHex())
            packer.packString(sig)
        }
        return buffer.toByteArray()
    }

    private fun packSigkey(ikPubHex: String, sigHex: String): ByteArray {
        val buffer = ByteArrayOutputStream()
        MessagePack.newDefaultPacker(buffer).use { packer ->
            packer.packArrayHeader(2)
            packer.packString(ikPubHex)
            packer.packString(sigHex)
        }
        return buffer.toByteArray()
    }

    /** Delivery announce + (optionally) verified identity binding + sigkey. */
    private fun registerUpgradedPeer(session: RnsSession, withSigkey: Boolean) {
        val peerIdentity = peerRnsIdentity(21)
        val deliveryDest = peerDestHash(peerIdentity)
        Identity.remember(
            packetHash = ByteArray(32) { 0x11 },
            destHash = deliveryDest,
            publicKey = peerIdentity.getPublicKey(),
            appData = null
        )
        session.handlePeerAnnounce(deliveryDest, peerIdentity, packDeliveryAnnounce(peerId))
        val identityDest = destHash(90)
        session.handleIdentityAnnounce(
            identityDest, peerIdentity,
            bindingAppData(peerLibp2pPriv, peerId, peerIdentity, identityDest.toHex())
        )
        if (withSigkey) {
            val sigkeyDest = destHash(91)
            val sig = PeerBinding.sign(peerLibp2pPriv, PeerBinding.sigkeyMessage(peerId, peerIkPubHex, sigkeyDest.toHex()))
            session.handleSigkeyAnnounce(sigkeyDest, peerIdentity, packSigkey(peerIkPubHex, sig))
        }
    }

    @Test
    fun `C4 sealed signaling is NP2S-framed and opens with the recipient IK`() = runBlocking {
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            assertEquals(peerIkPubHex, session.sigkeyIkFor(peerId))

            val res = session.sendEscrowStatus(peerId, "escrow_1", "FUNDED", mapOf("funding_tx_id" to "abc"))
            assertTrue("sealed send must succeed: ${res.exceptionOrNull()}", res.isSuccess)

            val env = session.lastSealedSignaling["escrow_status"]
            assertNotNull("escrow_status must have been sealed", env)
            assertTrue(SignalingCrypto.isEnvelope(env!!))
            val opened = SignalingCrypto.open(env, peerIkPriv, ourPeerId, peerId, "escrow_status")
            assertNotNull("envelope must open with the recipient IK", opened)
            assertTrue(
                "opened payload must be the original escrow JSON",
                String(opened!!).contains("escrow_1")
            )
            // A different type must NOT open (AAD binds the title).
            assertNull(SignalingCrypto.open(env, peerIkPriv, ourPeerId, peerId, "dispute"))
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C4 missing peer sigkey fails closed and queues plaintext`() = runBlocking {
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = false)
            assertNull(session.sigkeyIkFor(peerId))

            val res = session.sendEscrowStatus(peerId, "escrow_2", "FUNDED", emptyMap())
            assertTrue("send to an unkeyed peer must fail closed", res.isFailure)
            assertTrue(
                "failure must be the must-upgrade error: ${res.exceptionOrNull()?.message}",
                res.exceptionOrNull()?.message?.contains("signaling key") == true
            )

            // B-3 queue invariant: the queued payload is PLAINTEXT.
            val queued = session.pendingResendDataFor(peerId, "escrow_status")
            assertNotNull("the failed send must be queued", queued)
            assertFalse("queued payload must be plaintext, never sealed", SignalingCrypto.isEnvelope(queued!!))
            assertTrue(String(queued).contains("escrow_2"))
            assertEquals(1, session.pendingResendCountFor(peerId))
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C4+B3 queued send is sealed exactly once when resent after the peer upgrades`() = runBlocking {
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = false)
            assertTrue(session.sendEscrowStatus(peerId, "escrow_3", "FUNDED", emptyMap()).isFailure)
            val queuedBefore = session.pendingResendDataFor(peerId, "escrow_status")
            assertNotNull(queuedBefore)
            assertFalse(SignalingCrypto.isEnvelope(queuedBefore!!))

            // The peer upgrades: sigkey announce lands, then a fresh delivery
            // announce triggers resendFailedSignaling.
            val peerIdentity = peerRnsIdentity(21)
            val sigkeyDest = destHash(91)
            val sig = PeerBinding.sign(peerLibp2pPriv, PeerBinding.sigkeyMessage(peerId, peerIkPubHex, sigkeyDest.toHex()))
            session.handleSigkeyAnnounce(sigkeyDest, peerIdentity, packSigkey(peerIkPubHex, sig))
            session.handlePeerAnnounce(
                peerDestHash(peerIdentity), peerIdentity, packDeliveryAnnounce(peerId)
            )

            // The resend went out SEALED — exactly one envelope, opening to
            // the ORIGINAL plaintext (no double-seal, no plaintext leak).
            val env = session.lastSealedSignaling["escrow_status"]
            assertNotNull("the resent payload must be sealed", env)
            assertTrue(SignalingCrypto.isEnvelope(env!!))
            val opened = SignalingCrypto.open(env, peerIkPriv, ourPeerId, peerId, "escrow_status")
            assertNotNull(opened)
            assertTrue(String(opened!!).contains("escrow_3"))
            assertEquals("the queued entry must be cleared after a successful resend", 0, session.pendingResendCountFor(peerId))
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C4+B3 arbitrator-unverified branch queues plaintext, never sealed bytes`() = runBlocking {
        // Legacy seam (signalIkPriv == null): the in-sendSignaling failure
        // branch (arbitrator binding unverified) must queue the PLAINTEXT
        // json — the B-3 fix. With the tier active the same branch is
        // unreachable for an unkeyed arbitrator (sealSignaling throws first
        // and queues plaintext there too).
        val session = newSession(null)
        try {
            val arbIdentity = peerRnsIdentity(33)
            val arbDest = peerDestHash(arbIdentity)
            Identity.remember(
                packetHash = ByteArray(32) { 0x22 },
                destHash = arbDest,
                publicKey = arbIdentity.getPublicKey(),
                appData = null
            )
            session.handlePeerAnnounce(arbDest, arbIdentity, packDeliveryAnnounce(NeoP2PConfig.ARBITRATOR_PEER_ID))

            val res = session.sendDispute(
                NeoP2PConfig.ARBITRATOR_PEER_ID, "escrow_1", NeoP2PConfig.ARBITRATOR_PEER_ID, "scam", emptyMap()
            )
            assertTrue("dispute to an unverified arbitrator must fail closed", res.isFailure)

            val queued = session.pendingResendDataFor(NeoP2PConfig.ARBITRATOR_PEER_ID, "dispute")
            assertNotNull("the failed arbitration send must be queued", queued)
            assertFalse("queued payload must be plaintext, never sealed", SignalingCrypto.isEnvelope(queued!!))
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C4 legacy seam null signalIkPriv keeps plaintext (existing JVM tests unaffected)`() = runBlocking {
        val session = newSession(null)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            val res = session.sendEscrowStatus(peerId, "escrow_5", "FUNDED", emptyMap())
            assertTrue("plaintext send must succeed on the legacy seam: ${res.exceptionOrNull()}", res.isSuccess)
            assertNull("nothing may be sealed on the legacy seam", session.lastSealedSignaling["escrow_status"])
        } finally {
            session.stop()
        }
    }

    // ────────────────────────── C5 (inbound) ──────────────────────────

    /** Hand-built inbound LXMessage from the registered peer (handleInbound is
     *  the internal test seam — same pattern as RnsSessionTest). */
    private fun peerLxMessage(
        session: RnsSession,
        peerIdentity: Identity,
        title: String,
        data: ByteArray,
        attachment: Pair<String, ByteArray>? = null,
    ): LXMessage {
        val sourceDest = Destination.create(
            identity = peerIdentity,
            direction = DestinationDirection.IN,
            type = DestinationType.SINGLE,
            appName = "lxmf",
            "delivery",
        )
        val ourDest = session.deliveryDestination()!!
        val destDest = Destination.create(
            identity = ourDest.identity,
            direction = DestinationDirection.OUT,
            type = DestinationType.SINGLE,
            appName = "lxmf",
            "delivery",
        )
        val fields = mutableMapOf<Int, Any>(LXMFConstants.FIELD_CUSTOM_DATA to data)
        if (attachment != null) {
            fields[LXMFConstants.FIELD_FILE_ATTACHMENTS] =
                listOf(listOf(attachment.first.toByteArray(Charsets.UTF_8), attachment.second))
        }
        return LXMessage.create(
            destination = destDest,
            source = sourceDest,
            content = "",
            title = title,
            fields = fields,
            desiredMethod = network.reticulum.lxmf.DeliveryMethod.DIRECT,
        )
    }

    // ────────────────────── C6 (failed-delivery re-queue) ──────────────────────

    @Test
    fun `C6 failed-delivery sealed send re-queues PLAINTEXT and resends sealed exactly once`() = runBlocking {
        // The C6 soak defect: the LXMF failed-delivery callback queues the
        // SEALED on-wire bytes; resendFailedSignaling then sealed a SECOND
        // time (NP2S(NP2S(json))), and the recipient's gate "opened" the
        // outer envelope into the inner one, emitting it as garbage. The
        // queue invariant (B-3) is PLAINTEXT — queueFailedSignaling must
        // unseal with our own IK (we are the sender of our own failed
        // message) before queueing.
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            assertTrue(session.sendEscrowStatus(peerId, "escrow_6", "FUNDED", emptyMap()).isSuccess)
            val sealed = session.lastSealedSignaling["escrow_status"]
            assertNotNull("the send must have been sealed", sealed)

            // Simulate the failed-delivery callback with the on-wire bytes.
            session.queueFailedSignaling(peerId, "escrow_status", sealed!!)
            val queued = session.pendingResendDataFor(peerId, "escrow_status")
            assertNotNull("the failed send must be queued", queued)
            assertFalse("queued payload must be plaintext, never sealed", SignalingCrypto.isEnvelope(queued!!))
            assertTrue("queued payload must be the original JSON", String(queued).contains("escrow_6"))

            // A fresh delivery announce triggers resendFailedSignaling: the
            // resend seals EXACTLY once — a double-seal would open to
            // another NP2S envelope instead of the original JSON.
            val peerIdentity = peerRnsIdentity(21)
            session.handlePeerAnnounce(peerDestHash(peerIdentity), peerIdentity, packDeliveryAnnounce(peerId))
            val resent = session.lastSealedSignaling["escrow_status"]
            assertNotNull("the resend must be sealed", resent)
            val opened = SignalingCrypto.open(resent!!, peerIkPriv, ourPeerId, peerId, "escrow_status")
            assertNotNull("the resent envelope must open", opened)
            assertFalse("resent payload must NOT be double-sealed", SignalingCrypto.isEnvelope(opened!!))
            assertTrue("resent payload must be the original JSON", String(opened).contains("escrow_6"))
            assertEquals(
                "the queued entry must be cleared after a successful resend",
                0, session.pendingResendCountFor(peerId)
            )
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C6 failed-delivery sealed payload that does not open is dropped, never queued`() = runBlocking {
        // Fail closed: a corrupted envelope (AEAD tag mismatch) must NEVER
        // be queued — queueing sealed bytes would double-seal on resend.
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            val sealed = SignalingCrypto.seal(
                ourPeerId, peerId, x25519Public(peerIkPriv), "escrow_status",
                """{"escrow_id":"escrow_7"}""".encodeToByteArray()
            )
            val corrupted = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
            session.queueFailedSignaling(peerId, "escrow_status", corrupted)
            assertNull(
                "a sealed payload that does not open must NEVER be queued",
                session.pendingResendDataFor(peerId, "escrow_status")
            )
            assertEquals(0, session.pendingResendCountFor(peerId))
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C5 sealed inbound signaling is decrypted before Inbound emission`() = runBlocking {
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            val peerIdentity = peerRnsIdentity(21)
            // The PEER seals for us with OUR public IK.
            val sealed = SignalingCrypto.seal(
                peerId, ourPeerId, x25519Public(ourIkPriv), "escrow_status",
                """{"escrow_id":"escrow_9"}""".encodeToByteArray()
            )
            val deferred = async { withTimeout(10_000) { session.incoming.first { it.type == "escrow_status" } } }
            yield()
            session.handleInbound(peerLxMessage(session, peerIdentity, "escrow_status", sealed))
            val inbound = deferred.await()
            assertEquals(peerId, inbound.fromPeerId)
            assertTrue(
                "Inbound must carry the DECRYPTED json, got: ${String(inbound.data)}",
                String(inbound.data).contains("escrow_9")
            )
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C5 plaintext sealed-type inbound is dropped and flagged must-upgrade`() = runBlocking {
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            val peerIdentity = peerRnsIdentity(21)
            val upgrade = async { withTimeoutOrNull(3_000) { session.signalingMustUpgrade.first() } }
            val inboundSeen = async { withTimeoutOrNull(1_500) { session.incoming.first { it.type == "escrow_status" } } }
            yield()
            session.handleInbound(
                peerLxMessage(session, peerIdentity, "escrow_status", """{"escrow_id":"X"}""".encodeToByteArray())
            )
            assertEquals("the plaintext sender must be flagged", peerId, upgrade.await())
            assertNull("plaintext must NEVER surface as Inbound", inboundSeen.await())
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C5 public-feed types pass through untouched`() = runBlocking {
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            val peerIdentity = peerRnsIdentity(21)
            val json = """{"offer_id":"offer_4"}"""
            val deferred = async { withTimeout(10_000) { session.incoming.first { it.type == "offer" } } }
            yield()
            session.handleInbound(peerLxMessage(session, peerIdentity, "offer", json.encodeToByteArray()))
            val inbound = deferred.await()
            assertEquals(json, String(inbound.data))
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C5 sealed evidence meta is emitted decrypted - S75 arbitrator delivery invariant`() = runBlocking {
        // The post-C4 wire form: evidence = sealed meta (base64 image inside),
        // NO attachment. handleInbound decrypts it and emits
        // Inbound("evidence", meta) exactly like the pre-hard-fork path did,
        // so the orchestrator's applyEvidenceEvent persists it unchanged.
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            val peerIdentity = peerRnsIdentity(21)
            val image = ByteArray(64) { (it % 251).toByte() }
            val meta = """{"escrow_id":"escrow_1","submitter":"$peerId","description":"receipt","mime_type":"image/jpeg","image_base64":"${java.util.Base64.getEncoder().encodeToString(image)}"}"""
            val sealed = SignalingCrypto.seal(
                peerId, ourPeerId, x25519Public(ourIkPriv), "evidence", meta.encodeToByteArray()
            )
            val deferred = async { withTimeout(10_000) { session.incoming.first { it.type == "evidence" } } }
            yield()
            session.handleInbound(peerLxMessage(session, peerIdentity, "evidence", sealed))
            val inbound = deferred.await()
            assertEquals(peerId, inbound.fromPeerId)
            val metaStr = String(inbound.data)
            assertTrue("meta must carry escrow_id, got: $metaStr", metaStr.contains("\"escrow_id\":\"escrow_1\""))
            val b64 = Regex("\"image_base64\":\"([^\"]+)\"").find(metaStr)?.groupValues?.get(1)
            assertNotNull("meta must carry image_base64, got: $metaStr", b64)
            assertTrue("image_base64 must round-trip", java.util.Base64.getDecoder().decode(b64).contentEquals(image))
        } finally {
            session.stop()
        }
    }

    @Test
    fun `C5 legacy evidence with attachment is never parsed and flags must-upgrade`() = runBlocking {
        val session = newSession(ourIkPriv)
        try {
            registerUpgradedPeer(session, withSigkey = true)
            val peerIdentity = peerRnsIdentity(21)
            val meta = """{"escrow_id":"e1","submitter":"$peerId","description":"d","mime_type":"image/jpeg","image_base64":"aGk="}"""
            val upgrade = async { withTimeoutOrNull(3_000) { session.signalingMustUpgrade.first() } }
            val evidenceSeen = async { withTimeoutOrNull(1_500) { session.incoming.first { it.type == "evidence" } } }
            yield()
            session.handleInbound(
                peerLxMessage(
                    session, peerIdentity, "evidence", meta.encodeToByteArray(),
                    attachment = "evidence.jpg" to ByteArray(32) { 1 }
                )
            )
            assertEquals("the legacy-evidence sender must be flagged", peerId, upgrade.await())
            assertNull("the plaintext evidence meta must NEVER be parsed", evidenceSeen.await())
        } finally {
            session.stop()
        }
    }
}
