package com.weartak.plugin.aster.transport

import android.os.Binder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.sdk.transport.TransportDeliveryStage
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.TransportSession
import com.weartak.plugin.sdk.transport.TransportValidator
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportDeliveryParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel
import com.weartak.plugin.sdk.transport.model.TransportSendRequestParcel
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * Synthetic adapter. Its owner must verify the initialization caller/package/signature,
 * start the synthetic native peer, and serialize its worker before registering a route.
 */
internal class AsterPilotHostSession(
    private val host: IPluginTransportHostV1,
    private val verifiedHostUid: Int,
    private val localTakUid: String,
    private val peerTakUid: String,
    private val worker: Executor,
    private val publish: (String, ByteArray) -> String,
    private val callingUid: () -> Int = Binder::getCallingUid,
    private val clock: () -> Long = System::currentTimeMillis,
    private val bindingActive: () -> Boolean = { host.asBinder().isBinderAlive },
    private val enableIngress: Boolean = false,
    private val enableOutbound: Boolean = true,
) {
    private val lock = Any()
    private var session: TransportSession? = null
    private var closed = false
    private var unregistered = false

    val isActive: Boolean
        get() = synchronized(lock) { !closed && bindingActive() && session != null }

    fun activeSessionId(): String = synchronized(lock) {
        check(!closed && bindingActive()) { "Pilot session is inactive." }
        requireNotNull(session) { "Pilot session is inactive." }.sessionId
    }

    val callback = object : IPluginTransportCallbackV1.Stub() {
        override fun sendMessage(request: TransportSendRequestParcel?): TransportResultParcel =
            synchronized(lock) {
                if (callingUid() != verifiedHostUid) return@synchronized error(
                    TransportResultCode.UNAUTHORIZED, "Host caller UID mismatch.",
                )
                val current = session
                if (closed || !bindingActive() || current == null) return@synchronized error(
                    TransportResultCode.INACTIVE_SESSION, "Pilot session is inactive.",
                )
                if (!enableOutbound) return@synchronized error(
                    TransportResultCode.UNSUPPORTED, "Pilot outbound forwarding is disabled.",
                )
                if (request == null) return@synchronized error(
                    TransportResultCode.INVALID_REQUEST, "Missing transport request.",
                )
                val message = request.message
                if (message.senderUid != localTakUid || !AsterPilotProtocol.targetsNode(message, peerTakUid)) {
                    return@synchronized error(
                        TransportResultCode.INVALID_REQUEST, "Message differs from the configured synthetic TAK identities.",
                    )
                }
                val envelope = try {
                    AsterPilotProtocol.encode(message)
                } catch (failure: IllegalArgumentException) {
                    return@synchronized error(
                        TransportResultCode.INVALID_REQUEST,
                        failure.message ?: "Invalid synthetic transport envelope.",
                    )
                }
                val result = current.admitOutbound(request, verifiedHostUid)
                if (result.code != TransportResultCode.ACCEPTED) return@synchronized result
                try {
                    worker.execute { submit(current, request, envelope) }
                } catch (failure: RejectedExecutionException) {
                    closed = true
                    current.close()
                    Log.e(TAG, "Pilot worker rejected admission; registration must be renewed.", failure)
                    return@synchronized error(TransportResultCode.UNAVAILABLE, "Pilot worker is unavailable.")
                }
                result
            }

        override fun cancelMessage(sessionId: String?, messageId: String?): TransportResultParcel =
            synchronized(lock) {
                when {
                    callingUid() != verifiedHostUid ->
                        error(TransportResultCode.UNAUTHORIZED, "Host caller UID mismatch.")
                    closed || !bindingActive() || session == null || session?.sessionId != sessionId ->
                        error(TransportResultCode.INACTIVE_SESSION, "Pilot session is inactive.")
                    !TransportValidator.id(messageId) ->
                        error(TransportResultCode.INVALID_REQUEST, "Invalid transport message ID.")
                    else -> error(
                        TransportResultCode.UNSUPPORTED,
                        "Aster Event publication cannot be retracted; cancellation is not offered.",
                    )
                }
            }

        override fun onSessionClosed(sessionId: String?, reason: Int) {
            synchronized(lock) {
                if (callingUid() != verifiedHostUid) throw SecurityException("Host caller UID mismatch.")
                if (session != null && session?.sessionId != sessionId) return
                closed = true
                unregistered = true
                session?.close()
            }
        }
    }

    init {
        require(verifiedHostUid >= 0)
        require(TransportValidator.id(localTakUid) && TransportValidator.id(peerTakUid) && localTakUid != peerTakUid) {
            "Invalid distinct synthetic TAK identity binding."
        }
    }

    fun register(): String {
        requireWorker()
        synchronized(lock) {
            check(!closed && bindingActive() && session == null) { "Pilot registration is not fresh or binding is inactive." }
        }
        val supported = host.hostCapabilities
        check(supported != null && supported.runtimeAvailable &&
            TransportValidator.capabilities(supported, true).code == TransportResultCode.ACCEPTED
        ) { "Host transport is unavailable." }
        val kinds = if (enableOutbound) {
            listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8)
                .filter { it in supported.outboundPayloadKinds }
        } else emptyList()
        val inboundKinds = if (enableIngress) {
            listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8).also {
                check(it.all { kind -> kind in supported.inboundPayloadKinds }) {
                    "Host does not support both synthetic inbound payload kinds."
                }
            }
        } else emptyList()
        val capabilities = TransportCapabilitiesParcel(
            outboundPayloadKinds = kinds,
            inboundPayloadKinds = inboundKinds,
            channelIds = listOf("aster"),
            maxPayloadBytes = minOf(AsterPilotProtocol.MAX_HOST_PAYLOAD_BYTES, supported.maxPayloadBytes),
            maxPendingMessages = supported.maxPendingMessages,
            runtimeAvailable = true,
            deviceReceipts = false,
            recipientReceipts = false,
        )
        check(TransportValidator.capabilities(capabilities).code == TransportResultCode.ACCEPTED) {
            "Host does not support the requested pilot payload kinds."
        }
        val registration = host.registerTransport(capabilities, callback)
        check(registration != null && registration.code == TransportResultCode.ACCEPTED &&
            TransportValidator.id(registration.sessionId)
        ) { "Host rejected synthetic pilot registration." }
        val id = requireNotNull(registration.sessionId)
        val activated = synchronized(lock) {
            if (closed || !bindingActive()) false else {
                session = TransportSession(id, verifiedHostUid, capabilities, clock)
                true
            }
        }
        if (!activated) {
            host.unregisterTransport(id)
            throw IllegalStateException("Host revoked the synthetic registration before activation.")
        }
        return id
    }

    fun close() {
        requireWorker()
        val id = synchronized(lock) {
            closed = true
            session?.close()
            if (unregistered) return
            session?.sessionId?.also { unregistered = true }
        } ?: return
        val result = host.unregisterTransport(id)
        check(result != null && result.code in setOf(TransportResultCode.ACCEPTED, TransportResultCode.INACTIVE_SESSION)) {
            "Host did not close the synthetic transport registration."
        }
    }

    /** Local fence only; the worker must still unregister and stop the native owner. */
    fun revoke() {
        synchronized(lock) {
            closed = true
            session?.close()
        }
    }

    fun expireAdmissions(): List<String> {
        requireWorker()
        val expired = synchronized(lock) {
            if (closed) emptyList() else session?.expire().orEmpty()
        }
        if (expired.isNotEmpty()) Log.w(TAG, "Pilot admissions expired; committed Events cannot be retracted.")
        return expired
    }

    private fun submit(current: TransportSession, request: TransportSendRequestParcel, envelope: ByteArray) {
        requireWorker()
        synchronized(lock) {
            if (closed || !bindingActive() || session !== current) return
        }
        if (clock() >= request.deadlineEpochMillis) {
            current.expire()
            Log.w(TAG, "Pilot admission expired before native publication.")
            return
        }
        try {
            val eventId = publish(request.message.messageId, envelope)
            check(Regex("[0-9a-f]{64}").matches(eventId)) { "Native pilot returned an invalid Event ID." }
        } catch (failure: Exception) {
            failPublication(current, request, "PUBLISH_FAILED", failure)
            return
        } catch (failure: LinkageError) {
            failPublication(current, request, "RUNTIME_UNAVAILABLE", failure)
            return
        }
        report(current, request, TransportDeliveryStage.CHANNEL_SUBMITTED, null)
    }

    private fun failPublication(
        current: TransportSession,
        request: TransportSendRequestParcel,
        failureCode: String,
        failure: Throwable,
    ) {
        try {
            report(current, request, TransportDeliveryStage.FAILED, failureCode, retire = true)
        } catch (reportFailure: Exception) {
            failure.addSuppressed(reportFailure)
        } finally {
            try {
                close()
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            } catch (cleanup: LinkageError) {
                failure.addSuppressed(cleanup)
            }
            Log.e(TAG, "Pilot publication failed; local admission revoked. Preserve Event state for recovery.", failure)
        }
    }

    private fun report(
        current: TransportSession,
        request: TransportSendRequestParcel,
        stage: Int,
        failureCode: String?,
        retire: Boolean = false,
    ) {
        val update = TransportDeliveryParcel(
            messageId = request.message.messageId,
            channelId = request.channelId,
            sequence = 1,
            stage = stage,
            errorCode = failureCode,
            detail = if (stage == TransportDeliveryStage.CHANNEL_SUBMITTED) {
                "Local Aster Event committed; remote delivery is unconfirmed."
            } else {
                "Publication failed or unconfirmed; a committed Event may still arrive."
            },
        )
        val admitted = synchronized(lock) {
            if (closed || !bindingActive() || session !== current) return
            val result = current.delivery(current.sessionId, update, verifiedHostUid)
            if (retire) {
                closed = true
                current.close()
            }
            result
        }
        if (admitted.code != TransportResultCode.ACCEPTED) {
            Log.w(TAG, "Pilot delivery state rejected (code=${admitted.code}); no receipt claimed.")
            return
        }
        try {
            val result = host.reportDelivery(current.sessionId, update)
            if (result == null || result.code != TransportResultCode.ACCEPTED) {
                Log.w(TAG, "Host rejected pilot delivery state (code=${result?.code}).")
            }
        } catch (failure: RemoteException) {
            Log.w(TAG, "Host disappeared before pilot delivery state was reported.", failure)
        }
    }

    private fun error(code: Int, detail: String): TransportResultParcel {
        Log.w(TAG, detail)
        return TransportResultParcel(code, detail = detail)
    }

    private fun requireWorker() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Pilot host calls must run off the main thread." }
    }

    private companion object {
        const val TAG = "AsterPilotHost"
    }
}
