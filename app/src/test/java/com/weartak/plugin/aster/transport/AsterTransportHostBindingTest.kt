package com.weartak.plugin.aster.transport

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.transport.TransportContract
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterTransportHostBindingTest {
    private lateinit var context: Context

    @Before
    fun packages() {
        context = RuntimeEnvironment.getApplication()
        val own = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        own.signatures = arrayOf(Signature("abcd"))
        shadowOf(context.packageManager).installPackage(own)
        installHost(HOST, HOST_UID, "abcd")
        installHost("unsigned.other.host", HOST_UID + 1, "1234")
    }

    @Test
    fun verifiedExtensionIsLeasedWithoutCallingHostAndCloseIsIdempotent() {
        val binder = LeaseBinder()
        val binding = AsterTransportHostBinding.discover(context, init(binder), HOST_UID)!!
        assertEquals(HOST_UID, binding.uid)
        assertEquals(HOST, binding.packageName)
        assertSame(binder, binding.host.asBinder())
        assertTrue(binding.isActive)
        assertEquals(1, binder.links)
        binding.close()
        binding.close()
        assertFalse(binding.isActive)
        assertEquals(1, binder.unlinks)
    }

    @Test
    fun claimedUidPackageAndSignatureAreCheckedBeforeLeasingBinder() {
        val binder = LeaseBinder()
        val valid = init(binder)
        val invalid = listOf(
            valid to HOST_UID + 1,
            valid.copy(hostPackageName = "missing.host") to HOST_UID,
            valid.copy(hostPackageName = "unsigned.other.host") to HOST_UID,
            valid.copy(hostPackageName = "unsigned.other.host", hostUid = HOST_UID + 1) to HOST_UID + 1,
            valid.copy(pluginIdExpected = "another.plugin") to HOST_UID,
        )
        for ((claim, caller) in invalid) {
            assertThrows("Rejected claim: ${claim.hostPackageName}/${claim.hostUid}/$caller", SecurityException::class.java) {
                AsterTransportHostBinding.discover(context, claim, caller)
            }
        }
        assertEquals(0, binder.links)
    }

    @Test
    fun absentExtensionPreservesLegacyButMalformedOrDeadExtensionFailsExplicitly() {
        assertNull(AsterTransportHostBinding.discover(context, null, HOST_UID))
        assertNull(AsterTransportHostBinding.discover(context, init(LeaseBinder()).copy(hostExtras = Bundle()), HOST_UID))
        for (extras in listOf(
            Bundle().apply { putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION) },
            Bundle().apply {
                putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION + 1)
                putBinder(TransportContract.EXTRA_CONTROL, LeaseBinder())
            },
            init(LeaseBinder().apply { alive = false }).hostExtras,
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                AsterTransportHostBinding.discover(context, init(LeaseBinder()).copy(hostExtras = extras), HOST_UID)
            }
        }
    }

    @Test
    fun binderDeathOrDeathDuringLinkNeverLeavesAnActiveLease() {
        val binder = LeaseBinder()
        val binding = AsterTransportHostBinding.discover(context, init(binder), HOST_UID)!!
        binder.die()
        assertFalse(binding.isActive)
        binding.close()
        val racing = LeaseBinder().apply { dieOnLink = true }
        assertThrows(RemoteException::class.java) {
            AsterTransportHostBinding.discover(context, init(racing), HOST_UID)
        }
    }

    private fun installHost(name: String, uid: Int, signature: String) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; this.uid = uid }
            signatures = arrayOf(Signature(signature))
        })
    }

    private fun init(binder: IBinder) = PluginInitParcel(
        hostPackageName = HOST,
        hostUid = HOST_UID,
        pluginIdExpected = context.packageName,
        hostExtras = Bundle().apply {
            putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
            putBinder(TransportContract.EXTRA_CONTROL, binder)
        },
    )

    private class LeaseBinder : IBinder by Binder() {
        var alive = true
        var dieOnLink = false
        var links = 0
        var unlinks = 0
        private var death: IBinder.DeathRecipient? = null

        override fun isBinderAlive() = alive

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            links++
            if (dieOnLink) throw RemoteException("Synthetic death during link")
            death = recipient
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            unlinks++
            check(death === recipient)
            death = null
            return true
        }

        fun die() {
            alive = false
            death?.binderDied()
            death = null
        }
    }

    private companion object {
        const val HOST = "signed.test.host"
        const val HOST_UID = 12042
    }
}
