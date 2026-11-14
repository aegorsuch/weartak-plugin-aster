package com.weartak.plugin.aster.transport

import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import java.security.MessageDigest

internal object AsterPilotProtocol {
    // Upstream's example publication journal accepts at most 4,096-byte intents and 64-byte keys.
    const val MAX_ENVELOPE_BYTES = 4096
    const val MAX_HOST_PAYLOAD_BYTES = MAX_ENVELOPE_BYTES -
        (AsterMessageCodec.MAX_ENVELOPE_BYTES - TransportContract.MAX_PAYLOAD_BYTES)

    fun targetsNode(message: TransportMessageParcel, nodeUid: String): Boolean =
        message.recipientUid == null ||
            message.recipientUid == nodeUid ||
            (message.payloadKind == TransportPayloadKind.CHAT_UTF8 && message.recipientUid == "All Chat Rooms")

    fun logicalKey(messageId: String): ByteArray =
        "weartak-transport/".toByteArray(Charsets.UTF_8) +
            MessageDigest.getInstance("SHA-256").digest(messageId.toByteArray(Charsets.UTF_8))

    fun encode(message: TransportMessageParcel): ByteArray {
        require(message.payload.size <= MAX_HOST_PAYLOAD_BYTES) {
            "Transport payload exceeds the $MAX_HOST_PAYLOAD_BYTES-byte synthetic pilot budget."
        }
        return AsterMessageCodec.encode(message).also { envelope ->
            require(envelope.size <= MAX_ENVELOPE_BYTES) { "Transport envelope exceeds the synthetic pilot budget." }
        }
    }

    fun decode(envelope: ByteArray): TransportMessageParcel {
        require(envelope.size <= MAX_ENVELOPE_BYTES) { "Transport envelope exceeds the synthetic pilot budget." }
        return AsterMessageCodec.decode(envelope).also { message ->
            require(message.payload.size <= MAX_HOST_PAYLOAD_BYTES) {
                "Transport payload exceeds the $MAX_HOST_PAYLOAD_BYTES-byte synthetic pilot budget."
            }
        }
    }
}
