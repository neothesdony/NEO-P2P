package com.neop2p.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplorerPinsTest {

    private val specs = ExplorerPins.pinSpecs()

    @Test
    fun `every explorer host is pinned`() {
        val hosts = specs.map { it.first }.toSet()
        for (h in listOf("mempool.space", "blockstream.info", "mempool.emzy.de", "btcscan.org", "blockchain.info", "mempool.bitmixlist.org")) {
            assertTrue("missing explorer pin for $h", h in hosts)
        }
    }

    @Test
    fun `market price hosts are pinned`() {
        val hosts = specs.map { it.first }.toSet()
        assertTrue("missing pin for api.coingecko.com", "api.coingecko.com" in hosts)
        assertTrue("missing pin for api.coinpaprika.com", "api.coinpaprika.com" in hosts)
    }

    @Test
    fun `coingecko pins track the 2026-12-17 Let's Encrypt chain rotation`() {
        // CoinGecko moved from the Google Trust Services chain to Let's Encrypt
        // (leaf <- "Let's Encrypt YE1" <- ISRG Root X2) on 2026-12-17; the old
        // GTS pins rejected the live chain and killed the only IDR-native
        // price source (Create Offer fell back to a blank price field).
        // Captured with the openssl procedure in SECURITY_POSTURE.md.
        val pins = specs.filter { it.first == "api.coingecko.com" }.map { it.second }
        assertTrue("missing leaf pin", "sha256/9LoQexnlZe6F9Ralml2dQzThSrPXICUTGzSRa3zzSTY=" in pins)
        assertTrue("missing LE YE1 intermediate pin", "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=" in pins)
        assertTrue("missing ISRG Root X2 backup pin", "sha256/diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=" in pins)
    }

    @Test
    fun `each host carries a backup pin`() {
        val byHost = specs.groupBy({ it.first }, { it.second })
        for ((host, pins) in byHost) {
            assertTrue("$host has fewer than 2 pins (no backup)", pins.distinct().size >= 2)
        }
    }

    @Test
    fun `every pin is a valid sha256 base64 form`() {
        for ((host, pin) in specs) {
            assertTrue("pin for $host must start with sha256/", pin.startsWith("sha256/"))
            // base64 of 32 bytes = 44 chars after the prefix.
            assertEquals("pin for $host must be 44 base64 chars", 44, pin.removePrefix("sha256/").length)
        }
    }
}
