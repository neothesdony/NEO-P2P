package com.neop2p.data.p2p

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import network.reticulum.Reticulum
import network.reticulum.interfaces.tcp.TCPClientInterface
import network.reticulum.interfaces.toRef
import network.reticulum.transport.Transport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * C6 (H-3, 2026-12-17 audit): mixed-build signaling soak + fault injection.
 *
 * Scenario 2 of the plan's C6 contract: 50 interleaved SEALED signaling
 * sends with a mid-stream link kill (the fault proxy drops every live
 * connection — the S05/S06 drop injector) → every original payload must be
 * delivered to the keyed child and decrypt there; duplicate deliveries are
 * counted but tolerated (the application layer is idempotent — forward-only
 * routers, signature gates, dedup).
 *
 * Scenarios 1 and 3 of the plan are covered at the session seam by
 * RnsSignalingCryptoTest:
 *  - keyed sender ↔ unkeyed receiver (drop + queue + heal-on-upgrade):
 *    `C4 missing peer sigkey fails closed and queues plaintext` +
 *    `C4+B3 queued send is sealed exactly once when resent after the peer
 *    upgrades`;
 *  - plaintext-injected sealed-type signaling never reaches the routers:
 *    `C5 plaintext sealed-type inbound is dropped and flagged must-upgrade`
 *    (the payload never becomes an Inbound, so applyOfferStatus /
 *    ingestEscrowStatus can never see it).
 *
 * Harness lessons baked in (from RnsSoakTest / RnsFaultInjectionTest and two
 * failed first iterations):
 *  - child stdout is pumped into a Channel AND /tmp/rns-soak-child-<port>.log
 *    from the first second — an unpumped child stdout fills the 64KB pipe and
 *    stalls the child's runBlocking dispatcher;
 *  - a WARMUP chat round-trip establishes the LXMF link while everything is
 *    fresh (flap-test baseline pattern) — the first DIRECT send 60s after
 *    connect (after the sigkey wait) sent its link request into a stale
 *    state and it was never answered;
 *  - SOAK_DONE is RETRIED until the child answers: chat is not re-queued at
 *    the session level after a kill (it rides the durable app-level
 *    OfflineQueue, absent in this harness);
 *  - child starts its session BEFORE the parent connects (flap ordering — a
 *    delayed start races the incoming link and breaks it); the child's
 *    one-shot identity/sigkey announces are lost on 0 interfaces and its 60s
 *    announceIdentityBinding loop (sigkey-aware since C2) heals them, so this
 *    test polls sigkeyIkFor for up to 90s.
 *
 * Topology: child JVM ([RnsSignalingSoakServerMain], keyed NP2S session) ←
 * proxy ← parent JVM (keyed RnsSession + TCP client). Port range
 * 60000-61899 is disjoint from the two-process integration test
 * (20000-39999) and the flap/soak tests (40000-59999).
 */
class RnsSignalingSoakTest {

    private lateinit var configDir: File
    private lateinit var session: RnsSession
    private var child: Process? = null
    private var proxy: RnsFaultProxy? = null
    private var tcpClient: TCPClientInterface? = null

    private val parentLibp2pPriv = ByteArray(32) { (it + 59).toByte() }
    private val parentPeerId =
        KeyDerivation.deriveLibp2pPeerIdFromPublicKey(KeyDerivation.ed25519Public(parentLibp2pPriv))

    @Before
    fun setUp() {
        Reticulum.stop()
        configDir = Files.createTempDirectory("rns-sigsoak-parent-").toFile()
    }

    @After
    fun tearDown() {
        runCatching { tcpClient?.detach() }
        runCatching { session.stop() }
        runCatching { Reticulum.stop() }
        proxy?.stop()
        child?.destroy()
        child?.waitFor(5, TimeUnit.SECONDS)
        configDir.deleteRecursively()
    }

    @Test
    fun `50 sealed signaling sends survive a mid-stream link kill and all decrypt in the child`() = runBlocking {
        val serverPort = 60000 + (System.currentTimeMillis() % 1900).toInt()
        val proxyPort = serverPort + 1
        val childLogFile = File("/tmp", "rns-soak-child-$serverPort.log")

        // 1. Child JVM (keyed NP2S session; flap ordering: started before the
        //    parent connects).
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val pb = ProcessBuilder(
            javaBin, "-cp", classpath,
            "com.neop2p.data.p2p.RnsSignalingSoakServerMainKt", serverPort.toString()
        )
        pb.redirectErrorStream(true)
        child = pb.start()
        val childOut = child!!.inputStream.bufferedReader()

        // 1b. Wait for the child's READY.
        val readyLine = withTimeout(30_000) {
            var line: String?
            while (true) {
                line = childOut.readLine() ?: throw IllegalStateException("child exited early")
                if (line.startsWith("READY ")) break
                if (line.startsWith("CHILD_ERROR")) throw IllegalStateException("child failed: $line")
            }
            line
        }
        assertNotNull(readyLine)

        // 1c. Pump the child's stdout from now on (pipe-stall lesson): into
        //     an unbounded Channel for parsing AND the log file for forensics.
        val childLines = Channel<String>(capacity = Channel.UNLIMITED)
        launch(Dispatchers.IO) {
            try {
                childLogFile.bufferedWriter().use { w ->
                    while (true) {
                        val line = childOut.readLine() ?: break
                        childLines.trySend(line)
                        w.write(line); w.newLine(); w.flush()
                    }
                }
            } finally {
                childLines.close()
            }
        }

        // 2. Fault proxy between parent and child.
        proxy = RnsFaultProxy(proxyPort, "127.0.0.1", serverPort)
        proxy!!.start()

        // 3. Parent: Reticulum + keyed RnsSession, TCP client → proxy.
        Reticulum.start(configDir = configDir.absolutePath, enableTransport = true)
        tcpClient = TCPClientInterface(
            name = "SigSoakClient",
            targetHost = "127.0.0.1",
            targetPort = proxyPort
        )
        Transport.registerInterface(tcpClient!!.toRef())
        tcpClient!!.start()

        session = RnsSession(
            configDir = configDir.absolutePath,
            seed = ByteArray(64) { (it + 43).toByte() },
            myPeerId = parentPeerId,
            libp2pPrivKey = parentLibp2pPriv,
            signalIkPriv = ByteArray(32) { (it + 67).toByte() },
        )
        session.start().getOrThrow()

        val linkDeadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < linkDeadline && tcpClient?.online?.value != true) {
            Thread.sleep(100)
        }
        assertTrue("parent TCP link must come online", tcpClient?.online?.value == true)
        session.reannounce()

        // 4. The child's delivery re-announce (2s loop) → peerSeen. Its
        //    one-shot identity + sigkey announces were lost on 0 interfaces;
        //    the child's 60s announceIdentityBinding loop heals them — poll
        //    sigkeyIkFor for up to 90s before the first sealed send.
        val childPeerId = withTimeout(60_000) { session.peerSeen.first() }
        val sigDeadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < sigDeadline && session.sigkeyIkFor(childPeerId) == null) {
            Thread.sleep(200)
        }
        assertNotNull(
            "the child's sigkey announce must be learned before any sealed send (log: $childLogFile)",
            session.sigkeyIkFor(childPeerId)
        )

        // 4b. WARMUP round-trip — establish the LXMF link while everything is
        //     fresh (flap-test baseline pattern).
        val warm = session.send(childPeerId, "WARMUP".encodeToByteArray(), "chat")
        assertTrue("WARMUP send must succeed: ${warm.exceptionOrNull()}", warm.isSuccess)
        val ack = withTimeout(60_000) {
            session.incoming.first { it.type == "chat" && String(it.data).contains("WARMUP_ACK") }
        }
        assertNotNull(ack)

        // 5. First 10 sealed sends — the child must decrypt all of them.
        repeat(10) { i ->
            val r = session.sendEscrowStatus(childPeerId, "soak_$i", "FUNDED", mapOf("seq" to "$i"))
            assertTrue("send soak_$i must succeed: ${r.exceptionOrNull()}", r.isSuccess)
        }

        // 6. MID-STREAM LINK KILL — every live connection drops (the S05/S06
        //    fault injector). Sends already handed to LXMF fail their DIRECT
        //    receipt and queue as PLAINTEXT (B-3 invariant); the remaining
        //    sends queue too when the path is down.
        proxy!!.kill()
        val connectionsBefore = proxy!!.acceptedConnections
        val reconnectDeadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < reconnectDeadline &&
            (tcpClient?.online?.value != true || proxy!!.acceptedConnections <= connectionsBefore)
        ) {
            Thread.sleep(200)
        }
        assertTrue(
            "TCP client must reconnect after kill",
            tcpClient?.online?.value == true && proxy!!.acceptedConnections > connectionsBefore
        )
        session.reannounce()

        // 7. Remaining 40 sealed sends.
        for (i in 10 until 50) {
            val r = session.sendEscrowStatus(childPeerId, "soak_$i", "FUNDED", mapOf("seq" to "$i"))
            assertTrue("send soak_$i must succeed: ${r.exceptionOrNull()}", r.isSuccess)
        }

        // 8. Done marker (chat is unsealed by design), RETRIED until the
        //    child answers: a marker sent while the DIRECT link is down is
        //    not re-queued at the session level (chat rides the durable app
        //    OfflineQueue, absent here). Parse SEALED_COUNT from the pumped
        //    child lines as they arrive.
        var sealedCount = -1
        var dups = 0
        var childGone = false
        val doneDeadline = System.currentTimeMillis() + 150_000
        while (!childGone && System.currentTimeMillis() < doneDeadline && sealedCount < 0) {
            val done = session.send(childPeerId, "SOAK_DONE".encodeToByteArray(), "chat")
            assertTrue("SOAK_DONE marker send must succeed: ${done.exceptionOrNull()}", done.isSuccess)
            val drainDeadline = System.currentTimeMillis() + 25_000
            while (!childGone && System.currentTimeMillis() < drainDeadline && sealedCount < 0) {
                val line = try {
                    withTimeoutOrNull(5_000) { childLines.receive() }
                } catch (_: kotlinx.coroutines.channels.ClosedReceiveChannelException) {
                    childGone = true
                    null
                }
                if (line == null) continue
                when {
                    line.startsWith("SEALED_COUNT ") -> {
                        val m = Regex("SEALED_COUNT (\\d+) DUPS (\\d+)").find(line)
                        if (m != null) {
                            sealedCount = m.groupValues[1].toInt()
                            dups = m.groupValues[2].toInt()
                        }
                    }
                    line.startsWith("CHILD_ERROR") ->
                        throw IllegalStateException("child failed: $line — full log: $childLogFile")
                }
            }
        }
        assertEquals("every sealed send must decrypt in the child (log: $childLogFile)", 50, sealedCount)
        // Duplicates are legitimate after a kill (retry re-delivers; the
        // application layer is idempotent) but must stay bounded — a
        // resend storm would indicate a queue-invariant defect.
        assertTrue("duplicate deliveries must stay bounded, got $dups (log: $childLogFile)", dups <= 10)

        val exitCode = withTimeout(30_000) { child!!.waitFor() }
        assertEquals("child must exit 0 (log: $childLogFile)", 0, exitCode)
    }
}
