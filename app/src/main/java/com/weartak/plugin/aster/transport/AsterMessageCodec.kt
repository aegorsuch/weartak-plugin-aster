package com.weartak.plugin.aster.transport

import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.TransportValidator
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Versioned Event payload, independent of Android Parcel and transport-session identities. */
internal object AsterMessageCodec {
    private const val MAGIC = 0x57415431 // WAT1
    internal const val MAX_ENVELOPE_BYTES =
        TransportContract.MAX_PAYLOAD_BYTES + 6 * (4 + TransportContract.MAX_ID_BYTES) + 18

    private val capabilities = TransportCapabilitiesParcel(
        outboundPayloadKinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
        inboundPayloadKinds = listOf(TransportPayloadKind.CHAT_UTF8, TransportPayloadKind.COT_XML_UTF8),
        channelIds = listOf("aster"),
    )

    fun encode(message: TransportMessageParcel): ByteArray {
        validate(message)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC)
            output.writeByte(message.payloadKind)
            output.writeText(message.messageId)
            output.writeText(message.senderUid)
            output.writeText(message.recipientUid)
            output.writeText(message.senderCallsign)
            output.writeText(message.workspaceId)
            output.writeText(message.externalId)
            val sentAt = message.sentAtEpochMillis
            output.writeByte(if (sentAt == null) 0 else 1)
            if (sentAt != null) output.writeLong(sentAt)
            output.writeInt(message.payload.size)
            output.write(message.payload)
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): TransportMessageParcel {
        require(bytes.size <= MAX_ENVELOPE_BYTES) { "Aster transport envelope exceeds its byte budget." }
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readInt() == MAGIC) { "Unsupported Aster transport envelope version." }
                val kind = input.readUnsignedByte()
                val messageId = input.readText(required = true)!!
                val senderUid = input.readText(required = true)!!
                val recipientUid = input.readText()
                val senderCallsign = input.readText()
                val workspaceId = input.readText()
                val externalId = input.readText()
                val sentAt = when (input.readUnsignedByte()) {
                    0 -> null
                    1 -> input.readLong()
                    else -> throw IllegalArgumentException("Invalid Aster transport timestamp marker.")
                }
                val size = input.readInt()
                require(size in 1..TransportContract.MAX_PAYLOAD_BYTES) {
                    "Invalid Aster transport payload length."
                }
                val payload = ByteArray(size)
                input.readFully(payload)
                require(input.available() == 0) { "Trailing bytes in Aster transport envelope." }
                return TransportMessageParcel(
                    messageId = messageId,
                    payloadKind = kind,
                    payload = payload,
                    senderUid = senderUid,
                    recipientUid = recipientUid,
                    senderCallsign = senderCallsign,
                    workspaceId = workspaceId,
                    externalId = externalId,
                    sentAtEpochMillis = sentAt,
                ).also(::validate)
            }
        } catch (error: EOFException) {
            throw IllegalArgumentException("Truncated Aster transport envelope.", error)
        }
    }

    private fun validate(message: TransportMessageParcel) {
        val result = TransportValidator.message(message, capabilities, outbound = true)
        require(result.code == TransportResultCode.ACCEPTED) {
            "Invalid Aster transport message: ${result.detail}"
        }
        if (message.payloadKind == TransportPayloadKind.CHAT_UTF8) {
            require(message.recipientUid != null && message.senderCallsign != null) {
                "Chat requires recipient UID and sender callsign for host CoT reconstruction."
            }
        }
    }

    private fun DataOutputStream.writeText(value: String?) {
        if (value == null) {
            writeInt(-1)
            return
        }
        val encoded = value.toByteArray(Charsets.UTF_8)
        require(strictText(encoded) == value) { "Malformed UTF-8 transport metadata." }
        writeInt(encoded.size)
        write(encoded)
    }

    private fun DataInputStream.readText(required: Boolean = false): String? {
        val size = readInt()
        if (size == -1 && !required) return null
        require(size in 1..TransportContract.MAX_ID_BYTES) { "Invalid transport metadata length." }
        val bytes = ByteArray(size)
        readFully(bytes)
        return strictText(bytes)
    }

    private fun strictText(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (error: CharacterCodingException) {
        throw IllegalArgumentException("Malformed UTF-8 transport metadata.", error)
    }
}
