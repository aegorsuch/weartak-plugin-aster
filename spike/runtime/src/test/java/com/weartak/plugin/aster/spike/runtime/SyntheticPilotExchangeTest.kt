package com.weartak.plugin.aster.spike.runtime

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyntheticPilotExchangeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val publisher = "a".repeat(64)

    private fun fixture(root: File, name: String) {
        File(root, "$name.id").writeText("$name-id")
        File(root, "$name.wat1").writeText("synthetic $name")
    }

    @Test
    fun ingressPublisherNeedsNoOutboundFramesOrReceiveBeforePublishing() {
        val root = temporary.newFolder()
        listOf("inbound-chat", "inbound-cot").forEach { fixture(root, it) }
        val published = mutableListOf<String>()
        var held = 0L
        ProbeInstrumentation.runSyntheticPilotExchange(
            root, publisher, true,
            { error("Ingress-only publisher must not poll for host outbound") },
            { error("Ingress-only publisher must not acknowledge host outbound") },
            { id, frame ->
                published.add(id)
                assertEquals("synthetic ${id.removeSuffix("-id")}", frame.toString(Charsets.UTF_8))
                publisher
            },
            { error("Ingress-only publisher must not enter the receive deadline") },
            { held = it },
        )
        assertEquals(listOf("inbound-chat-id", "inbound-cot-id"), published)
        assertTrue(held >= 120000)
    }

    @Test
    fun duplexStillReceivesAndAcknowledgesBothBeforePublishing() {
        val root = temporary.newFolder()
        val names = listOf("outbound-chat", "outbound-cot")
        (names + listOf("inbound-chat", "inbound-cot")).forEach { fixture(root, it) }
        val events = mutableListOf<String>()
        val deliveries = names.map { name ->
            arrayOf(
                name.toByteArray(), publisher.toByteArray(),
                "weartak-transport/".toByteArray() +
                    MessageDigest.getInstance("SHA-256").digest("$name-id".toByteArray()),
                File(root, "$name.wat1").readBytes(),
            )
        }.toMutableList()
        ProbeInstrumentation.runSyntheticPilotExchange(
            root, publisher, false,
            { deliveries.removeAt(0) },
            { id -> events.add("ack:$id"); "PILOT_EVENT_ACKNOWLEDGED" },
            { id, _ -> events.add("publish:$id"); publisher },
            { 0 },
            { if (it != 100L) events.add("hold:$it") },
        )
        assertEquals(listOf(
            "ack:outbound-chat", "ack:outbound-cot",
            "publish:inbound-chat-id", "publish:inbound-cot-id", "hold:20000",
        ), events)
    }

    @Test
    fun failedPublicationDoesNotHoldOrReportSuccess() {
        val root = temporary.newFolder()
        listOf("inbound-chat", "inbound-cot").forEach { fixture(root, it) }
        assertThrows(IllegalStateException::class.java) {
            ProbeInstrumentation.runSyntheticPilotExchange(
                root, publisher, true, { null }, { "" }, { _, _ -> "invalid receipt" }, { 0 },
                { error("Failed publisher must not hold or succeed") },
            )
        }
    }

    @Test
    fun duplexTimeoutDoesNotPublishInboundFrames() {
        val root = temporary.newFolder()
        var clock = 0L
        assertThrows(IllegalStateException::class.java) {
            ProbeInstrumentation.runSyntheticPilotExchange(
                root, publisher, false, { null }, { "" },
                { _, _ -> error("Timed-out receiver must not publish") },
                { clock.also { clock = 90000 } }, {},
            )
        }
    }

    @Test
    fun peerRejectsExternalMalformedAndSharedEndpoints() {
        val peer = "synthetic@127.0.0.1:31002=$publisher"
        ProbeInstrumentation.requireLoopbackEndpoints("127.0.0.1:31001", peer)
        for ((bind, remote) in listOf(
            "0.0.0.0:31001" to peer,
            "127.0.0.1:0" to peer,
            "127.0.0.1:65536" to peer,
            "127.0.0.1:31002" to peer,
            "127.0.0.1:31001" to peer.replace("127.0.0.1", "192.0.2.1"),
            "127.0.0.1:31001" to "$peer,trailing",
            "127.0.0.1:31001" to peer.dropLast(1),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                ProbeInstrumentation.requireLoopbackEndpoints(bind, remote)
            }
        }
    }
}
