package com.weartak.plugin.aster.transport

import android.os.Binder
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Worker-owned synthetic lifecycle. No service activates it without provisioning. */
internal class AsterPilotController(
    private val binding: AsterTransportHostBinding,
    private val node: AsterPilotNode,
    private val worker: Executor,
    private val localTakUid: String,
    private val peerTakUid: String,
    private val callingUid: () -> Int = Binder::getCallingUid,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ingress: AsterPilotIngressOperations? = null,
    private val enableOutbound: Boolean = true,
    private val ready: () -> Boolean = { true },
) {
    private val lock = Any()
    private var session: AsterPilotHostSession? = null
    @Volatile
    private var revoked = false
    private var started = false
    private var closed = false
    private var ownerThread: Thread? = null
    private var scheduledTicks: ScheduledFuture<*>? = null

    fun startScheduled(): String {
        check(worker is ScheduledExecutorService) { "Scheduled pilot requires its serialized scheduled worker." }
        val id = start()
        try {
            scheduledTicks = worker.scheduleWithFixedDelay(::scheduledTick, 1, 1, TimeUnit.SECONDS)
            return id
        } catch (failure: RejectedExecutionException) {
            cleanupAfterFailure(failure)
            throw failure
        }
    }

    fun start(): String {
        requireWorker()
        synchronized(lock) {
            check(!revoked && !closed && session == null && !started && bindingActive()) {
                "Synthetic pilot is not fresh or host binding is inactive."
            }
        }
        try {
            val candidate = AsterPilotHostSession(
                binding.host, binding.uid, localTakUid, peerTakUid, worker, node::publish,
                callingUid, clock, ::bindingActive, enableIngress = ingress != null,
                enableOutbound = enableOutbound,
            )
            val alreadyRevoked = synchronized(lock) {
                session = candidate
                revoked
            }
            if (alreadyRevoked) candidate.revoke()
            check(bindingActive()) { "Host binding was revoked before native startup." }
            node.start()
            started = true
            return candidate.register()
        } catch (failure: Exception) {
            cleanupAfterFailure(failure)
            throw failure
        } catch (failure: LinkageError) {
            cleanupAfterFailure(failure)
            throw failure
        }
    }

    /** Caller schedules this on the same worker; no expiry means Event retraction or host receipt. */
    fun tick() {
        requireWorker()
        if (!bindingActive() || session?.isActive != true) {
            close()
            throw IllegalStateException("Synthetic pilot host binding was revoked.")
        }
        check(started && !closed) { "Synthetic pilot is not running." }
        try {
            val current = requireNotNull(session)
            current.expireAdmissions()
            ingress?.let { pilotIngress ->
                val id = current.activeSessionId()
                val requireReady = {
                    check(bindingActive() && current.activeSessionId() == id) {
                        "Synthetic pilot host binding was revoked."
                    }
                }
                pilotIngress.admitRetained(binding.host, id, requireReady)
                requireReady()
                pilotIngress.retainNext()
                pilotIngress.admitRetained(binding.host, id, requireReady)
            }
        } catch (failure: Exception) {
            cleanupAfterFailure(failure)
            throw failure
        } catch (failure: LinkageError) {
            cleanupAfterFailure(failure)
            throw failure
        }
    }

    /** Safe on a Binder/lifecycle thread. It never waits for native or host I/O. */
    fun revoke() {
        val current = synchronized(lock) {
            revoked = true
            session
        }
        current?.revoke()
    }

    fun close() {
        requireWorker()
        revoke()
        scheduledTicks?.cancel(false)
        if (closed) return
        closed = true
        var failure: Exception? = null
        try {
            session?.close()
        } catch (error: Exception) {
            failure = error
        }
        if (started) {
            started = false
            try {
                node.stop()
            } catch (error: Exception) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            } catch (error: LinkageError) {
                failure?.let(error::addSuppressed)
                throw error
            }
        }
        failure?.let { throw it }
    }

    private fun bindingActive(): Boolean = !revoked && binding.isActive && ready()

    private fun scheduledTick() {
        try {
            tick()
        } catch (failure: Exception) {
            revoke()
            cleanupAfterFailure(failure)
            Log.e("AsterPilotController", "Scheduled pilot lifecycle failed; admission revoked.", failure)
            throw failure
        } catch (failure: LinkageError) {
            revoke()
            cleanupAfterFailure(failure)
            Log.e("AsterPilotController", "Scheduled pilot runtime failed; admission revoked.", failure)
            throw failure
        }
    }

    private fun cleanupAfterFailure(failure: Throwable) {
        try {
            close()
        } catch (cleanup: Exception) {
            failure.addSuppressed(cleanup)
        } catch (cleanup: LinkageError) {
            failure.addSuppressed(cleanup)
        }
    }

    private fun requireWorker() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Pilot lifecycle must run off the main thread." }
        val current = Thread.currentThread()
        synchronized(lock) {
            if (ownerThread == null) ownerThread = current
            check(ownerThread === current) { "Pilot lifecycle requires one serialized worker thread." }
        }
    }
}
