package com.weartak.plugin.aster.transport

import android.os.IBinder
import android.os.Looper
import com.weartak.plugin.aster.spike.AsterProbe
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.TransportValidator
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel

internal interface AsterPilotSource {
    fun poll(): Array<ByteArray>?
    fun acknowledge(eventId: String)
}

internal object NativeAsterPilotSource : AsterPilotSource {
    override fun poll() = AsterProbe.pollPilot()

    override fun acknowledge(eventId: String) {
        check(AsterProbe.acknowledgePilot(eventId) == "PILOT_EVENT_ACKNOWLEDGED") {
            "Native pilot did not acknowledge the retained Event."
        }
    }
}

/** Worker-only ingress. Callers must supply a separately authenticated host binding/session. */
internal class AsterPilotIngress(
    private val source: AsterPilotSource,
    private val inbox: AsterPilotInbox,
    private val expectedPublisher: String,
    private val localTakUid: String,
    private val peerTakUid: String,
) {
    private var hostBinder: IBinder? = null
    private var sessionId: String? = null
    private val admitted = mutableSetOf<String>()

    init {
        require(Regex("[0-9a-f]{64}").matches(expectedPublisher)) { "Invalid pilot mission publisher." }
        require(TransportValidator.id(localTakUid) && TransportValidator.id(peerTakUid)) {
            "Invalid pilot TAK identity binding."
        }
        require(localTakUid != peerTakUid) { "Synthetic peers require distinct TAK identities." }
    }

    @Synchronized
    fun retainNext(): Boolean {
        requireWorker()
        val item = source.poll() ?: return false
        check(item.size == 4) { "Invalid native pilot delivery shape." }
        val eventId = item[0].toString(Charsets.US_ASCII)
        val publisher = item[1].toString(Charsets.US_ASCII)
        check(publisher == expectedPublisher) { "Unexpected source-authenticated pilot publisher." }
        validateIdentity(AsterPilotProtocol.decode(item[3]))
        inbox.retain(eventId, publisher, item[2], item[3])
        // This releases only the native consumer copy, never the retained inbox or a host receipt.
        source.acknowledge(eventId)
        return true
    }

    @Synchronized
    fun admitRetained(host: IPluginTransportHostV1, activeSessionId: String): Int {
        requireWorker()
        require(TransportValidator.id(activeSessionId)) { "Invalid host transport session." }
        val binder = host.asBinder()
        if (hostBinder !== binder || sessionId != activeSessionId) {
            admitted.clear()
            hostBinder = binder
            sessionId = activeSessionId
        }
        var count = 0
        for (entry in inbox.entries()) {
            check(entry.publisher == expectedPublisher) { "Retained pilot publisher differs from provisioning." }
            validateIdentity(entry.message)
            if (entry.eventId in admitted) continue
            val result = host.receiveMessage(activeSessionId, "aster", entry.message)
            check(result != null && result.code == TransportResultCode.ACCEPTED) {
                "Host did not admit retained pilot Event (code=${result?.code}); durable copy retained."
            }
            admitted.add(entry.eventId)
            count++
        }
        return count
    }

    private fun validateIdentity(message: TransportMessageParcel) {
        require(message.senderUid == peerTakUid) { "Transport sender differs from the configured mission peer." }
        require(message.recipientUid == null || message.recipientUid == localTakUid) {
            "Transport recipient differs from this configured synthetic node."
        }
    }

    private fun requireWorker() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Pilot ingress must run off the main thread." }
    }
}
