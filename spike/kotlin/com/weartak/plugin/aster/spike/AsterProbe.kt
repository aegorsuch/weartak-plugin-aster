package com.weartak.plugin.aster.spike

import android.content.Context

object AsterProbe {
    init {
        System.loadLibrary("weartak_aster_spike")
    }

    @JvmStatic
    external fun initialize(context: Context)

    @JvmStatic
    external fun configureControlDirectory(directory: String): String

    /** Public synthetic carrier/mission IDs from the exact state used by startPilot. */
    @JvmStatic
    external fun describePilot(state: String, referenceBundle: String): String

    @JvmStatic
    external fun startPilot(state: String, referenceBundle: String, bind: String, peer: String): String

    @JvmStatic
    external fun publishPilot(messageId: String, envelope: ByteArray): String

    /** Event ID, authenticated publisher, signed logical key, and opaque message envelope. */
    @JvmStatic
    external fun pollPilot(): Array<ByteArray>?

    @JvmStatic
    external fun acknowledgePilot(eventId: String): String

    @JvmStatic
    external fun stopPilot(): String

    @JvmStatic
    external fun validateSecurity(root: String, mode: String): String

    @JvmStatic
    external fun describePeer(root: String): String

    @JvmStatic
    external fun runIndependentPeer(
        root: String, peer: String, bind: String, receiver: Boolean, eventId: String,
    ): String

    @JvmStatic
    external fun reconnect(
        root: String,
        publisherBundle: String,
        receiverBundle: String,
        eventId: String,
    ): String

    @JvmStatic
    external fun publishAndQuery(
        stateDirectory: String,
        referenceBundle: String,
        scope: String,
        topic: String,
        initializeJournal: Boolean,
    ): String

    @JvmStatic
    external fun readAfterRestart(
        stateDirectory: String,
        referenceBundle: String,
        scope: String,
        topic: String,
        eventId: String,
        ownPublisher: Boolean = true,
    ): String
}
