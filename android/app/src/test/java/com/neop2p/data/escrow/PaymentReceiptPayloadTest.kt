package com.neop2p.data.escrow

import com.neop2p.data.p2p.routing.PaymentReceiptPayload
import com.neop2p.data.p2p.routing.PaymentReceiptRejectPayload
import com.neop2p.data.p2p.routing.parsePaymentReceiptPayload
import com.neop2p.data.p2p.routing.parsePaymentReceiptRejectPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PaymentReceiptPayloadTest {

    @Test
    fun `payload round-trips through json`() {
        val p = PaymentReceiptPayload(
            reference = "NEO-7F3K2A",
            amountSats = 250_000,
            method = "BCA",
            sentAt = 1_234_567_890L,
            imageBase64 = "aGVsbG8="
        )
        val parsed = parsePaymentReceiptPayload(p.toJson())
        assertEquals(p, parsed)
    }

    @Test
    fun `image is optional`() {
        val p = PaymentReceiptPayload("NEO-7F3K2A", 100_000, "QRIS", 1L, null)
        val parsed = parsePaymentReceiptPayload(p.toJson())
        assertEquals("QRIS", parsed?.method)
        assertNull(parsed?.imageBase64)
    }

    @Test
    fun `garbage json yields null`() {
        assertNull(parsePaymentReceiptPayload("{not json"))
        assertNull(parsePaymentReceiptPayload(""))
    }

    @Test
    fun `receipt payload escapes adversarial reference and method`() {
        // I-3 (2026-12-17 audit): the hand-built JSON appended user-typed
        // values raw — a quote/backslash/newline corrupted the payload. Now
        // it round-trips exactly.
        val p = PaymentReceiptPayload(
            reference = "ref\"with\\quotes\nand newline",
            amountSats = 1000L,
            method = "met\"hod",
            sentAt = 1L,
            imageBase64 = null
        )
        val parsed = parsePaymentReceiptPayload(p.toJson())
        assertNotNull(parsed)
        assertEquals("ref\"with\\quotes\nand newline", parsed!!.reference)
        assertEquals("met\"hod", parsed.method)
    }

    @Test
    fun `reject payload keeps full note text`() {
        val note = "say \"hello\" \\ / new\nline"
        val payload = PaymentReceiptRejectPayload("ref1", "LAINNYA", note).toJson()
        val parsed = parsePaymentReceiptRejectPayload(payload)
        assertNotNull(parsed)
        assertEquals(note, parsed!!.note) // old code stripped quotes -> now lost
    }
}
