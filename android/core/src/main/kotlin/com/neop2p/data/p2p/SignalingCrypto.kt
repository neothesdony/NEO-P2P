package com.neop2p.data.p2p

import com.neop2p.data.p2p.ratchet.ChaChaAead
import com.neop2p.data.p2p.ratchet.DoubleRatchet
import com.neop2p.data.p2p.ratchet.RatchetKdf
import java.io.ByteArrayOutputStream

/**
 * H-3 (2026-12-17 audit): app-layer E2EE for LXMF SIGNALING payloads
 * (escrow_status, offer_status, offer_delete, dispute, evidence, resolution,
 * attestation). Chat keeps its Double Ratchet; the public offer feed stays
 * plaintext by design.
 *
 * Wire form: magic("NP2S") || version(1) || ekPub(32) || nonce(12) || ct || tag(16)
 * — the trailing 28+ bytes are exactly [ChaChaAead]'s output.
 *
 * Key agreement (ephemeral-static X25519, per-message forward secrecy):
 *   sk = HKDF-SHA256(salt=zeros32, ikm=DH(ekPriv, recipientIkPub),
 *                    info="neop2p-signal-v1|<senderPeerId>|<recipientPeerId>", 32)
 * The recipient IK pub comes from the peer's signed `neop2p.sigkey` announce
 * (RnsSession.handleSigkeyAnnounce). The sender's ephemeral private half is
 * zeroed inside [seal]; the recipient derives sk from their static IK priv.
 *
 * The AAD binds version, both peerIds and the LXMF title, so a sealed payload
 * cannot be replayed across message types or between sessions.
 *
 * NOT a ratchet: no chain keys, no ordering. Signaling consumers are already
 * idempotent (forward-only routers, signature gates, dedup), and the envelope
 * carries no sequence number — replays are handled by existing ingest policy.
 *
 * Legacy compatibility: plaintext signaling from a peer that never announced
 * a sigkey is REFUSED at the session layer (RnsSession), never parsed here —
 * [open] returns null for anything that is not a valid NP2S envelope.
 */
object SignalingCrypto {
    const val VERSION: Byte = 1
    internal val MAGIC = byteArrayOf(0x4E, 0x50, 0x32, 0x53) // "NP2S"
    /** magic(4) + version(1) + ekPub(32). */
    const val ENVELOPE_HEADER_SIZE: Int = 37
    private const val INFO_PREFIX = "neop2p-signal-v1"

    fun deriveSk(
        ekPriv: ByteArray,
        recipientIkPub: ByteArray,
        senderPeerId: String,
        recipientPeerId: String,
    ): ByteArray = RatchetKdf.hkdf(
        ByteArray(32),
        DoubleRatchet.dh(ekPriv, recipientIkPub),
        "$INFO_PREFIX|$senderPeerId|$recipientPeerId",
        32
    )

    fun aad(senderPeerId: String, recipientPeerId: String, type: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(VERSION.toInt())
        writeString(out, senderPeerId)
        writeString(out, recipientPeerId)
        writeString(out, type)
        return out.toByteArray()
    }

    /** Seal [plaintext] for the recipient whose IK pub is [recipientIkPub]. */
    fun seal(
        senderPeerId: String,
        recipientPeerId: String,
        recipientIkPub: ByteArray,
        type: String,
        plaintext: ByteArray,
    ): ByteArray {
        val (ekPriv, ekPub) = DoubleRatchet.generateDhKeyPair()
        val sk = deriveSk(ekPriv, recipientIkPub, senderPeerId, recipientPeerId)
        ekPriv.fill(0)
        val sealed = ChaChaAead.seal(sk, aad(senderPeerId, recipientPeerId, type), plaintext)
        sk.fill(0)
        return ByteArray(ENVELOPE_HEADER_SIZE + sealed.size).also { out ->
            System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
            out[MAGIC.size] = VERSION
            System.arraycopy(ekPub, 0, out, MAGIC.size + 1, ekPub.size)
            System.arraycopy(sealed, 0, out, ENVELOPE_HEADER_SIZE, sealed.size)
        }
    }

    /**
     * Open an NP2S envelope with the recipient's static IK private key.
     * Returns null for anything that is not a valid envelope (legacy
     * plaintext, wrong key, tampering, truncation) — callers fail closed.
     */
    fun open(
        envelope: ByteArray,
        recipientIkPriv: ByteArray,
        senderPeerId: String,
        recipientPeerId: String,
        type: String,
    ): ByteArray? {
        if (envelope.size < ENVELOPE_HEADER_SIZE + 29) return null
        for (i in MAGIC.indices) if (envelope[i] != MAGIC[i]) return null
        if (envelope[MAGIC.size] != VERSION) return null
        val ekPub = envelope.copyOfRange(MAGIC.size + 1, ENVELOPE_HEADER_SIZE)
        val sk = try {
            deriveSk(recipientIkPriv, ekPub, senderPeerId, recipientPeerId)
        } catch (_: Exception) {
            return null
        }
        return try {
            ChaChaAead.open(
                sk, aad(senderPeerId, recipientPeerId, type),
                envelope.copyOfRange(ENVELOPE_HEADER_SIZE, envelope.size)
            )
        } catch (_: Exception) {
            null
        } finally {
            sk.fill(0)
        }
    }

    fun isEnvelope(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.size && MAGIC.indices.all { bytes[it] == MAGIC[it] }

    private fun writeString(out: ByteArrayOutputStream, value: String) {
        val b = value.toByteArray(Charsets.UTF_8)
        writeInt(out, b.size)
        out.write(b)
    }

    private fun writeInt(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
