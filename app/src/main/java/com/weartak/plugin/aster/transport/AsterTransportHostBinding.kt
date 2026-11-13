package com.weartak.plugin.aster.transport

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportHostSupport
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import java.util.concurrent.atomic.AtomicBoolean

/** Authenticated optional extension lease; discovering it does not register a route. */
internal class AsterTransportHostBinding private constructor(
    val uid: Int,
    val packageName: String,
    val host: IPluginTransportHostV1,
) : AutoCloseable {
    private val active = AtomicBoolean(true)
    private val binder = host.asBinder()
    private val death = IBinder.DeathRecipient { active.set(false) }

    val isActive: Boolean
        get() = active.get() && binder.isBinderAlive

    init {
        binder.linkToDeath(death, 0)
    }

    override fun close() {
        if (active.getAndSet(false)) binder.unlinkToDeath(death, 0)
    }

    companion object {
        fun discover(
            context: Context,
            init: PluginInitParcel?,
            callingUid: Int = Binder.getCallingUid(),
        ): AsterTransportHostBinding? {
            val extras = init?.hostExtras ?: return null
            if (!extras.containsKey(TransportContract.EXTRA_VERSION) &&
                !extras.containsKey(TransportContract.EXTRA_CONTROL)
            ) return null

            if (callingUid < 0 || init.hostUid != callingUid) {
                throw SecurityException("Transport initialization caller UID mismatch.")
            }
            if (init.pluginIdExpected != context.packageName) {
                throw SecurityException("Transport initialization targets a different plugin.")
            }
            val manager = context.packageManager
            val application = try {
                manager.getApplicationInfo(init.hostPackageName, 0)
            } catch (failure: PackageManager.NameNotFoundException) {
                throw SecurityException("Transport initialization package is not installed.", failure)
            }
            if (application.uid != callingUid) {
                throw SecurityException("Transport initialization package does not belong to caller.")
            }
            if (manager.checkSignatures(context.packageName, init.hostPackageName) != PackageManager.SIGNATURE_MATCH) {
                throw SecurityException("Transport initialization requires the plugin's trusted signing identity.")
            }
            val host = TransportHostSupport.fromInit(init)
                ?: throw IllegalArgumentException("Host supplied an unsupported or unavailable transport extension.")
            return AsterTransportHostBinding(callingUid, init.hostPackageName, host)
        }
    }
}
