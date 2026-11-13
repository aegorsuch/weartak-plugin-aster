package com.weartak.plugin.aster.transport

import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

internal data class AsterInboxEntry(
    val eventId: String,
    val publisher: String,
    val message: TransportMessageParcel,
)

/** Retained pilot inbox; host admission never authorizes deleting a durable copy. */
internal class AsterPilotInbox(private val directory: Path) {
    init {
        require(directory.isAbsolute) { "Pilot inbox path must be absolute." }
        if (!Files.exists(directory, NOFOLLOW_LINKS)) {
            Files.createDirectory(
                directory,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
            FileChannel.open(directory.parent, READ).use { it.force(true) }
        }
        check(!Files.isSymbolicLink(directory) && Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            "Pilot inbox must be a private directory, not a symlink."
        }
        check(Files.getPosixFilePermissions(directory) == PosixFilePermissions.fromString("rwx------")) {
            "Pilot inbox must have owner-only permissions."
        }
        syncDirectory()
    }

    @Synchronized
    fun retain(
        eventId: String,
        publisher: String,
        logicalKey: ByteArray,
        envelope: ByteArray,
    ): TransportMessageParcel {
        require(IDENTITY.matches(eventId) && IDENTITY.matches(publisher)) {
            "Invalid source-authenticated pilot identity."
        }
        val message = AsterMessageCodec.decode(envelope)
        require(
            logicalKey.contentEquals(("weartak-transport/" + message.messageId).toByteArray(Charsets.UTF_8)),
        ) { "Native logical key does not match the transport message ID." }
        val record = encode(eventId, publisher, envelope)
        val destination = directory.resolve("$eventId.event")
        if (Files.exists(destination, NOFOLLOW_LINKS)) {
            check(readRecord(destination).contentEquals(record)) {
                "Retained Event identity has conflicting contents."
            }
        } else {
            check(eventFiles().size < TransportContract.MAX_PENDING_MESSAGES) {
                "Pilot inbox is full; host admission is not a durable delivery receipt."
            }
            val pending = directory.resolve("$eventId.pending")
            FileChannel.open(
                pending,
                setOf<OpenOption>(CREATE, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            ).use { output ->
                Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString("rw-------"))
                val bytes = ByteBuffer.wrap(record)
                while (bytes.hasRemaining()) output.write(bytes)
                output.force(true)
            }
            Files.move(pending, destination, ATOMIC_MOVE)
        }
        syncDirectory()
        return message
    }

    @Synchronized
    fun entries(): List<AsterInboxEntry> = eventFiles().map { file ->
        val record = readRecord(file)
        val body = record.copyOfRange(0, record.size - DIGEST_BYTES)
        check(MessageDigest.isEqual(digest(body), record.copyOfRange(body.size, record.size))) {
            "Retained pilot Event failed its integrity check."
        }
        DataInputStream(ByteArrayInputStream(body)).use { input ->
            check(input.readInt() == MAGIC) { "Unsupported pilot inbox version." }
            val eventId = ByteArray(64).also(input::readFully).toString(Charsets.US_ASCII)
            val publisher = ByteArray(64).also(input::readFully).toString(Charsets.US_ASCII)
            check(IDENTITY.matches(eventId) && IDENTITY.matches(publisher)) {
                "Invalid retained pilot identity."
            }
            check(file.fileName.toString() == "$eventId.event") { "Retained Event filename differs." }
            val size = input.readInt()
            check(size in 1..AsterMessageCodec.MAX_ENVELOPE_BYTES && input.available() == size) {
                "Invalid retained pilot envelope length."
            }
            val envelope = ByteArray(size).also(input::readFully)
            AsterInboxEntry(eventId, publisher, AsterMessageCodec.decode(envelope))
        }
    }

    private fun eventFiles(): List<Path> = Files.list(directory).use { paths ->
        paths.filter { it.fileName.toString().endsWith(".event") }
            .limit(TransportContract.MAX_PENDING_MESSAGES.toLong() + 1)
            .sorted().iterator().asSequence().toList().also { files ->
            check(files.size <= TransportContract.MAX_PENDING_MESSAGES) { "Pilot inbox exceeds its limit." }
            check(files.all { EVENT_FILE.matches(it.fileName.toString()) }) {
                "Invalid pilot inbox filename."
            }
        }
    }

    private fun readRecord(path: Path): ByteArray {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)) {
            "Retained pilot Event must be a regular file."
        }
        check(Files.size(path) in MIN_RECORD_BYTES.toLong()..MAX_RECORD_BYTES.toLong()) {
            "Retained pilot Event exceeds its byte budget."
        }
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            val bytes = ByteArray(MAX_RECORD_BYTES + 1)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count < 0) break
                check(count > 0) { "Pilot inbox read did not advance." }
                size += count
            }
            check(size in MIN_RECORD_BYTES..MAX_RECORD_BYTES) { "Invalid pilot inbox record size." }
            bytes.copyOf(size)
        }
    }

    private fun encode(eventId: String, publisher: String, envelope: ByteArray): ByteArray {
        val body = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(MAGIC)
                output.write(eventId.toByteArray(Charsets.US_ASCII))
                output.write(publisher.toByteArray(Charsets.US_ASCII))
                output.writeInt(envelope.size)
                output.write(envelope)
            }
        }.toByteArray()
        return body + digest(body)
    }

    private fun syncDirectory() {
        FileChannel.open(directory, READ).use { it.force(true) }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private companion object {
        const val MAGIC = 0x57414931 // WAI1
        const val DIGEST_BYTES = 32
        const val MIN_RECORD_BYTES = 4 + 64 + 64 + 4 + 1 + DIGEST_BYTES
        const val MAX_RECORD_BYTES = MIN_RECORD_BYTES - 1 + AsterMessageCodec.MAX_ENVELOPE_BYTES
        val IDENTITY = Regex("[0-9a-f]{64}")
        val EVENT_FILE = Regex("[0-9a-f]{64}\\.event")
    }
}
