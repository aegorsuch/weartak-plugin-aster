package com.weartak.plugin.aster.transport

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import com.weartak.plugin.aster.service.AsterPluginRuntime
import com.weartak.plugin.aster.service.AsterHostIdentity
import com.weartak.plugin.aster.service.AsterWearTakPluginBinder
import com.weartak.plugin.aster.service.AsterWearTakPluginService
import com.weartak.plugin.aster.spike.AsterProbe
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.model.PluginLifecycleState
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
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Emulator-only qualification harness. Never included in release APKs. */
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
            if (arguments.getString("stage") == "actual-host-ingress") {
                actualHostIngress()
                result.putString("result", "ANDROID_ACTUAL_HOST_SYNTHETIC_INGRESS_OK")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (arguments.getString("stage") == "actual-host-identity") {
                actualHostIdentity()
                result.putString("result", "ANDROID_ACTUAL_HOST_IDENTITY_SNAPSHOT_OK")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (arguments.getString("stage") == "actual-host-native-ingress") {
                actualHostNativeIngress()
                result.putString("result", "ANDROID_ACTUAL_HOST_NATIVE_SYNTHETIC_INGRESS_OK")
                finish(Activity.RESULT_OK, result)
                return
            }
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

    private fun actualHostIngress() {
        withActualHost { _, lease, connectivity ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                worker.submit(Callable {
                    submitSyntheticIngress(lease.host) {
                        check(connectivity.activeNetwork == null && lease.isActive) {
                            "Host binding or no-default-network condition was lost."
                        }
                    }
                }).get(60, TimeUnit.SECONDS)
            } finally {
                worker.shutdownNow()
            }
        }
    }

    private fun actualHostIdentity() {
        withActualHost { binder, lease, connectivity ->
            val deadline = SystemClock.elapsedRealtime() + 30000
            while (binder.currentHostIdentity() == null) {
                check(lease.isActive && connectivity.activeNetwork == null) {
                    "Host binding or no-default-network condition was lost."
                }
                check(SystemClock.elapsedRealtime() < deadline) {
                    "Core host identity is unavailable or incomplete."
                }
                Thread.sleep(100)
            }
            requireActualHostIdentity(
                binder.currentHostIdentity(),
                binder.status.extras.getBoolean("host_identity_ready"),
            )
        }
    }

    internal fun requireActualHostIdentity(identity: AsterHostIdentity.Identity?, ready: Boolean) {
        check(identity != null && identity.uid.startsWith("WEAROS_") &&
            identity.uid != "WEAROS_null" && identity.callsign.isNotBlank() && ready
        ) { "Core host identity is unavailable or invalid." }
    }

    internal fun requireExpectedHostPackage(packageName: String, active: Boolean) {
        check(packageName in EXPECTED_HOST_PACKAGES && active) {
            "The authenticated binding is not an expected active Core host."
        }
    }

    internal fun requireLoopbackPeer(bind: String, peer: String): String {
        val local = Regex("127\\.0\\.0\\.1:([0-9]{1,5})").matchEntire(bind)
        val remote = Regex("[A-Za-z0-9_-]{1,128}@127\\.0\\.0\\.1:([0-9]{1,5})=([0-9a-f]{64})")
            .matchEntire(peer)
        require(local != null && remote != null &&
            local.groupValues[1].toInt() in 1..65535 &&
            remote.groupValues[1].toInt() in 1..65535 &&
            local.groupValues[1].toInt() != remote.groupValues[1].toInt()
        ) { "Actual-host native probe requires distinct emulator-loopback endpoints and a mission publisher." }
        return remote.groupValues[2]
    }

    private fun actualHostNativeIngress() {
        val bind = requireNotNull(arguments.getString("bind"))
        val peer = requireNotNull(arguments.getString("peer"))
        val publisher = requireLoopbackPeer(bind, peer)
        withActualHost { binder, lease, connectivity ->
            val context = targetContext.applicationContext
            val root = File(context.filesDir, "aster-evaluation")
            check(root.isDirectory && !Files.isSymbolicLink(root.toPath())) {
                "Disposable app-private fixture directory missing or unsafe."
            }
            val expected = listOf("inbound-chat", "inbound-cot").map { name ->
                val file = File(root, "$name.wat1")
                check(file.isFile && !Files.isSymbolicLink(file.toPath()) &&
                    file.length() in 1..AsterPilotProtocol.MAX_ENVELOPE_BYTES.toLong()
                ) { "Native probe requires bounded synthetic inbound fixtures." }
                file.readBytes()
            }
            val messages = expected.map(AsterPilotProtocol::decode)
            check(messages.map { it.payloadKind } ==
                listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8) &&
                messages.all { it.senderUid == PEER_UID } &&
                messages.first().recipientUid == "All Chat Rooms" &&
                messages.last().payload.toString(Charsets.UTF_8).contains("synthetic emulator only")
            ) { "Native probe requires prepared synthetic broadcast fixtures." }
            val identity = binder.currentHostIdentity()
            requireActualHostIdentity(identity, binder.status.extras.getBoolean("host_identity_ready"))
            val localUid = requireNotNull(identity).uid
            fun ready() = lease.isActive && connectivity.activeNetwork == null &&
                binder.currentHostIdentity() == identity
            fun requireReady() {
                check(ready()) { "Core binding, identity, or no-default-network condition was lost." }
            }
            val worker = Executors.newSingleThreadExecutor()
            fun <T> onWorker(action: () -> T): T =
                worker.submit(Callable { action() }).get(90, TimeUnit.SECONDS)
            try {
                AsterPluginRuntime.initialize(context)
                val node = AsterPluginRuntime.pilotNode(context, bind, peer)
                val guardedNode = object : AsterPilotNode by node {
                    override fun poll(): Array<ByteArray>? {
                        requireReady()
                        return node.poll()?.also { item ->
                            check(item.size == 4 && expected.any { it.contentEquals(item[3]) }) {
                                "Native delivery differs from the synthetic fixtures."
                            }
                        }
                    }
                    override fun acknowledge(eventId: String) {
                        requireReady()
                        node.acknowledge(eventId)
                    }
                }
                val inbox = onWorker { AsterPilotInbox(File(root, "actual-host-native-inbox").toPath()) }
                check(inbox.entries().isEmpty()) { "Native probe requires a fresh retained inbox; existing data is preserved." }
                val ingress = AsterPilotIngress(guardedNode, inbox, publisher, localUid, PEER_UID)
                val controller = AsterPilotController(
                    lease, guardedNode, worker, localUid, PEER_UID, ingress = ingress,
                    enableOutbound = false, ready = ::ready,
                )
                try {
                    onWorker {
                        requireReady()
                        controller.start()
                        val deadline = SystemClock.elapsedRealtime() + 60000
                        while (inbox.entries().size < expected.size) {
                            controller.tick()
                            check(SystemClock.elapsedRealtime() < deadline) { "Native peer-to-Core ingress timed out." }
                            Thread.sleep(100)
                        }
                        val retained = inbox.entries().map { AsterPilotProtocol.encode(it.message) }
                        requireExactNativeFrames(expected, retained)
                        controller.tick()
                        controller.close()
                        requireReady()
                        val reopened = AsterPluginRuntime.pilotNode(context, bind, peer)
                        reopened.start()
                        try {
                            check(reopened.poll() == null) { "Native ACK did not survive node restart." }
                            val recovered = AsterPilotInbox(File(root, "actual-host-native-inbox").toPath())
                                .entries().map { AsterPilotProtocol.encode(it.message) }
                            requireExactNativeFrames(expected, recovered)
                            requireReady()
                        } finally {
                            reopened.stop()
                        }
                    }
                } finally {
                    controller.revoke()
                    onWorker { controller.close() }
                }
            } finally {
                worker.shutdownNow()
            }
        }
    }

    internal fun requireExactNativeFrames(expected: List<ByteArray>, retained: List<ByteArray>) {
        check(retained.size == expected.size && expected.all { frame ->
            retained.count { it.contentEquals(frame) } == 1
        }) { "Retained native envelopes differ from the synthetic fixtures." }
    }

    private fun withActualHost(
        probe: (AsterWearTakPluginBinder, AsterTransportHostBinding, ConnectivityManager) -> Unit,
    ) {
        val context = targetContext.applicationContext
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        check(connectivity.activeNetwork == null) { "Actual-host probe requires no default network." }
        val connected = CountDownLatch(1)
        var plugin: AsterWearTakPluginBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                plugin = binder as? AsterWearTakPluginBinder
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(context, AsterWearTakPluginService::class.java).apply {
            action = WearTakPluginContract.ACTION_PLUGIN_SERVICE
        }
        check(context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
            "Could not bind the local plugin service."
        }
        try {
            check(connected.await(30, TimeUnit.SECONDS)) { "Plugin service binding timed out." }
            val binder = requireNotNull(plugin) { "Plugin service was not local." }
            val deadline = SystemClock.elapsedRealtime() + 30000
            var binding = binder.activeTransportBinding()
            while (binding == null || binder.status.state != PluginLifecycleState.RUNNING) {
                check(SystemClock.elapsedRealtime() < deadline) { "Core transport initialization timed out." }
                Thread.sleep(100)
                binding = binder.activeTransportBinding()
            }
            val lease = requireNotNull(binding)
            requireExpectedHostPackage(lease.packageName, lease.isActive)
            check(lease.host.asBinder() !is Binder) { "Core host must be a remote Binder." }
            probe(binder, lease, connectivity)
            check(lease.isActive && connectivity.activeNetwork == null) {
                "Host binding or no-default-network condition was lost."
            }
        } finally {
            context.unbindService(connection)
        }
    }

    internal fun submitSyntheticIngress(host: IPluginTransportHostV1, requireReady: () -> Unit) {
        requireReady()
        val kinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8)
        val supported = requireNotNull(host.hostCapabilities)
        check(supported.runtimeAvailable && kinds.all { it in supported.inboundPayloadKinds }) {
            "Core does not offer both synthetic ingress kinds."
        }
        requireReady()
        val capabilities = TransportCapabilitiesParcel(
            outboundPayloadKinds = emptyList(),
            inboundPayloadKinds = kinds,
            channelIds = listOf("aster"),
            maxPayloadBytes = minOf(AsterPilotProtocol.MAX_HOST_PAYLOAD_BYTES, supported.maxPayloadBytes),
            maxPendingMessages = supported.maxPendingMessages,
            runtimeAvailable = true,
        )
        val callback = object : IPluginTransportCallbackV1.Stub() {
            override fun sendMessage(request: TransportSendRequestParcel?) =
                TransportResultParcel(TransportResultCode.UNSUPPORTED)
            override fun cancelMessage(sessionId: String?, messageId: String?) =
                TransportResultParcel(TransportResultCode.UNSUPPORTED)
            override fun onSessionClosed(sessionId: String?, reason: Int) = Unit
        }
        val registration = host.registerTransport(capabilities, callback)
        check(registration != null && registration.code == TransportResultCode.ACCEPTED &&
            !registration.sessionId.isNullOrBlank()
        ) { "Core rejected synthetic ingress registration (code=${registration?.code})." }
        val sessionId = requireNotNull(registration.sessionId)
        try {
            val now = Instant.now()
            val id = UUID.randomUUID().toString()
            val cot = "<event version=\"2.0\" uid=\"aster-synthetic-$id\" type=\"a-f-G-U-C\" " +
                "time=\"$now\" start=\"$now\" stale=\"${now.plusSeconds(3600)}\" how=\"m-g\">" +
                "<point lat=\"0\" lon=\"0\" hae=\"0\" ce=\"9999999\" le=\"9999999\"/>" +
                "<detail><remarks>synthetic emulator only</remarks></detail></event>"
            val messages = listOf(
                TransportMessageParcel(
                    messageId = "aster-chat-$id",
                    payloadKind = TransportPayloadKind.CHAT_UTF8,
                    payload = "synthetic emulator only".toByteArray(),
                    senderUid = "aster-synthetic-peer",
                    recipientUid = "All Chat Rooms",
                    senderCallsign = "Synthetic Peer",
                    sentAtEpochMillis = now.toEpochMilli(),
                ),
                TransportMessageParcel(
                    messageId = "aster-cot-$id",
                    payloadKind = TransportPayloadKind.COT_XML_UTF8,
                    payload = cot.toByteArray(),
                    senderUid = "aster-synthetic-peer",
                    sentAtEpochMillis = now.toEpochMilli(),
                ),
            )
            for (message in messages) {
                requireReady()
                val result = host.receiveMessage(sessionId, "aster", message)
                check(result?.code == TransportResultCode.ACCEPTED) {
                    "Core rejected synthetic ingress " +
                        "(kind=${message.payloadKind}, code=${result?.code}, detail=${result?.detail})."
                }
            }
        } finally {
            val result = host.unregisterTransport(sessionId)
            check(result?.code == TransportResultCode.ACCEPTED ||
                result?.code == TransportResultCode.INACTIVE_SESSION
            ) { "Core did not unregister synthetic ingress." }
        }
    }

    private fun prepare(root: File) {
        val now = Instant.now()
        val chat = TransportMessageParcel(
            messageId = "\u20ac".repeat(42) + "ab",
            payloadKind = TransportPayloadKind.CHAT_UTF8,
            payload = ("\u20ac".repeat(1095) + "x").toByteArray(),
            senderUid = LOCAL_UID,
            recipientUid = if (arguments.getString("broadcast") == "true") "All Chat Rooms" else PEER_UID,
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
                messageId = "\u20ac".repeat(42) + "cd",
                senderUid = PEER_UID,
                recipientUid = if (arguments.getString("broadcast") == "true") "All Chat Rooms" else LOCAL_UID,
            ),
            "inbound-cot" to cot.copy(
                messageId = "pilot-inbound-cot", senderUid = PEER_UID,
                payload = cot.payload.toString(Charsets.UTF_8).replace(LOCAL_UID, PEER_UID).toByteArray(),
            ),
        )
        for ((name, frame) in frames) {
            val encoded = AsterPilotProtocol.encode(frame)
            if (frame.payloadKind == TransportPayloadKind.CHAT_UTF8 && arguments.getString("broadcast") != "true") {
                check(encoded.size == 4096)
            }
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
        val inbox = worker { AsterPilotInbox(File(root, "pilot-inbox").toPath()) }
        var ingress = AsterPilotIngress(node, inbox, expectedPublisher, LOCAL_UID, PEER_UID)
        var controller = AsterPilotController(binding, node, executor, LOCAL_UID, PEER_UID, ingress = ingress)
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
            worker {
                val deadline = SystemClock.elapsedRealtime() + 60000
                while (inbox.entries().size < 2) {
                    controller.tick()
                    check(SystemClock.elapsedRealtime() < deadline) { "Android peer exchange timed out." }
                    Thread.sleep(100)
                }
                val expected = listOf("inbound-chat", "inbound-cot")
                    .map { File(root, "$it.wat1").readBytes() }
                check(inbox.entries().all { entry ->
                    expected.any { it.contentEquals(AsterPilotProtocol.encode(entry.message)) }
                }) { "Retained Android envelopes differ from the peer fixtures." }
                // This host is deliberately fake; its acceptance does not qualify WearTAK ingestion.
                check(host.received == 2)
                controller.tick()
                check(host.received == 2)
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
            ingress = AsterPilotIngress(node, inbox, expectedPublisher, LOCAL_UID, PEER_UID)
            controller = AsterPilotController(binding, node, executor, LOCAL_UID, PEER_UID, ingress = ingress)
            worker {
                controller.startScheduled()
                try {
                    oldNode.publish("stale-handle", AsterPilotProtocol.encode(chat))
                    error("Stale native owner published through replacement.")
                } catch (expected: IllegalStateException) {
                    check(expected.message?.contains("does not own") == true)
                }
                check(node.poll() == null) { "Native acknowledgment did not survive restart." }
                controller.tick()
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
            check(capabilities?.maxPayloadBytes == 3286 &&
                capabilities.inboundPayloadKinds == listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8))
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
        val EXPECTED_HOST_PACKAGES = setOf("com.aitech.weartak_civ", "com.weartak.wearos")
        val LOCAL_UID = "L".repeat(128)
        val PEER_UID = "P".repeat(128)
    }
}
