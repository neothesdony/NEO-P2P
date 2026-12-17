package com.neop2p.data.p2p

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import network.reticulum.Reticulum
import network.reticulum.interfaces.tcp.TCPServerInterface
import network.reticulum.interfaces.toRef
import network.reticulum.transport.Transport
import java.nio.file.Files

/**
 * C6 (H-3, 2026-12-17 audit): child JVM for the mixed-build signaling soak
 * ([RnsSignalingSoakTest]).
 *
 * Runs a KEYED session (NP2S tier active: libp2pPrivKey + signalIkPriv).
 * Follows the proven flap-test ordering: the session starts BEFORE the
 * parent connects (a delayed start races the incoming link — the first
 * connection broke mid-start in the first soak iteration). The one-shot
 * identity + sigkey announces are lost on 0 interfaces exactly like the
 * flap child's delivery announce; the production 60s announceIdentityBinding
 * loop (which also refreshes the sigkey since C2) heals them — the parent
 * polls sigkeyIkFor accordingly.
 *
 * Protocol: answers the parent's `WARMUP` chat with `WARMUP_ACK` (establishes
 * the LXMF link early, exactly like the flap test's baseline round-trip —
 * the first DIRECT send 60s after connect, after the sigkey wait, never got
 * its link request answered), counts inbound `escrow_status` messages
 * (decrypted by the C5 handleInbound gate before they ever surface) by their
 * `escrow_id` (`soak_<n>`), prints `SEALED_COUNT <unique> DUPS <dups>` and
 * exits 0 on the parent's `SOAK_DONE` chat marker. Duplicate deliveries are
 * counted, not failed — the application layer is idempotent (forward-only
 * routers, dedup gates), and a retry after a link kill legitimately
 * re-delivers.
 *
 * stdout is pumped by the parent into a Channel AND a /tmp log file from the
 * first second (the RnsSoakTest lesson: an unpumped child stdout fills the
 * 64KB pipe and stalls the child's runBlocking dispatcher).
 */
fun main(args: Array<String>) {
    val port = args[0].toInt()
    val configDir = Files.createTempDirectory("rns-sigsoak-server-").toFile()
    try {
        Reticulum.start(configDir = configDir.absolutePath, enableTransport = true)
        val server = TCPServerInterface(name = "Srv", bindAddress = "127.0.0.1", bindPort = port)
        server.onClientConnected = { iface ->
            Transport.registerInterface(iface.toRef())
        }
        Transport.registerInterface(server.toRef())
        server.start()

        val libp2pPriv = ByteArray(32) { (it + 71).toByte() }
        val signalIk = ByteArray(32) { (it + 83).toByte() }
        val myPeerId = KeyDerivation.deriveLibp2pPeerIdFromPublicKey(KeyDerivation.ed25519Public(libp2pPriv))

        val session = RnsSession(
            configDir = configDir.absolutePath,
            // UNIQUE seed across the suite (flap child uses +23, soak server
            // +7, two-process parent +13, this one +37): colliding identities
            // make announces skip as "local destination".
            seed = ByteArray(64) { (it + 37).toByte() },
            myPeerId = myPeerId,
            libp2pPrivKey = libp2pPriv,
            signalIkPriv = signalIk,
        )
        session.start().getOrThrow()
        println("READY ${session.myDestHashHex()}")
        System.out.flush()

        runBlocking {
            val reannounceJob = launch {
                while (true) {
                    delay(2000)
                    session.reannounce()
                }
            }
            // Buffered collector (SharedFlow replay=0 drops between sequential
            // first() calls — same lesson as the flap child).
            val inbox = Channel<RnsSession.Inbound>(capacity = 512)
            val collectJob = launch { session.incoming.collect { inbox.send(it) } }
            try {
                val unique = HashSet<String>()
                var dups = 0
                // 300s: the parent may spend ~60s learning this child's
                // sigkey (one-shot announces are lost; the 60s loop heals),
                // then warmup + sends + a kill/retry cycle must still fit.
                val deadline = System.currentTimeMillis() + 300_000
                while (System.currentTimeMillis() < deadline) {
                    val msg = withTimeoutOrNull(5_000) { inbox.receive() } ?: continue
                    when {
                        msg.type == "escrow_status" -> {
                            val id = Regex("\"escrow_id\":\"(soak_\\d+)\"")
                                .find(msg.data.toString(Charsets.UTF_8))?.groupValues?.get(1)
                            if (id != null) {
                                if (!unique.add(id)) dups++
                            } else {
                                val head = String(msg.data, Charsets.UTF_8).take(200).replace("\n", " ")
                                val isNp2s = SignalingCrypto.isEnvelope(msg.data)
                                println(
                                    "CHILD_ERROR undecryptable escrow_status payload: len=${msg.data.size} " +
                                        "isNp2s=$isNp2s head=$head"
                                )
                                System.out.flush()
                                kotlin.system.exitProcess(1)
                            }
                        }
                        msg.type == "chat" && String(msg.data, Charsets.UTF_8) == "WARMUP" -> {
                            // Answer immediately so the parent's first sealed
                            // send rides an ESTABLISHED link (flap-test pattern).
                            val ack = session.send(msg.fromPeerId, "WARMUP_ACK".encodeToByteArray(), "chat")
                            println("WARMUP_ACK_SENT ok=${ack.isSuccess}")
                            System.out.flush()
                        }
                        msg.type == "chat" && String(msg.data, Charsets.UTF_8).contains("SOAK_DONE") -> {
                            println("SEALED_COUNT ${unique.size} DUPS $dups")
                            System.out.flush()
                            collectJob.cancel()
                            reannounceJob.cancel()
                            return@runBlocking
                        }
                    }
                }
                println("CHILD_ERROR timeout unique=${unique.size} dups=$dups")
                System.out.flush()
                kotlin.system.exitProcess(1)
            } finally {
                collectJob.cancel()
                reannounceJob.cancel()
            }
        }
        session.stop()
        server.detach()
        kotlin.system.exitProcess(0)
    } catch (e: Exception) {
        println("CHILD_ERROR ${e.message}")
        System.out.flush()
        kotlin.system.exitProcess(1)
    } finally {
        configDir.deleteRecursively()
    }
}
