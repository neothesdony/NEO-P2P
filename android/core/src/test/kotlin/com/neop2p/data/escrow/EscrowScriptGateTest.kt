package com.neop2p.data.escrow

import org.bitcoinj.base.*
import org.bitcoinj.core.*
import org.bitcoinj.crypto.*
import org.bitcoinj.crypto.internal.CryptoUtils
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.Script
import org.bitcoinj.script.ScriptBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EscrowScriptGateTest {
    private val net: NetworkParameters = TestNet3Params.get()
    private val buyer = ECKey(); private val seller = ECKey(); private val arb = ECKey(); private val fakeArb = ECKey()
    private val arbXOnly = arb.publicKeyAsHex.substring(2)

    private fun script(vararg keys: ECKey) = ScriptBuilder.createRedeemScript(2, keys.toList())
    private fun mOfN(m: Int, vararg keys: ECKey) = ScriptBuilder.createRedeemScript(m, keys.toList())
    private fun p2sh(s: Script) = LegacyAddress.fromScriptHash(net, CryptoUtils.sha256hash160(s.program)).toBase58()
    private fun p2wsh(s: Script) = SegwitAddress.fromProgram(net, 0, Sha256Hash.hash(s.program)).toBech32()

    @Test fun `valid script passes for both carriers`() {
        val s = script(buyer, seller, arb)
        val legacy = EscrowScriptGate.verify(s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net)
        assertTrue(legacy.ok); assertTrue(legacy.scriptIs2of3)
        assertTrue(EscrowScriptGate.verify(s.program.toHex(), p2wsh(s), "SEGWIT", arbXOnly, net).ok)
    }

    @Test fun `1-of-3 script fails even with arb key`() {
        val attacker = ECKey()
        val s = mOfN(1, attacker, buyer, arb)
        val v = EscrowScriptGate.verify(s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net)
        assertFalse(v.ok); assertTrue(v.arbKeyInScript); assertTrue(v.addressMatches); assertFalse(v.scriptIs2of3)
    }

    @Test fun `3-of-3 script fails`() {
        val s = mOfN(3, buyer, seller, arb)
        val v = EscrowScriptGate.verify(s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net)
        assertFalse(v.ok); assertTrue(v.arbKeyInScript); assertTrue(v.addressMatches); assertFalse(v.scriptIs2of3)
    }

    @Test fun `fake arb key in script fails`() {
        val s = script(buyer, seller, fakeArb)
        val v = EscrowScriptGate.verify(s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net)
        assertFalse(v.ok); assertFalse(v.arbKeyInScript); assertTrue(v.addressMatches)
    }

    @Test fun `address mismatch fails`() {
        val s = script(buyer, seller, arb)
        val other = script(ECKey(), ECKey(), arb)
        val v = EscrowScriptGate.verify(s.program.toHex(), p2sh(other), "LEGACY", arbXOnly, net)
        assertFalse(v.ok); assertTrue(v.arbKeyInScript); assertFalse(v.addressMatches)
    }

    @Test fun `garbage input fails closed`() {
        assertFalse(EscrowScriptGate.verify("zz", "bad", "LEGACY", arbXOnly, net).ok)
    }

    @Test fun `containsKey matches a script slot by compressed or x-only key`() {
        val s = script(buyer, seller, arb)
        val hex = s.program.toHex()
        assertTrue(EscrowScriptGate.containsKey(hex, buyer.publicKeyAsHex))
        assertTrue(EscrowScriptGate.containsKey(hex, buyer.publicKeyAsHex.substring(2)))
        assertFalse(EscrowScriptGate.containsKey(hex, ECKey().publicKeyAsHex))
        assertFalse(EscrowScriptGate.containsKey("", buyer.publicKeyAsHex))
        assertFalse(EscrowScriptGate.containsKey("zz", buyer.publicKeyAsHex))
    }

    @Test fun `v1 script passes the gate`() {
        val lockSec = 1_790_000_000L
        val s = EscrowScripts.build(EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1, buyer, seller, arb, lockSec)
        val v = EscrowScriptGate.verify(
            s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net,
            EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1,
            expectedSellerPubKeyHex = seller.publicKeyAsHex,
            maturityFloorMs = lockSec * 1000L - EscrowScripts.MATURITY_MS
        )
        assertTrue(v.ok)
        assertTrue(v.templateMatches)
        assertTrue(v.scriptIs2of3)
        assertTrue(v.arbKeyInScript)
        assertTrue(v.addressMatches)
        assertTrue(v.cltvValid)
    }

    @Test fun `v1 gate fails closed without a trusted seller key and floor`() {
        val s = EscrowScripts.build(EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1, buyer, seller, arb, 1_790_000_000L)
        val v = EscrowScriptGate.verify(
            s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net,
            EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1
        )
        assertFalse(v.cltvValid)
        assertFalse(v.ok)
    }

    @Test fun `v1 gate rejects a matured branch against a recent local anchor`() {
        val lockSec = 1_700_000_000L
        val s = EscrowScripts.build(EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1, buyer, seller, arb, lockSec)
        val floor = lockSec * 1000L + 10L * EscrowScripts.MATURITY_MS
        val v = EscrowScriptGate.verify(
            s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net,
            EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1,
            expectedSellerPubKeyHex = seller.publicKeyAsHex,
            maturityFloorMs = floor
        )
        assertFalse(v.cltvValid)
        assertFalse(v.ok)
    }

    @Test fun `v0 script is rejected when V1 is expected`() {
        val s = script(buyer, seller, arb)
        val v = EscrowScriptGate.verify(
            s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net,
            EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1
        )
        assertFalse(v.ok)
        assertFalse(v.templateMatches)
    }

    @Test fun `unknown script is rejected`() {
        val s = Script(byteArrayOf(0x51))
        assertFalse(
            EscrowScriptGate.verify(
                s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net,
                EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1
            ).ok
        )
        assertFalse(EscrowScriptGate.verify(s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net).ok)
    }

    @Test fun `address mismatch fails closed`() {
        val lockSec = 1_790_000_000L
        val s = EscrowScripts.build(EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1, buyer, seller, arb, lockSec)
        val other = EscrowScripts.build(EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1, ECKey(), seller, arb, lockSec)
        val v = EscrowScriptGate.verify(
            s.program.toHex(), p2sh(other), "LEGACY", arbXOnly, net,
            EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1,
            expectedSellerPubKeyHex = seller.publicKeyAsHex,
            maturityFloorMs = lockSec * 1000L - EscrowScripts.MATURITY_MS
        )
        assertFalse(v.ok)
        assertTrue(v.templateMatches)
        assertTrue(v.cltvValid)
        assertFalse(v.addressMatches)
    }

    @Test fun `verdict cltvValid defaults true and gates ok`() {
        val s = script(buyer, seller, arb)
        val base = EscrowScriptGate.verify(s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net)
        assertTrue(base.cltvValid)
        val denied = base.copy(cltvValid = false)
        assertFalse(denied.ok)
    }

    @Test fun `containsKey resolves V1 script slots by compressed or x-only key`() {
        val v1 = EscrowScripts.build(EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1, buyer, seller, arb, 1_790_000_000L)
        val hex = v1.program.toHex()
        assertTrue(EscrowScriptGate.containsKey(hex, buyer.publicKeyAsHex))
        assertTrue(EscrowScriptGate.containsKey(hex, seller.publicKeyAsHex.substring(2)))
        assertTrue(EscrowScriptGate.containsKey(hex, arb.publicKeyAsHex))
        assertFalse(EscrowScriptGate.containsKey(hex, ECKey().publicKeyAsHex))
    }

    @Test fun `role-key anchor rejects a script that does not contain the expected key`() {
        // H-1 (2026-12-17 audit): a tampered counterparty build can pass every
        // existing gate with a 2-of-3 of two attacker keys; the anchor check
        // refuses a script that lacks THIS device's role key.
        val s = script(buyer, seller, arb)
        val hex = s.program.toHex()
        val addr = p2sh(s)
        val outsider = ECKey()

        // Default (null) keeps legacy behavior — anchor check skipped.
        val base = EscrowScriptGate.verify(hex, addr, "LEGACY", arbXOnly, net)
        assertTrue(base.ok)
        assertTrue(base.roleKeyAnchored)

        // The attacker's key is NOT in the script -> fail closed.
        val bad = EscrowScriptGate.verify(hex, addr, "LEGACY", arbXOnly, net,
            expectedRoleKeyHex = outsider.publicKeyAsHex)
        assertFalse(bad.ok)
        assertFalse(bad.roleKeyAnchored)

        // The real buyer key IS -> pass.
        val good = EscrowScriptGate.verify(hex, addr, "LEGACY", arbXOnly, net,
            expectedRoleKeyHex = buyer.publicKeyAsHex)
        assertTrue(good.ok)
        assertTrue(good.roleKeyAnchored)
    }

    @Test fun `pre-C1 legacy mirror script fails the role-key anchor — fail closed by design`() {
        // Legacy pre-C1 rows carry a script that may NOT contain this device's
        // key. The A2 wiring passes the local key unconditionally, so such a
        // script is REFUSED — intentional, consistent with the existing
        // pre-v27 fail-closed attestation policy. Do not add an exemption.
        val s = script(ECKey(), seller, arb)
        val v = EscrowScriptGate.verify(s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net,
            expectedRoleKeyHex = buyer.publicKeyAsHex)
        assertFalse(v.ok)
        assertFalse(v.roleKeyAnchored)
    }

    @Test fun `role-key anchor applies to the V1 CLTV template too`() {
        val lockSec = 1_790_000_000L
        val s = EscrowScripts.build(EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1, buyer, seller, arb, lockSec)
        val floor = lockSec * 1000L - EscrowScripts.MATURITY_MS
        val v = EscrowScriptGate.verify(
            s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net,
            EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1,
            expectedSellerPubKeyHex = seller.publicKeyAsHex,
            maturityFloorMs = floor,
            expectedRoleKeyHex = seller.publicKeyAsHex
        )
        assertTrue(v.ok)
        assertTrue(v.roleKeyAnchored)
        val bad = EscrowScriptGate.verify(
            s.program.toHex(), p2sh(s), "LEGACY", arbXOnly, net,
            EscrowScriptTemplate.MULTISIG_2OF3_CLTV_V1,
            expectedSellerPubKeyHex = seller.publicKeyAsHex,
            maturityFloorMs = floor,
            expectedRoleKeyHex = ECKey().publicKeyAsHex
        )
        assertFalse(bad.ok)
        assertFalse(bad.roleKeyAnchored)
    }
}
