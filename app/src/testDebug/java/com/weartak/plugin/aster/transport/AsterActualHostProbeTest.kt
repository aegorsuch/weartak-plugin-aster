package com.weartak.plugin.aster.transport

import com.weartak.plugin.aster.service.AsterHostIdentity
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportDeliveryParcel
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterActualHostProbeTest {
    @Test
    fun nativeProbeRequiresBothExactFramesNotTwoCopiesOfOneKind() {
        val probe = AsterPilotInstrumentation()
        val expected = listOf("chat".toByteArray(), "cot".toByteArray())
        probe.requireExactNativeFrames(expected, expected.reversed().map { it.copyOf() })
        for (retained in listOf(
            emptyList(),
            listOf(expected.first(), expected.first()),
            listOf(expected.first(), "changed cot".toByteArray()),
            expected + "extra".toByteArray(),
        )) {
            assertThrows(IllegalStateException::class.java) { probe.requireExactNativeFrames(expected, retained) }
        }
    }

    @Test
    fun nativeProbeRejectsExternalMalformedOrSharedEndpoints() {
        val probe = AsterPilotInstrumentation()
        val publisher = "a".repeat(64)
        val peer = "synthetic@127.0.0.1:31002=$publisher"
        assertEquals(publisher, probe.requireLoopbackPeer("127.0.0.1:31001", peer))
        for ((bind, remote) in listOf(
            "0.0.0.0:31001" to peer,
            "127.0.0.1:0" to peer,
            "127.0.0.1:65536" to peer,
            "127.0.0.1:31002" to peer,
            "127.0.0.1:31001" to peer.replace("127.0.0.1", "192.0.2.1"),
            "127.0.0.1:31001" to "$peer,trailing",
            "127.0.0.1:31001" to peer.dropLast(1),
        )) {
            assertThrows(IllegalArgumentException::class.java) { probe.requireLoopbackPeer(bind, remote) }
        }
    }

    @Test
    fun identityProbeRejectsMissingInvalidOrNotReadySnapshots() {
        val probe = AsterPilotInstrumentation()
        val valid = AsterHostIdentity.Identity("WEAROS_test", "Synthetic")
        probe.requireActualHostIdentity(valid, true)
        for (identity in listOf(null, AsterHostIdentity.Identity("WEAROS_null", "Synthetic"),
            AsterHostIdentity.Identity("WEAROS_test", " "))) {
            assertThrows(IllegalStateException::class.java) {
                probe.requireActualHostIdentity(identity, true)
            }
        }
        assertThrows(IllegalStateException::class.java) {
            probe.requireActualHostIdentity(valid, false)
        }
    }

    @Test
    fun actualHostPackageCheckAcceptsLegacyAndRenamedProductionHostOnlyWhileActive() {
        val probe = AsterPilotInstrumentation()
        for (packageName in listOf("com.aitech.weartak_civ", "com.weartak.wearos")) {
            probe.requireExpectedHostPackage(packageName, true)
        }
        for ((packageName, active) in listOf(
            "com.weartak.wearos.dev" to true,
            "com.example.untrusted" to true,
            "com.weartak.wearos" to false,
        )) {
            assertThrows(IllegalStateException::class.java) {
                probe.requireExpectedHostPackage(packageName, active)
            }
        }
    }

    @Test
    fun registersInboundKindsSubmitsSyntheticMessagesAndUnregisters() {
        val host = Host()
        AsterPilotInstrumentation().submitSyntheticIngress(host) {}

        assertEquals(emptyList<Int>(), host.capabilities!!.outboundPayloadKinds)
        assertEquals(kinds, host.capabilities!!.inboundPayloadKinds)
        assertEquals(kinds, host.messages.map { it.payloadKind })
        assertEquals("All Chat Rooms", host.messages.first().recipientUid)
        assertTrue(host.messages.all { it.payload.toString(Charsets.UTF_8).contains("synthetic emulator only") })
        assertEquals(1, host.unregistrations)
    }

    @Test
    fun lossOfOfflineBindingStillUnregistersWithoutSending() {
        val host = Host()
        var checks = 0
        assertThrows(IllegalStateException::class.java) {
            AsterPilotInstrumentation().submitSyntheticIngress(host) {
                checks++
                check(checks < 3) { "Synthetic connectivity loss" }
            }
        }
        assertTrue(host.messages.isEmpty())
        assertEquals(1, host.unregistrations)
    }

    @Test
    fun unsupportedInboundKindFailsBeforeRegistration() {
        val host = Host(supportedKinds = listOf(TransportPayloadKind.CHAT_UTF8))
        assertThrows(IllegalStateException::class.java) {
            AsterPilotInstrumentation().submitSyntheticIngress(host) {}
        }
        assertEquals(null, host.capabilities)
        assertEquals(0, host.unregistrations)
    }

    @Test
    fun ingressRejectionIncludesHostDetailAndUnregisters() {
        val host = Host(receiveResult = TransportResultParcel(
            TransportResultCode.UNSUPPORTED, detail = "Payload kind not negotiated",
        ))
        val failure = assertThrows(IllegalStateException::class.java) {
            AsterPilotInstrumentation().submitSyntheticIngress(host) {}
        }
        assertTrue(failure.message!!.contains("Payload kind not negotiated"))
        assertEquals(1, host.unregistrations)
    }

    private class Host(
        private val supportedKinds: List<Int> = kinds,
        private val receiveResult: TransportResultParcel = TransportResultParcel(TransportResultCode.ACCEPTED),
    ) : IPluginTransportHostV1.Stub() {
        var capabilities: TransportCapabilitiesParcel? = null
        val messages = mutableListOf<TransportMessageParcel>()
        var unregistrations = 0

        override fun getHostCapabilities() = TransportCapabilitiesParcel(
            inboundPayloadKinds = supportedKinds,
            runtimeAvailable = true,
        )

        override fun registerTransport(
            capabilities: TransportCapabilitiesParcel?,
            callback: IPluginTransportCallbackV1?,
        ): TransportResultParcel {
            this.capabilities = requireNotNull(capabilities)
            requireNotNull(callback)
            return TransportResultParcel(TransportResultCode.ACCEPTED, "synthetic-session")
        }

        override fun receiveMessage(
            sessionId: String?, channelId: String?, message: TransportMessageParcel?,
        ): TransportResultParcel {
            check(sessionId == "synthetic-session" && channelId == "aster")
            val value = requireNotNull(message)
            check(value.payloadKind in requireNotNull(capabilities).inboundPayloadKinds)
            messages.add(value)
            return receiveResult
        }

        override fun unregisterTransport(sessionId: String?): TransportResultParcel {
            check(sessionId == "synthetic-session")
            unregistrations++
            return TransportResultParcel(TransportResultCode.ACCEPTED)
        }

        override fun reportDelivery(sessionId: String?, delivery: TransportDeliveryParcel?) =
            throw AssertionError("Ingress-only probe must not report delivery.")
    }

    private companion object {
        val kinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8)
    }
}
