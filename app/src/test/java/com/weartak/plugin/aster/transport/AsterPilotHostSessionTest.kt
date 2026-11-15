package com.weartak.plugin.aster.transport

import android.os.Looper
import android.os.RemoteException
import com.weartak.plugin.sdk.transport.TransportDeliveryStage
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportDeliveryParcel
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel
import com.weartak.plugin.sdk.transport.model.TransportSendRequestParcel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterPilotHostSessionTest {
    @Test
    fun inboundOnlyRegistrationRejectsOutboundWithoutPublishingOrReportingDelivery() {
        val host = Host()
        val queue = Queue()
        var caller = 42
        val session = AsterPilotHostSession(
            host, 42, "local", "peer", queue,
            publish = { _, _ -> throw AssertionError("Inbound-only session must not publish.") },
            callingUid = { caller }, enableIngress = true, enableOutbound = false,
        )
        worker { session.register() }
        assertTrue(host.capabilities!!.outboundPayloadKinds.isEmpty())
        assertEquals(
            listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
            host.capabilities!!.inboundPayloadKinds,
        )
        assertEquals(TransportResultCode.UNSUPPORTED, session.callback.sendMessage(request("blocked")).code)
        caller = 99
        assertEquals(TransportResultCode.UNAUTHORIZED, session.callback.sendMessage(request("wrong-caller")).code)
        assertTrue(queue.work.isEmpty())
        assertTrue(host.deliveries.isEmpty())
        worker { session.close() }
        caller = 42
        assertEquals(TransportResultCode.INACTIVE_SESSION, session.callback.sendMessage(request("closed")).code)
    }

    @Test
    fun broadcastChatRoutesOnlyToConfiguredPeerWithoutRelaxingIdentityChecks() {
        val host = Host()
        val queue = Queue()
        val published = mutableListOf<ByteArray>()
        val session = session(host, queue) { _, bytes -> published.add(bytes); "a".repeat(64) }
        worker { session.register() }
        val broadcast = request("broadcast").let {
            it.copy(message = it.message.copy(recipientUid = "All Chat Rooms"))
        }
        assertEquals(
            TransportResultCode.INVALID_REQUEST,
            session.callback.sendMessage(broadcast.copy(message = broadcast.message.copy(senderUid = "impostor"))).code,
        )
        assertEquals(
            TransportResultCode.INVALID_REQUEST,
            session.callback.sendMessage(broadcast.copy(message = broadcast.message.copy(recipientUid = "all chat rooms"))).code,
        )
        assertEquals(
            TransportResultCode.INVALID_REQUEST,
            session.callback.sendMessage(broadcast.copy(message = broadcast.message.copy(
                payloadKind = TransportPayloadKind.COT_XML_UTF8,
                payload = "<event/>".toByteArray(),
            ))).code,
        )
        assertTrue(queue.work.isEmpty())
        assertEquals(TransportResultCode.ACCEPTED, session.callback.sendMessage(broadcast).code)
        worker { queue.runAll() }
        assertEquals("All Chat Rooms", AsterPilotProtocol.decode(published.single()).recipientUid)
        worker { session.close() }
    }

    @Test
    fun ingressIsNegotiatedOnlyWhenEnabledAndRequiresBothKinds() {
        val host = Host()
        val session = AsterPilotHostSession(
            host, 42, "local", "peer", Queue(), { _, _ -> "a".repeat(64) },
            callingUid = { 42 }, enableIngress = true,
        )
        worker { session.register() }
        assertEquals(
            listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
            host.capabilities!!.inboundPayloadKinds,
        )
        assertEquals("session", session.activeSessionId())
        session.revoke()
        assertThrows(IllegalStateException::class.java) { session.activeSessionId() }
        worker { session.close() }

        val unsupported = Host().apply { inboundKinds = listOf(TransportPayloadKind.CHAT_UTF8) }
        val rejected = AsterPilotHostSession(
            unsupported, 42, "local", "peer", Queue(), { _, _ -> "a".repeat(64) },
            callingUid = { 42 }, enableIngress = true,
        )
        worker { assertThrows(IllegalStateException::class.java) { rejected.register() } }
        assertNull(unsupported.capabilities)
    }

    @Test
    fun oversizeRejectionDoesNotPoisonSameIdAndCommitIsNotADeviceReceipt() {
        val host = Host()
        val queue = Queue()
        val published = mutableListOf<ByteArray>()
        val session = session(host, queue) { _, bytes ->
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            published.add(bytes)
            "a".repeat(64)
        }
        worker { session.register() }
        assertEquals(3286, host.capabilities!!.maxPayloadBytes)
        assertFalse(host.capabilities!!.deviceReceipts)
        assertFalse(host.capabilities!!.recipientReceipts)
        assertTrue(host.capabilities!!.inboundPayloadKinds.isEmpty())
        val tooLarge = ("\u20ac".repeat(1095) + "xx").toByteArray(Charsets.UTF_8)
        val rejected = session.callback.sendMessage(request("same-id", tooLarge))
        assertEquals(TransportResultCode.INVALID_REQUEST, rejected.code)
        assertTrue(rejected.detail!!.contains("3286-byte"))
        assertEquals(0, queue.work.size)
        val accepted = ("\u20ac".repeat(1095) + "x").toByteArray(Charsets.UTF_8)
        assertEquals(TransportResultCode.ACCEPTED, session.callback.sendMessage(request("same-id", accepted)).code)
        accepted.fill(0)
        assertTrue(published.isEmpty())
        worker { queue.runAll() }
        val decoded = AsterPilotProtocol.decode(published.single())
        assertEquals("\u20ac".repeat(1095) + "x", decoded.payload.toString(Charsets.UTF_8))
        assertEquals(listOf(TransportDeliveryStage.CHANNEL_SUBMITTED), host.deliveries.map { it.stage })
        assertTrue(host.deliveries.single().detail!!.contains("remote delivery is unconfirmed"))
        assertEquals(TransportResultCode.UNSUPPORTED, session.callback.cancelMessage("session", "same-id").code)
        worker { session.close() }
    }

    @Test
    fun callbackUidAndSessionFencesRejectBeforeDispatchAndCloseRevokesQueuedWork() {
        val host = Host()
        val queue = Queue()
        var caller = 42
        var calls = 0
        val session = AsterPilotHostSession(
            host, 42, "local", "peer", queue,
            publish = { _, _ -> calls++; "b".repeat(64) },
            callingUid = { caller }, clock = { 1000 },
        )
        worker { session.register() }
        caller = 99
        assertEquals(TransportResultCode.UNAUTHORIZED, session.callback.sendMessage(request("one")).code)
        assertThrows(SecurityException::class.java) { session.callback.onSessionClosed("session", 1) }
        caller = 42
        assertEquals(
            TransportResultCode.INACTIVE_SESSION,
            session.callback.sendMessage(request("one").copy(sessionId = "stale")).code,
        )
        assertEquals(TransportResultCode.ACCEPTED, session.callback.sendMessage(request("one")).code)
        session.callback.onSessionClosed("session", 1)
        worker { queue.runAll() }
        assertEquals(0, calls)
        assertEquals(TransportResultCode.INACTIVE_SESSION, session.callback.sendMessage(request("two")).code)
        assertTrue(host.deliveries.isEmpty())
    }

    @Test
    fun expiredQueuedWorkAndFailedNativePublicationNeverReportDelivery() {
        val host = Host()
        val queue = Queue()
        var now = 1000L
        var calls = 0
        val session = AsterPilotHostSession(
            host, 42, "local", "peer", queue,
            publish = { _, _ -> calls++; throw IllegalStateException("synthetic native failure") },
            callingUid = { 42 }, clock = { now },
        )
        worker { session.register() }
        assertEquals(TransportResultCode.ACCEPTED, session.callback.sendMessage(request("expired")).code)
        now = 2000
        worker { queue.runAll() }
        assertEquals(0, calls)
        assertTrue(host.deliveries.isEmpty())
        assertEquals(
            TransportResultCode.ACCEPTED,
            session.callback.sendMessage(request("failed").copy(deadlineEpochMillis = 3000)).code,
        )
        worker { queue.runAll() }
        assertEquals(1, calls)
        assertEquals(listOf(TransportDeliveryStage.FAILED), host.deliveries.map { it.stage })
        assertEquals("PUBLISH_FAILED", host.deliveries.single().errorCode)
        assertTrue(host.deliveries.single().detail!!.contains("may still arrive"))
        worker { session.close() }
    }

    @Test
    fun cotBytesArePreservedAndIncorrectTakIdentityDoesNotReserveMessageId() {
        val host = Host()
        val queue = Queue()
        val published = mutableListOf<ByteArray>()
        val session = session(host, queue) { _, bytes -> published.add(bytes); "c".repeat(64) }
        worker { session.register() }
        val payload = "<event uid=\"local\"><detail/></event>".toByteArray(Charsets.UTF_8)
        val cot = request("cot-one").let {
            it.copy(message = it.message.copy(
                payloadKind = TransportPayloadKind.COT_XML_UTF8,
                payload = payload,
                senderUid = "impostor",
                recipientUid = null,
                senderCallsign = null,
            ))
        }
        assertEquals(TransportResultCode.INVALID_REQUEST, session.callback.sendMessage(cot).code)
        assertEquals(0, queue.work.size)
        assertEquals(
            TransportResultCode.ACCEPTED,
            session.callback.sendMessage(cot.copy(message = cot.message.copy(senderUid = "local"))).code,
        )
        worker { queue.runAll() }
        val decoded = AsterPilotProtocol.decode(published.single())
        assertEquals(TransportPayloadKind.COT_XML_UTF8, decoded.payloadKind)
        assertArrayEquals(payload, decoded.payload)
        assertNull(decoded.recipientUid)
        assertEquals(listOf(TransportDeliveryStage.CHANNEL_SUBMITTED), host.deliveries.map { it.stage })
        worker { session.close() }
    }

    @Test
    fun rejectedWorkerRevokesAdmissionButStillUnregistersDuringOwnerCleanup() {
        val host = Host()
        val session = AsterPilotHostSession(
            host, 42, "local", "peer",
            Executor { throw RejectedExecutionException("Synthetic worker stopped") },
            publish = { _, _ -> throw AssertionError("Rejected work must not publish") },
            callingUid = { 42 }, clock = { 1000 },
        )
        worker { session.register() }
        assertEquals(TransportResultCode.UNAVAILABLE, session.callback.sendMessage(request("rejected")).code)
        assertFalse(session.isActive)
        assertEquals(TransportResultCode.INACTIVE_SESSION, session.callback.sendMessage(request("later")).code)
        worker { session.close(); session.close() }
        assertEquals(1, host.unregistrations)
        assertTrue(host.deliveries.isEmpty())
    }

    @Test
    fun publicationFailureRevokesQueuedAdmissionsAndRequiresFreshRegistration() {
        for (failure in listOf(IllegalStateException("Synthetic journal failure"), UnsatisfiedLinkError("Synthetic JNI failure"))) {
            val host = Host()
            val queue = Queue()
            var calls = 0
            val session = session(host, queue) { _, _ -> calls++; throw failure }
            host.onReport = {
                assertEquals(
                    TransportResultCode.INACTIVE_SESSION,
                    session.callback.sendMessage(request("during-report")).code,
                )
            }
            worker { session.register() }
            assertEquals(TransportResultCode.ACCEPTED, session.callback.sendMessage(request("failed")).code)
            assertEquals(TransportResultCode.ACCEPTED, session.callback.sendMessage(request("queued")).code)
            worker { queue.runAll() }
            assertEquals(1, calls)
            assertFalse(session.isActive)
            assertEquals(TransportResultCode.INACTIVE_SESSION, session.callback.sendMessage(request("retry")).code)
            assertEquals(listOf(TransportDeliveryStage.FAILED), host.deliveries.map { it.stage })
            assertTrue(host.deliveries.single().detail!!.contains("may still arrive"))
            worker { session.close() }
            assertEquals(1, host.unregistrations)
        }
    }

    @Test
    fun unreachableHostCannotLeaveFailedPublicationLocallyActive() {
        val host = Host().apply { failReport = true; failUnregister = true }
        val queue = Queue()
        val session = session(host, queue) { _, _ -> throw IllegalStateException("Synthetic journal failure") }
        worker { session.register() }
        assertEquals(TransportResultCode.ACCEPTED, session.callback.sendMessage(request("failed")).code)
        worker { queue.runAll() }
        assertFalse(session.isActive)
        assertEquals(TransportResultCode.INACTIVE_SESSION, session.callback.sendMessage(request("later")).code)
        assertEquals(listOf(TransportDeliveryStage.FAILED), host.deliveries.map { it.stage })
        worker { session.close() }
        assertEquals(1, host.unregistrations)
    }

    private fun session(host: Host, queue: Queue, publish: (String, ByteArray) -> String) =
        AsterPilotHostSession(host, 42, "local", "peer", queue, publish, { 42 }, { 1000 })

    private fun request(id: String, payload: ByteArray = "synthetic-only".toByteArray()) =
        TransportSendRequestParcel(
            sessionId = "session",
            channelId = "aster",
            message = TransportMessageParcel(
                messageId = id,
                payloadKind = TransportPayloadKind.CHAT_UTF8,
                payload = payload,
                senderUid = "local",
                recipientUid = "peer",
                senderCallsign = "Synthetic Local",
            ),
            deadlineEpochMillis = 2000,
        )

    private fun worker(action: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit(Callable { action() }).get(20, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    private class Queue : Executor {
        val work = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { work.add(command) }
        fun runAll() {
            val pending = work.toList()
            work.clear()
            pending.forEach(Runnable::run)
        }
    }

    private class Host : IPluginTransportHostV1.Stub() {
        var capabilities: TransportCapabilitiesParcel? = null
        var inboundKinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8)
        val deliveries = mutableListOf<TransportDeliveryParcel>()
        var unregistrations = 0
        var failReport = false
        var failUnregister = false
        var onReport: () -> Unit = {}
        override fun getHostCapabilities() = TransportCapabilitiesParcel(
            outboundPayloadKinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
            inboundPayloadKinds = inboundKinds,
            runtimeAvailable = true,
        )
        override fun registerTransport(
            capabilities: TransportCapabilitiesParcel?,
            callback: IPluginTransportCallbackV1?,
        ): TransportResultParcel {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            this.capabilities = capabilities
            return TransportResultParcel(TransportResultCode.ACCEPTED, "session")
        }
        override fun unregisterTransport(sessionId: String?): TransportResultParcel {
            unregistrations++
            if (failUnregister) throw RemoteException("Synthetic unregister failure")
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
        override fun receiveMessage(sessionId: String?, channelId: String?, message: TransportMessageParcel?) =
            throw AssertionError("This adapter registers outbound only.")
        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel?): TransportResultParcel {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            deliveries.add(requireNotNull(delivery))
            onReport()
            if (failReport) throw RemoteException("Synthetic report failure")
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
    }
}
