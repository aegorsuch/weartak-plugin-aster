package com.weartak.plugin.aster.transport

import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AsterMessageCodecTest {
    @Test
    fun chatAndCotPreservePayloadAndAllHostMetadata() {
        for (message in listOf(
            chat(),
            chat().copy(
                payloadKind = TransportPayloadKind.COT_XML_UTF8,
                payload = "<event uid=\"synthetic\"><detail/></event>".toByteArray(),
                recipientUid = null,
                senderCallsign = null,
                workspaceId = null,
                externalId = null,
                sentAtEpochMillis = null,
            ),
        )) {
            assertMessageEquals(message, AsterMessageCodec.decode(AsterMessageCodec.encode(message)))
        }
    }

    @Test
    fun fullPayloadAndMultibyteMetadataFitEnvelopeBudgetWithoutTruncation() {
        val prefix = "<event><detail><remarks>"
        val suffix = "</remarks></detail></event>"
        val payload = (prefix + "x".repeat(
            TransportContract.MAX_PAYLOAD_BYTES - prefix.length - suffix.length,
        ) + suffix).toByteArray()
        val message = chat().copy(
            payloadKind = TransportPayloadKind.COT_XML_UTF8,
            payload = payload,
            messageId = "m".repeat(128),
            senderUid = "s".repeat(128),
            recipientUid = "r".repeat(128),
            senderCallsign = "\u20ac".repeat(42) + "ab",
            workspaceId = "w".repeat(128),
            externalId = "e".repeat(128),
        )
        val encoded = AsterMessageCodec.encode(message)
        assertEquals(49_962, encoded.size)
        assertMessageEquals(message, AsterMessageCodec.decode(encoded))
        assertThrows(IllegalArgumentException::class.java) {
            AsterMessageCodec.encode(message.copy(payload = payload + 120.toByte()))
        }
    }

    @Test
    fun malformedFramesAreRejectedBeforeAllocatingUnboundedFields() {
        val encoded = AsterMessageCodec.encode(chat())
        val payloadLengthOffset = encoded.size - chat().payload.size - 4
        val malformed = listOf(
            encoded.copyOf(encoded.size - 1),
            encoded + 0.toByte(),
            encoded.clone().apply { this[3] = 50 },
            encoded.clone().apply { ByteBuffer.wrap(this).putInt(5, Int.MAX_VALUE) },
            encoded.clone().apply { ByteBuffer.wrap(this).putInt(5, -1) },
            encoded.clone().apply { this[9] = 0xc3.toByte() },
            encoded.clone().apply { ByteBuffer.wrap(this).putInt(payloadLengthOffset, Int.MAX_VALUE) },
            encoded.clone().apply { ByteBuffer.wrap(this).putInt(payloadLengthOffset, -1) },
            ByteArray(AsterMessageCodec.MAX_ENVELOPE_BYTES + 1),
        )
        for (bytes in malformed) {
            assertThrows(IllegalArgumentException::class.java) { AsterMessageCodec.decode(bytes) }
        }
    }

    @Test
    fun invalidChatUtf8KindsAndLossyMetadataAreRejected() {
        for (message in listOf(
            chat().copy(recipientUid = null),
            chat().copy(senderCallsign = null),
            chat().copy(payload = byteArrayOf(0xc3.toByte())),
            chat().copy(payload = byteArrayOf(0)),
            chat().copy(payloadKind = 100),
            chat().copy(messageId = "\ud800"),
            chat().copy(sentAtEpochMillis = -1),
        )) {
            assertThrows(IllegalArgumentException::class.java) { AsterMessageCodec.encode(message) }
        }
    }

    private fun chat() = TransportMessageParcel(
        messageId = "synthetic-message",
        payloadKind = TransportPayloadKind.CHAT_UTF8,
        payload = "Synthetic chat \u20ac".toByteArray(),
        senderUid = "synthetic-sender",
        recipientUid = "synthetic-recipient",
        senderCallsign = "Synthetic",
        workspaceId = "synthetic-workspace",
        externalId = "synthetic-chat-id",
        sentAtEpochMillis = 1_000,
    )

    private fun assertMessageEquals(expected: TransportMessageParcel, actual: TransportMessageParcel) {
        assertArrayEquals(expected.payload, actual.payload)
        assertEquals(expected.copy(payload = actual.payload), actual)
    }
}
