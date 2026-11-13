package com.weartak.plugin.aster.transport

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.weartak.plugin.aster.service.AsterPluginRuntime
import com.weartak.plugin.aster.spike.AsterProbe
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
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Emulator-only, fake-host qualification harness. Never included in release APKs. */
class AsterPilotInstrumentation : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle?) {
        this.arguments = requireNotNull(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Pilot instrumentation requires a disposable emulator." }
            val root = File(targetContext.filesDir, "aster-evaluation")
            check(root.isDirectory) { "Disposable app-private fixture directory missing." }
            when (arguments.getString("stage")) {
                "prepare" -> {
                    prepare(root)
                    result.putString("result", "ANDROID_SYNTHETIC_FRAMES_PREPARED")
                }
                "describe" -> {
                    result.putString("peer", AsterProbe.describePilot(
                        File(root, "plugin-state").path, File(root, "reference.bundle").path,
                    ))
                    result.putString("result", "ANDROID_SYNTHETIC_PILOT_IDENTITY")
                }
                "exchange" -> {
                    exchange(root)
                    result.putBoolean("scheduled_lifecycle", true)
                    result.putString("result", "ANDROID_JNI_SYNTHETIC_CONTROLLER_FAKE_HOST_OK")
                }
                else -> error("Unknown pilot instrumentation stage.")
            }
            finish(Activity.RESULT_OK, result)
        } catch (failure: Exception) {
            result.putString("error", failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        } catch (failure: LinkageError) {
            result.putString("error", failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun prepare(root: File) {
        val now = Instant.now()
        val chat = TransportMessageParcel(
            messageId = "\u20ac".repeat(42) + "ab",
            payloadKind = TransportPayloadKind.CHAT_UTF8,
            payload = ("\u20ac".repeat(1095) + "x").toByteArray(),
            senderUid = LOCAL_UID,
            recipientUid = PEER_UID,
            senderCallsign = "C".repeat(128),
            workspaceId = "W".repeat(128),
            externalId = "E".repeat(128),
            sentAtEpochMillis = now.toEpochMilli(),
        )
        val cot = chat.copy(
            messageId = "pilot-outbound-cot",
            payloadKind = TransportPayloadKind.COT_XML_UTF8,
            payload = ("<event version=\"2.0\" uid=\"$LOCAL_UID\" type=\"a-f-G-U-C\" " +
                "time=\"$now\" start=\"$now\" stale=\"${now.plusSeconds(3600)}\" how=\"m-g\">" +
                "<point lat=\"0\" lon=\"0\" hae=\"0\" ce=\"9999999\" le=\"9999999\"/>" +
                "<detail><remarks>synthetic emulator only</remarks></detail></event>").toByteArray(),
            recipientUid = null,
            senderCallsign = null,
        )
        val frames = linkedMapOf(
            "outbound-chat" to chat,
            "outbound-cot" to cot,
            "inbound-chat" to chat.copy(
                messageId = "\u20ac".repeat(42) + "cd", senderUid = PEER_UID, recipientUid = LOCAL_UID,
            ),
            "inbound-cot" to cot.copy(
                messageId = "pilot-inbound-cot", senderUid = PEER_UID,
                payload = cot.payload.toString(Charsets.UTF_8).replace(LOCAL_UID, PEER_UID).toByteArray(),
            ),
        )
        for ((name, frame) in frames) {
            val encoded = AsterPilotProtocol.encode(frame)
            if (frame.payloadKind == TransportPayloadKind.CHAT_UTF8) check(encoded.size == 4096)
            Files.write(File(root, "$name.wat1").toPath(), encoded, CREATE_NEW)
            Files.write(File(root, "$name.id").toPath(), frame.messageId.toByteArray(), CREATE_NEW)
        }
    }

    private fun exchange(root: File) {
        val context = targetContext.applicationContext
        val peer = requireNotNull(arguments.getString("peer"))
        val bind = requireNotNull(arguments.getString("bind"))
        require(bind.startsWith("127.0.0.1:") && peer.contains("@127.0.0.1:")) {
            "Instrumentation permits emulator loopback only."
        }
        val expectedPublisher = peer.substringAfterLast('=')
        val host = FakeHost()
        val binding = requireNotNull(AsterTransportHostBinding.discover(context, PluginInitParcel(
            hostPackageName = context.packageName,
            hostUid = context.applicationInfo.uid,
            pluginIdExpected = context.packageName,
            hostExtras = Bundle().apply {
                putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
                putBinder(TransportContract.EXTRA_CONTROL, host)
            },
        )))
        AsterPluginRuntime.initialize(context)
        val executor = Executors.newSingleThreadScheduledExecutor()
        fun <T> worker(action: () -> T): T = executor.submit(Callable { action() }).get(90, TimeUnit.SECONDS)
        var node = AsterPluginRuntime.pilotNode(context, bind, peer)
        var controller = AsterPilotController(binding, node, executor, LOCAL_UID, PEER_UID)
        try {
            worker { controller.startScheduled() }
            check(!File(root, "plugin-event-id").exists()) { "Disposable diagnostic receipt already exists." }
            AsterPluginRuntime.invokeAction(AsterPluginRuntime.ACTION_PUBLISH_EVENT)
            val diagnosticDeadline = SystemClock.elapsedRealtime() + 10000
            while (AsterPluginRuntime.getMainUiState().getBoolean("action_pending")) {
                check(SystemClock.elapsedRealtime() < diagnosticDeadline) { "Competing diagnostic did not finish." }
                Thread.sleep(25)
            }
            val diagnostic = AsterPluginRuntime.getMainUiState()
            check(diagnostic.getString("action_state") == "failed" &&
                diagnostic.getString("last_message")?.contains("already owned") == true
            ) { "Resident pilot did not fence the competing diagnostic." }
            check(!File(root, "plugin-event-id").exists()) { "Competing diagnostic changed the mission store." }
            val outbound = listOf("outbound-chat", "outbound-cot").map {
                AsterPilotProtocol.decode(File(root, "$it.wat1").readBytes())
            }
            val chat = outbound.first()
            val callback = requireNotNull(host.callback)
            val oversized = request(host.sessionId, chat.copy(payload = chat.payload + byteArrayOf(120)))
            check(callback.sendMessage(oversized).code == TransportResultCode.INVALID_REQUEST) {
                "Oversized Android callback was not rejected before admission."
            }
            for (message in outbound) {
                check(callback.sendMessage(request(host.sessionId, message)).code == TransportResultCode.ACCEPTED)
            }
            worker {
                check(host.deliveries.size == 2 &&
                    host.deliveries.all { it.stage == TransportDeliveryStage.CHANNEL_SUBMITTED }
                ) { "Native publication did not report only local submission." }
            }
            val inbox = worker { AsterPilotInbox(File(root, "pilot-inbox").toPath()) }
            val ingress = AsterPilotIngress(node, inbox, expectedPublisher, LOCAL_UID, PEER_UID)
            worker {
                val deadline = SystemClock.elapsedRealtime() + 60000
                while (inbox.entries().size < 2) {
                    ingress.retainNext()
                    check(SystemClock.elapsedRealtime() < deadline) { "Android peer exchange timed out." }
                    Thread.sleep(100)
                }
                val expected = listOf("inbound-chat", "inbound-cot")
                    .map { File(root, "$it.wat1").readBytes() }
                check(inbox.entries().all { entry ->
                    expected.any { it.contentEquals(AsterPilotProtocol.encode(entry.message)) }
                }) { "Retained Android envelopes differ from the peer fixtures." }
                // This host is deliberately fake; its acceptance does not qualify WearTAK ingestion.
                check(ingress.admitRetained(host, host.sessionId) == 2)
                check(ingress.admitRetained(host, host.sessionId) == 0)
                controller.close()
            }
            val oldNode = node
            val replacement = AsterPluginRuntime.pilotNode(context, bind, peer)
            val stopped = CountDownLatch(1)
            node = object : AsterPilotNode by replacement {
                override fun stop() {
                    replacement.stop()
                    stopped.countDown()
                }
            }
            controller = AsterPilotController(binding, node, executor, LOCAL_UID, PEER_UID)
            worker {
                controller.startScheduled()
                try {
                    oldNode.publish("stale-handle", AsterPilotProtocol.encode(chat))
                    error("Stale native owner published through replacement.")
                } catch (expected: IllegalStateException) {
                    check(expected.message?.contains("does not own") == true)
                }
                check(node.poll() == null) { "Native acknowledgment did not survive restart." }
                val reopened = AsterPilotIngress(node, inbox, expectedPublisher, LOCAL_UID, PEER_UID)
                check(reopened.admitRetained(host, host.sessionId) == 2) { "Retained inbox did not replay after restart." }
                check(inbox.entries().size == 2 && host.received == 4) { "Host admission discarded durable copies." }
            }
            requireNotNull(host.callback).onSessionClosed(host.sessionId, TransportResultCode.INACTIVE_SESSION)
            check(stopped.await(10, TimeUnit.SECONDS)) { "Scheduled host-session revocation did not stop native ownership." }
            worker {
                check(inbox.entries().size == 2) { "Scheduled shutdown discarded retained inbox data." }
            }
        } finally {
            controller.revoke()
            try {
                worker { controller.close() }
            } finally {
                binding.close()
                executor.shutdownNow()
            }
        }
    }

    private fun request(sessionId: String, message: TransportMessageParcel) = TransportSendRequestParcel(
        sessionId = sessionId, channelId = "aster", message = message,
        deadlineEpochMillis = System.currentTimeMillis() + 60000,
    )

    private class FakeHost : IPluginTransportHostV1.Stub() {
        var callback: IPluginTransportCallbackV1? = null
        var sessionId = ""
        val deliveries = mutableListOf<TransportDeliveryParcel>()
        var received = 0
        private var registrations = 0

        override fun getHostCapabilities() = TransportCapabilitiesParcel(
            outboundPayloadKinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
            inboundPayloadKinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
            runtimeAvailable = true,
        )
        override fun registerTransport(
            capabilities: TransportCapabilitiesParcel?,
            callback: IPluginTransportCallbackV1?,
        ): TransportResultParcel {
            check(capabilities?.maxPayloadBytes == 3286 && capabilities.inboundPayloadKinds.isEmpty())
            this.callback = callback
            sessionId = "android-pilot-${++registrations}"
            return TransportResultParcel(TransportResultCode.ACCEPTED, sessionId)
        }
        override fun unregisterTransport(sessionId: String?) = TransportResultParcel(TransportResultCode.ACCEPTED)
        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel?): TransportResultParcel {
            check(sessionId == this.sessionId)
            deliveries.add(requireNotNull(delivery))
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
        override fun receiveMessage(
            sessionId: String?, channelId: String?, message: TransportMessageParcel?,
        ): TransportResultParcel {
            check(sessionId == this.sessionId && channelId == "aster")
            AsterPilotProtocol.encode(requireNotNull(message))
            received++
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }
    }

    private companion object {
        val LOCAL_UID = "L".repeat(128)
        val PEER_UID = "P".repeat(128)
    }
}
