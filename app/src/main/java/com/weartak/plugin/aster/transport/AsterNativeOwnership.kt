package com.weartak.plugin.aster.transport

import android.os.Looper

/** One process owns the existing mission/counter store; failed lifecycle transitions fail closed. */
internal class AsterNativeOwnership {
    private enum class State { IDLE, DIAGNOSTIC, STARTING, PILOT, STOPPING, FAILED }
    private var state = State.IDLE
    private var pilotOwner: Any? = null

    @Synchronized
    fun <T> diagnostic(operation: () -> T): T {
        requireWorker()
        check(state == State.IDLE) { "Native state is already owned or requires an app restart." }
        state = State.DIAGNOSTIC
        try {
            return operation()
        } finally {
            state = State.IDLE
        }
    }

    @Synchronized
    fun startPilot(owner: Any, operation: () -> Unit) {
        requireWorker()
        check(state == State.IDLE) { "Native state is already owned or requires an app restart." }
        state = State.STARTING
        pilotOwner = owner
        var completed = false
        try {
            operation()
            completed = true
        } finally {
            state = if (completed) State.PILOT else State.FAILED
        }
    }

    @Synchronized
    fun <T> pilot(owner: Any, operation: () -> T): T {
        requireWorker()
        check(state == State.PILOT && pilotOwner === owner) { "Native pilot does not own the mission state." }
        return operation()
    }

    @Synchronized
    fun stopPilot(owner: Any, operation: () -> Unit) {
        requireWorker()
        if (state == State.IDLE) return
        check(state == State.PILOT && pilotOwner === owner) {
            "Native pilot owner differs or lifecycle is uncertain; an app restart may be required."
        }
        state = State.STOPPING
        var completed = false
        try {
            operation()
            completed = true
        } finally {
            state = if (completed) State.IDLE else State.FAILED
            if (completed) pilotOwner = null
        }
    }

    private fun requireWorker() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Native ownership requires a worker thread." }
    }
}
