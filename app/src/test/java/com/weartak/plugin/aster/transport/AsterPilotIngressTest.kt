package com.weartak.plugin.aster.transport

import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportDeliveryParcel
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterPilotIngressTest {
    @get:Rule val temporary = TemporaryFolder()
    private val publisher = "a".repeat(64)
    private val eventId = "b".repeat(64)

    @Test
    fun broadcastChatRetainsAndAdmitsOnlyAuthenticatedPeerWithoutChangingAckSemantics() {
        val inbox = inbox()
        val broadcast = message("broadcast").copy(recipientUid = "All Chat Rooms")
        val source = Source(item(eventId, broadcast)) {
            assertEquals(eventId, inbox.entries().single().eventId)
        }
        val ingress = AsterPilotIngress(source, inbox, publisher, "local", "peer")
        val host = Host()
        worker {
            assertTrue(ingress.retainNext())
            assertEquals(1, ingress.admitRetained(host, "session") {})
        }
        assertEquals(1, source.acknowledgments)
        assertEquals("All Chat Rooms", host.received.single().recipientUid)
        assertEquals(1, inbox.entries().size)
    }

    @Test
    fun broadcastDoesNotBypassSenderOrPermitOtherKindsAndSpellings() {
        val inbox = inbox()
        val rejected = listOf(
            message("wrong-sender").copy(senderUid = "impostor", recipientUid = "All Chat Rooms"),
            message("wrong-case").copy(recipientUid = "all chat rooms"),
            message("wrong-kind").copy(
                payloadKind = TransportPayloadKind.COT_XML_UTF8,
                payload = "<event/>".toByteArray(),
                recipientUid = "All Chat Rooms",
            ),
        )
        for (message in rejected) {
            val source = Source(item(eventId, message))
            val ingress = AsterPilotIngress(source, inbox, publisher, "local", "peer")
            worker { assertThrows(IllegalArgumentException::class.java) { ingress.retainNext() } }
            assertEquals(0, source.acknowledgments)
        }
        assertTrue(inbox.entries().isEmpty())
    }

    @Test
    fun durableCopyPrecedesNativeAckAndReplaysAcrossHostAndPluginRestarts() {
        val inbox = inbox()
        val message = message("one")
        val source = Source(item(eventId, message)) {
            assertEquals(eventId, inbox.entries().single().eventId)
        }
        val ingress = AsterPilotIngress(source, inbox, publisher, "local", "peer")
        val host = Host()
        worker {
            assertTrue(ingress.retainNext())
            assertFalse(ingress.retainNext())
            assertEquals(1, ingress.admitRetained(host, "session-one") {})
            assertEquals(0, ingress.admitRetained(host, "session-one") {})
            assertEquals(1, ingress.admitRetained(host, "session-two") {})
            val reopened = AsterPilotInbox(temporary.root.toPath().resolve("inbox"))
            val restarted = AsterPilotIngress(Source(null), reopened, publisher, "local", "peer")
            assertEquals(1, restarted.admitRetained(host, "session-two") {})
        }
        assertEquals(1, source.acknowledgments)
        assertEquals(3, host.received.size)
        assertEquals(1, inbox.entries().size)
    }

    @Test
    fun ambiguousDuplicateNeverReleasesDurableCopyAndRemainsRetryable() {
        val inbox = inbox()
        val ingress = AsterPilotIngress(Source(item(eventId, message("one"))), inbox, publisher, "local", "peer")
        val host = Host().apply { code = TransportResultCode.DUPLICATE }
        worker {
            ingress.retainNext()
            assertThrows(IllegalStateException::class.java) { ingress.admitRetained(host, "session") {} }
            assertEquals(1, inbox.entries().size)
            host.code = TransportResultCode.ACCEPTED
            assertEquals(1, ingress.admitRetained(host, "session") {})
        }
    }

    @Test
    fun revokedSessionStopsBeforeNextHostAdmissionAndRetainsBothEvents() {
        val inbox = inbox()
        val first = message("one")
        val second = message("two")
        inbox.retain(eventId, publisher, key(first), AsterMessageCodec.encode(first))
        inbox.retain("c".repeat(64), publisher, key(second), AsterMessageCodec.encode(second))
        val ingress = AsterPilotIngress(Source(null), inbox, publisher, "local", "peer")
        val host = Host()
        worker {
            assertThrows(IllegalStateException::class.java) {
                ingress.admitRetained(host, "session") { check(host.received.isEmpty()) }
            }
        }
        assertEquals(1, host.received.size)
        assertEquals(2, inbox.entries().size)
    }

    @Test
    fun fullInboxAndIdentityMismatchNeverAcknowledgeNativeEvent() {
        val inbox = inbox()
        repeat(TransportContract.MAX_PENDING_MESSAGES) {
            val id = it.toString(16).padStart(64, '0')
            val message = message("item-$it")
            inbox.retain(id, publisher, key(message), AsterMessageCodec.encode(message))
        }
        val source = Source(item(eventId, message("overflow")))
        val ingress = AsterPilotIngress(source, inbox, publisher, "local", "peer")
        worker { assertThrows(IllegalStateException::class.java) { ingress.retainNext() } }
        assertEquals(0, source.acknowledgments)
        val wrongIdentity = Source(item(eventId, message("wrong").copy(senderUid = "impostor")))
        val rejected = AsterPilotIngress(wrongIdentity, inbox, publisher, "local", "peer")
        worker { assertThrows(IllegalArgumentException::class.java) { rejected.retainNext() } }
        assertEquals(0, wrongIdentity.acknowledgments)
        val oversized = Source(item(
            eventId,
            message("oversized").copy(payload = ByteArray(AsterPilotProtocol.MAX_HOST_PAYLOAD_BYTES + 1) { 65 }),
        ))
        val oversizedIngress = AsterPilotIngress(oversized, inbox, publisher, "local", "peer")
        worker { assertThrows(IllegalArgumentException::class.java) { oversizedIngress.retainNext() } }
        assertEquals(0, oversized.acknowledgments)
    }

    @Test
    fun retainedConflictCorruptionAndMismatchedLogicalKeyFailClosed() {
        val inbox = inbox()
        val first = message("one")
        val bytes = AsterMessageCodec.encode(first)
        inbox.retain(eventId, publisher, key(first), bytes)
        inbox.retain(eventId, publisher, key(first), bytes)
        val changed = first.copy(payload = "changed".toByteArray())
        assertThrows(IllegalStateException::class.java) {
            inbox.retain(eventId, publisher, key(changed), AsterMessageCodec.encode(changed))
        }
        assertThrows(IllegalArgumentException::class.java) {
            inbox.retain("c".repeat(64), publisher, "wrong-key".toByteArray(), bytes)
        }
        val path = temporary.root.toPath().resolve("inbox").resolve("$eventId.event")
        val corrupted = Files.readAllBytes(path)
        corrupted[corrupted.lastIndex] = (corrupted.last().toInt() xor 1).toByte()
        Files.write(path, corrupted)
        assertThrows(IllegalStateException::class.java) { inbox.entries() }
    }

    private fun inbox(): AsterPilotInbox {
        assumeTrue(
            "Durability checks require POSIX directory fsync; canonical Linux CI executes these tests.",
            "posix" in FileSystems.getDefault().supportedFileAttributeViews(),
        )
        return AsterPilotInbox(temporary.root.toPath().resolve("inbox"))
    }

    private fun message(id: String) = TransportMessageParcel(
        messageId = id,
        payloadKind = TransportPayloadKind.CHAT_UTF8,
        payload = "synthetic-only".toByteArray(),
        senderUid = "peer",
        recipientUid = "local",
        senderCallsign = "Synthetic Peer",
    )

    private fun key(message: TransportMessageParcel) =
        AsterPilotProtocol.logicalKey(message.messageId)

    private fun item(id: String, message: TransportMessageParcel) = arrayOf(
        id.toByteArray(), publisher.toByteArray(), key(message), AsterMessageCodec.encode(message),
    )

    private fun worker(action: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit(Callable { action() }).get(20, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    private class Source(
        private var next: Array<ByteArray>?,
        private val beforeAck: () -> Unit = {},
    ) : AsterPilotSource {
        var acknowledgments = 0
        override fun poll() = next
        override fun acknowledge(eventId: String) {
            beforeAck()
            acknowledgments++
            next = null
        }
    }

    private class Host : IPluginTransportHostV1.Stub() {
        var code = TransportResultCode.ACCEPTED
        val received = mutableListOf<TransportMessageParcel>()
        override fun getHostCapabilities() = TransportCapabilitiesParcel()
        override fun registerTransport(
            capabilities: TransportCapabilitiesParcel?,
            callback: IPluginTransportCallbackV1?,
        ) = TransportResultParcel(TransportResultCode.UNSUPPORTED)
        override fun unregisterTransport(sessionId: String?) = TransportResultParcel(TransportResultCode.ACCEPTED)
        override fun receiveMessage(
            sessionId: String?,
            channelId: String?,
            message: TransportMessageParcel?,
        ): TransportResultParcel {
            assertEquals("aster", channelId)
            received.add(requireNotNull(message))
            return TransportResultParcel(code)
        }
        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel?) =
            throw AssertionError("Ingress must not invent delivery receipts.")
    }
}
