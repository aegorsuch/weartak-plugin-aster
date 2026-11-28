package com.weartak.plugin.aster.transport

import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Bundle
import android.os.Looper
import android.os.RemoteException
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.transport.TransportContract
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
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.file.FileSystems
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterPilotControllerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun readinessLossFencesCallbackAndStopsNativeOnWorker() {
        var ready = true
        Harness(ready = { ready }).use { h ->
            h.worker { h.controller.start() }
            ready = false
            assertEquals(TransportResultCode.INACTIVE_SESSION, h.host.callback!!.sendMessage(request()).code)
            h.worker { assertThrows(IllegalStateException::class.java) { h.controller.tick() } }
            assertFalse(h.node.running)
            assertEquals(1, h.events.count { it == "native-stop" })
            assertTrue(h.host.deliveries.isEmpty())
        }
    }

    @Test
    fun retainedEventsReplayBeforeFullInboxRejectsNewNativeEvent() {
        val operations = mutableListOf<String>()
        val ingress = object : AsterPilotIngressOperations {
            override fun admitRetained(
                host: IPluginTransportHostV1,
                activeSessionId: String,
                requireReady: () -> Unit,
            ): Int {
                requireReady()
                operations.add("replay")
                return 1
            }

            override fun retainNext(): Boolean {
                operations.add("poll")
                throw IllegalStateException("Pilot inbox is full.")
            }
        }
        Harness(ingress = { ingress }).use { h ->
            h.worker {
                h.controller.start()
                assertThrows(IllegalStateException::class.java) { h.controller.tick() }
            }
            assertEquals(listOf("replay", "poll"), operations)
            assertFalse(h.node.running)
        }
    }

    @Test
    fun replayRevocationPreventsPollingNewNativeEvent() {
        var revoked = false
        val ingress = object : AsterPilotIngressOperations {
            override fun admitRetained(
                host: IPluginTransportHostV1,
                activeSessionId: String,
                requireReady: () -> Unit,
            ): Int {
                requireReady()
                revoked = true
                return 1
            }

            override fun retainNext(): Boolean = throw AssertionError("Revoked ingress must not poll.")
        }
        Harness(ready = { !revoked }, ingress = { ingress }).use { h ->
            h.worker {
                h.controller.start()
                assertThrows(IllegalStateException::class.java) { h.controller.tick() }
            }
            assertFalse(h.node.running)
        }
    }

    @Test
    fun fullInboxReplaysRetainedEventsBeforeRejectingNewNativeEvent() {
        assumeTrue("Pilot inbox needs POSIX filesystem support.", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val publisher = "a".repeat(64)
        val inbox = AsterPilotInbox(temporary.root.toPath().resolve("inbox"))
        repeat(TransportContract.MAX_PENDING_MESSAGES) {
            val message = TransportMessageParcel(
                messageId = "retained-$it", payloadKind = TransportPayloadKind.CHAT_UTF8,
                payload = "synthetic-only".toByteArray(), senderUid = "peer",
                recipientUid = "local", senderCallsign = "Synthetic Peer",
            )
            inbox.retain(it.toString(16).padStart(64, '0'), publisher,
                AsterPilotProtocol.logicalKey(message.messageId), AsterPilotProtocol.encode(message))
        }
        val next = TransportMessageParcel(
            messageId = "overflow", payloadKind = TransportPayloadKind.CHAT_UTF8,
            payload = "synthetic-only".toByteArray(), senderUid = "peer",
            recipientUid = "local", senderCallsign = "Synthetic Peer",
        )
        Harness(enableOutbound = false) { node ->
            AsterPilotIngress(node, inbox, publisher, "local", "peer")
        }.use { h ->
            h.node.next = arrayOf(
                "b".repeat(64).toByteArray(), publisher.toByteArray(),
                AsterPilotProtocol.logicalKey(next.messageId), AsterPilotProtocol.encode(next),
            )
            h.worker {
                h.controller.start()
                assertThrows(IllegalStateException::class.java) { h.controller.tick() }
            }
            assertEquals(TransportContract.MAX_PENDING_MESSAGES, h.host.received.size)
            assertEquals(TransportContract.MAX_PENDING_MESSAGES, inbox.entries().size)
            assertEquals(0, h.node.acknowledgments)
            assertFalse(h.node.running)
        }
    }

    @Test
    fun ingressNegotiatesAndRetainsBeforeAdmissionAndRevocationStopsFurtherCalls() {
        assumeTrue("Pilot inbox needs POSIX filesystem support.", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val publisher = "a".repeat(64)
        val message = TransportMessageParcel(
            messageId = "inbound", payloadKind = TransportPayloadKind.CHAT_UTF8,
            payload = "synthetic-only".toByteArray(), senderUid = "peer",
            recipientUid = "local", senderCallsign = "Synthetic Peer",
        )
        val inbox = AsterPilotInbox(temporary.root.toPath().resolve("inbox"))
        Harness(enableOutbound = false) { node ->
            AsterPilotIngress(node, inbox, publisher, "local", "peer")
        }.use { h ->
            h.node.next = arrayOf(
                "b".repeat(64).toByteArray(), publisher.toByteArray(),
                AsterPilotProtocol.logicalKey(message.messageId), AsterPilotProtocol.encode(message),
            )
            h.host.beforeReceive = {
                assertEquals(1, inbox.entries().size)
                assertEquals(1, h.node.acknowledgments)
            }
            h.worker { h.controller.start(); h.controller.tick(); h.controller.tick() }
            assertEquals(listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
                h.host.registered!!.inboundPayloadKinds)
            assertTrue(h.host.registered!!.outboundPayloadKinds.isEmpty())
            assertEquals(TransportResultCode.UNSUPPORTED, h.host.callback!!.sendMessage(request()).code)
            assertEquals(listOf("inbound"), h.host.received.map { it.messageId })
            h.controller.revoke()
            h.worker { assertThrows(IllegalStateException::class.java) { h.controller.tick() } }
            assertEquals(1, h.host.received.size)
            assertEquals(1, inbox.entries().size)
            assertFalse(h.node.running)
        }
    }

    @Test
    fun missingInboundSupportFailsBeforeRegistrationAndStopsNode() {
        assumeTrue("Pilot inbox needs POSIX filesystem support.", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val inbox = AsterPilotInbox(temporary.root.toPath().resolve("inbox"))
        Harness { node -> AsterPilotIngress(node, inbox, "a".repeat(64), "local", "peer") }.use { h ->
            h.host.supportInbound = false
            h.worker { assertThrows(IllegalStateException::class.java) { h.controller.start() } }
            assertFalse(h.node.running)
            assertNull(h.host.registered)
        }
    }

    @Test
    fun revocationAfterNativeRetentionPreventsHostAdmissionAndStopsNode() {
        assumeTrue("Pilot inbox needs POSIX filesystem support.", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val publisher = "a".repeat(64)
        val inbox = AsterPilotInbox(temporary.root.toPath().resolve("inbox"))
        val message = TransportMessageParcel(
            messageId = "revoked", payloadKind = TransportPayloadKind.CHAT_UTF8,
            payload = "synthetic-only".toByteArray(), senderUid = "peer",
            recipientUid = "local", senderCallsign = "Synthetic Peer",
        )
        Harness { node -> AsterPilotIngress(node, inbox, publisher, "local", "peer") }.use { h ->
            h.node.next = arrayOf(
                "b".repeat(64).toByteArray(), publisher.toByteArray(),
                AsterPilotProtocol.logicalKey(message.messageId), AsterPilotProtocol.encode(message),
            )
            h.node.afterAck = { h.controller.revoke() }
            h.worker {
                h.controller.start()
                assertThrows(IllegalStateException::class.java) { h.controller.tick() }
            }
            assertEquals(1, inbox.entries().size)
            assertTrue(h.host.received.isEmpty())
            assertFalse(h.node.running)
        }
    }

    @Test
    fun readinessLossAfterNativeAckRetainsInboxWithoutHostAdmission() {
        assumeTrue("Pilot inbox needs POSIX filesystem support.", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        var ready = true
        val publisher = "a".repeat(64)
        val inbox = AsterPilotInbox(temporary.root.toPath().resolve("inbox"))
        val message = TransportMessageParcel(
            messageId = "readiness-lost", payloadKind = TransportPayloadKind.CHAT_UTF8,
            payload = "synthetic-only".toByteArray(), senderUid = "peer",
            recipientUid = "local", senderCallsign = "Synthetic Peer",
        )
        Harness(enableOutbound = false, ready = { ready }) { node ->
            AsterPilotIngress(node, inbox, publisher, "local", "peer")
        }.use { h ->
            h.node.next = arrayOf(
                "b".repeat(64).toByteArray(), publisher.toByteArray(),
                AsterPilotProtocol.logicalKey(message.messageId), AsterPilotProtocol.encode(message),
            )
            h.node.afterAck = { ready = false }
            h.worker {
                h.controller.start()
                assertThrows(IllegalStateException::class.java) { h.controller.tick() }
            }
            assertEquals(1, h.node.acknowledgments)
            assertEquals(1, inbox.entries().size)
            assertTrue(h.host.received.isEmpty())
            assertFalse(h.node.running)
        }
    }

    @Test
    fun nativeStartupPrecedesRegistrationAndPublicationOnlyReportsLocalSubmission() {
        Harness().use { h ->
            h.worker { h.controller.start() }
            assertEquals(TransportResultCode.ACCEPTED, h.host.callback!!.sendMessage(request()).code)
            h.worker { h.controller.tick() }
            assertEquals(listOf("native-start", "host-register", "native-publish", "host-report"), h.events)
            assertEquals(listOf(TransportDeliveryStage.CHANNEL_SUBMITTED), h.host.deliveries.map { it.stage })
            assertThrows(IllegalStateException::class.java) { h.controller.tick() }
            h.now = 2000
            h.worker { h.controller.tick(); h.controller.close() }
            assertEquals(1, h.host.deliveries.size)
        }
    }

    @Test
    fun revokeFencesQueuedWorkBeforeUnregisterAndNativeStopOnTheSameWorker() {
        Harness().use { h ->
            h.worker { assertEquals("session", h.controller.start()) }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.executor.execute { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            try {
                assertEquals(TransportResultCode.ACCEPTED, h.host.callback!!.sendMessage(request()).code)
                h.controller.revoke()
                assertEquals(TransportResultCode.INACTIVE_SESSION, h.host.callback!!.sendMessage(request("later")).code)
                assertTrue(h.node.running)
            } finally {
                release.countDown()
            }
            h.worker { h.controller.close(); h.controller.close() }
            assertEquals(listOf("native-start", "host-register", "host-unregister", "native-stop"), h.events)
            assertFalse(h.node.running)
            assertTrue(h.host.deliveries.isEmpty())
        }
    }

    @Test
    fun bindingOrHostSessionRevocationStopsNativeWithoutClaimingDelivery() {
        for (closeBinding in listOf(true, false)) {
            Harness().use { h ->
                h.worker { h.controller.start() }
                if (closeBinding) h.binding.close()
                else h.host.callback!!.onSessionClosed("session", 1)
                assertEquals(TransportResultCode.INACTIVE_SESSION, h.host.callback!!.sendMessage(request()).code)
                h.worker {
                    assertThrows(IllegalStateException::class.java) { h.controller.tick() }
                }
                assertFalse(h.node.running)
                assertEquals(1, h.events.count { it == "native-stop" })
                assertEquals(if (closeBinding) 1 else 0, h.events.count { it == "host-unregister" })
            }
        }
    }

    @Test
    fun registrationFailureOrRevocationDuringStartupAlwaysStopsStartedPeer() {
        for (revokeDuringRegister in listOf(true, false)) {
            Harness().use { h ->
                h.host.onRegister = {
                    if (revokeDuringRegister) h.controller.revoke()
                    else throw RemoteException("Synthetic registration failure")
                }
                h.worker {
                    if (revokeDuringRegister) {
                        assertThrows(IllegalStateException::class.java) { h.controller.start() }
                    } else {
                        assertThrows(RemoteException::class.java) { h.controller.start() }
                    }
                }
                assertFalse(h.node.running)
                assertEquals(1, h.events.count { it == "native-stop" })
            }
        }
    }

    @Test
    fun unregisterFailureStillStopsNativeAndDoesNotHideShutdownFailure() {
        Harness().use { h ->
            h.worker { h.controller.start() }
            h.host.failUnregister = true
            h.node.failStop = true
            h.worker {
                val failure = assertThrows(RemoteException::class.java) { h.controller.close() }
                assertEquals("Synthetic shutdown failure", failure.suppressed.single().message)
            }
            assertEquals(listOf("native-start", "host-register", "host-unregister", "native-stop"), h.events)
        }
    }

    @Test
    fun failedPublicationRevokesRouteAndOwnerTickStopsNative() {
        Harness().use { h ->
            h.worker { h.controller.start() }
            h.node.failPublish = true
            assertEquals(TransportResultCode.ACCEPTED, h.host.callback!!.sendMessage(request()).code)
            h.worker {
                assertEquals(TransportResultCode.INACTIVE_SESSION, h.host.callback!!.sendMessage(request("later")).code)
                assertThrows(IllegalStateException::class.java) { h.controller.tick() }
            }
            assertFalse(h.node.running)
            assertEquals(
                listOf("native-start", "host-register", "native-publish", "host-report", "host-unregister", "native-stop"),
                h.events,
            )
            assertEquals(listOf(TransportDeliveryStage.FAILED), h.host.deliveries.map { it.stage })
        }
    }

    @Test
    fun scheduledLifecycleStopsNativeAfterBindingLossWithoutManualTick() {
        Harness().use { h ->
            h.worker { h.controller.startScheduled() }
            h.binding.close()
            assertTrue(h.node.stopped.await(5, TimeUnit.SECONDS))
            h.worker {
                assertFalse(h.node.running)
                assertEquals(1, h.events.count { it == "native-stop" })
                assertEquals(1, h.events.count { it == "host-unregister" })
            }
        }
    }

    @Test
    fun scheduledLifecycleStopsFailedPublisherWithoutManualTick() {
        Harness().use { h ->
            h.worker { h.controller.startScheduled() }
            h.node.failPublish = true
            assertEquals(TransportResultCode.ACCEPTED, h.host.callback!!.sendMessage(request()).code)
            assertTrue(h.node.stopped.await(5, TimeUnit.SECONDS))
            h.worker {
                assertFalse(h.node.running)
                assertEquals(listOf(TransportDeliveryStage.FAILED), h.host.deliveries.map { it.stage })
                assertEquals(1, h.events.count { it == "host-unregister" })
            }
        }
    }

    @Test
    fun rejectedTimerStartupUnregistersAndStopsAlreadyStartedNativePeer() {
        val h = Harness()
        try {
            h.host.onRegister = { h.executor.shutdown() }
            h.worker {
                assertThrows(RejectedExecutionException::class.java) { h.controller.startScheduled() }
                assertFalse(h.node.running)
                assertEquals(listOf("native-start", "host-register", "host-unregister", "native-stop"), h.events)
            }
        } finally {
            h.binding.close()
            h.executor.shutdownNow()
        }
    }

    private fun request(id: String = "one") = TransportSendRequestParcel(
        sessionId = "session",
        channelId = "aster",
        message = TransportMessageParcel(
            messageId = id,
            payloadKind = TransportPayloadKind.CHAT_UTF8,
            payload = "synthetic-only".toByteArray(),
            senderUid = "local",
            recipientUid = "peer",
            senderCallsign = "Synthetic Local",
        ),
        deadlineEpochMillis = 2000,
    )

    @Suppress("DEPRECATION")
    private class Harness(
        enableOutbound: Boolean = true,
        ready: () -> Boolean = { true },
        ingress: ((Node) -> AsterPilotIngressOperations)? = null,
    ) : AutoCloseable {
        val events = mutableListOf<String>()
        val node = Node(events)
        val host = Host(events, node)
        val executor = Executors.newSingleThreadScheduledExecutor()
        val binding: AsterTransportHostBinding
        val controller: AsterPilotController
        var now = 1000L

        init {
            val context = RuntimeEnvironment.getApplication()
            val uid = 12042
            val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            info.applicationInfo!!.uid = uid
            info.signatures = arrayOf(Signature("abcd"))
            shadowOf(context.packageManager).installPackage(info)
            binding = AsterTransportHostBinding.discover(context, PluginInitParcel(
                hostPackageName = context.packageName,
                hostUid = uid,
                pluginIdExpected = context.packageName,
                hostExtras = Bundle().apply {
                    putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
                    putBinder(TransportContract.EXTRA_CONTROL, host)
                },
            ), uid)!!
            controller = AsterPilotController(
                binding, node, executor, "local", "peer", { uid }, { now }, ingress?.invoke(node),
                enableOutbound = enableOutbound, ready = ready,
            )
        }

        fun worker(action: () -> Unit) {
            executor.submit(Callable { action() }).get(20, TimeUnit.SECONDS)
        }

        override fun close() {
            try {
                worker { controller.close() }
            } finally {
                binding.close()
                executor.shutdownNow()
            }
        }
    }

    private class Node(private val events: MutableList<String>) : AsterPilotNode {
        var running = false
        var failStop = false
        var failPublish = false
        var next: Array<ByteArray>? = null
        var acknowledgments = 0
        var afterAck: () -> Unit = {}
        val stopped = CountDownLatch(1)
        override fun start() {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            events.add("native-start")
            running = true
        }
        override fun publish(messageId: String, envelope: ByteArray): String {
            events.add("native-publish")
            check(running)
            if (failPublish) throw IllegalStateException("Synthetic publication failure")
            return "a".repeat(64)
        }
        override fun poll(): Array<ByteArray>? = next
        override fun acknowledge(eventId: String) {
            acknowledgments++
            next = null
            afterAck()
        }
        override fun stop() {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            events.add("native-stop")
            if (failStop) throw IllegalStateException("Synthetic shutdown failure")
            running = false
            stopped.countDown()
        }
    }

    private class Host(private val events: MutableList<String>, private val node: Node) : IPluginTransportHostV1.Stub() {
        var callback: IPluginTransportCallbackV1? = null
        var onRegister: () -> Unit = {}
        var failUnregister = false
        var supportInbound = true
        var registered: TransportCapabilitiesParcel? = null
        var beforeReceive: () -> Unit = {}
        val received = mutableListOf<TransportMessageParcel>()
        val deliveries = mutableListOf<TransportDeliveryParcel>()
        override fun getHostCapabilities(): TransportCapabilitiesParcel {
            check(node.running)
            return TransportCapabilitiesParcel(
                outboundPayloadKinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
                inboundPayloadKinds = if (supportInbound) {
                    listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8)
                } else emptyList(),
                runtimeAvailable = true,
            )
        }
        override fun registerTransport(
            capabilities: TransportCapabilitiesParcel?,
            callback: IPluginTransportCallbackV1?,
        ): TransportResultParcel {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            registered = requireNotNull(capabilities)
            events.add("host-register")
            this.callback = callback
            onRegister()
            return TransportResultParcel(TransportResultCode.ACCEPTED, "session")
        }
        override fun unregisterTransport(sessionId: String?): TransportResultParcel {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            events.add("host-unregister")
            if (failUnregister) throw RemoteException("Synthetic unregister failure")
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
        override fun receiveMessage(sessionId: String?, channelId: String?, message: TransportMessageParcel?): TransportResultParcel {
            assertEquals("session", sessionId)
            assertEquals("aster", channelId)
            beforeReceive()
            received.add(requireNotNull(message))
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel?): TransportResultParcel {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            events.add("host-report")
            deliveries.add(requireNotNull(delivery))
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
    }
}
