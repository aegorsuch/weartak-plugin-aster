package com.weartak.plugin.aster.service

import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.sdk.DeviceStatusContract
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal class AsterHostIdentity(private val worker: Executor) {
    internal data class Identity(val uid: String, val callsign: String)

    private class Binding(
        val uid: Int,
        val packageName: String,
        val control: IWearTakPluginControl,
        val active: () -> Boolean,
    ) {
        val binder: IBinder = control.asBinder()
        lateinit var death: IBinder.DeathRecipient
        var revision = Long.MIN_VALUE
        var request = 0L
        var identity: Identity? = null
    }

    private val lock = Any()
    private var binding: Binding? = null

    fun replace(uid: Int, packageName: String, control: IWearTakPluginControl?, active: () -> Boolean) {
        val next = control?.let {
            Binding(uid, packageName, it, active).apply {
                death = IBinder.DeathRecipient { invalidate(this) }
                binder.linkToDeath(death, 0)
            }
        }
        val previous = synchronized(lock) {
            val old = binding
            binding = next
            old
        }
        previous?.let(::unlink)
        if (next != null) refresh(next)
    }

    fun clear() {
        val old = synchronized(lock) {
            val previous = binding
            binding = null
            previous
        }
        old?.let(::unlink)
    }

    fun settingsChanged(callerUid: Int, packageName: String, revision: Long) {
        val current = synchronized(lock) {
            val found = binding ?: return
            if (callerUid != found.uid || packageName != found.packageName) {
                throw SecurityException("Host settings callback does not match the authenticated host.")
            }
            if (!found.active() || !found.binder.isBinderAlive || revision <= found.revision) return
            found.revision = revision
            found
        }
        refresh(current)
    }

    fun current(): Identity? = synchronized(lock) {
        binding?.takeIf { it.active() && it.binder.isBinderAlive }?.identity
    }

    private fun invalidate(dead: Binding) {
        synchronized(lock) {
            if (binding === dead) binding = null
        }
    }

    private fun refresh(target: Binding) {
        val request = synchronized(lock) {
            if (binding !== target || !target.active() || !target.binder.isBinderAlive) return
            target.identity = null
            ++target.request
        }
        try {
            worker.execute {
                val identity = try {
                    val telemetry = target.control.deviceStatus?.telemetry
                    val uid = telemetry?.getString(DeviceStatusContract.KEY_TAK_UID)
                    val callsign = telemetry?.getString(DeviceStatusContract.KEY_CALLSIGN)
                    if (uid.isNullOrBlank() || uid != uid.trim() ||
                        uid == "WEAROS_null" || callsign.isNullOrBlank()
                    ) {
                        null
                    } else {
                        Identity(uid, callsign)
                    }
                } catch (failure: RemoteException) {
                    Log.w(TAG, "Host identity query failed", failure)
                    null
                } catch (failure: SecurityException) {
                    Log.w(TAG, "Host identity query was denied", failure)
                    null
                } catch (failure: IllegalStateException) {
                    Log.w(TAG, "Host identity query was unavailable", failure)
                    null
                }

                synchronized(lock) {
                    if (binding === target && target.request == request &&
                        target.active() && target.binder.isBinderAlive
                    ) {
                        target.identity = identity
                    }
                }
            }
        } catch (failure: RejectedExecutionException) {
            Log.e(TAG, "Host identity worker rejected refresh", failure)
        }
    }

    private fun unlink(target: Binding) {
        try {
            target.binder.unlinkToDeath(target.death, 0)
        } catch (_: NoSuchElementException) {
            // Binder death can remove the recipient before an explicit detach.
        }
    }

    private companion object {
        const val TAG = "AsterHostIdentity"
    }
}
