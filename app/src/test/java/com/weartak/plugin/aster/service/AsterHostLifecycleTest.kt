package com.weartak.plugin.aster.service

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.weartak.plugin.aster.BuildConfig
import com.weartak.plugin.aster.ui.AsterPluginActivity
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.aidl.IWearTakHostCallback
import com.weartak.plugin.sdk.aidl.IWearTakPlugin
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.DeviceStatusContract
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.model.CotReadyEventParcel
import com.weartak.plugin.sdk.model.DeviceStatusParcel
import com.weartak.plugin.sdk.model.HostSettingsParcel
import com.weartak.plugin.sdk.model.PluginErrorParcel
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.model.PluginLifecycleState
import com.weartak.plugin.sdk.model.PluginStatusParcel
import com.weartak.plugin.sdk.model.SensorEventParcel
import com.weartak.plugin.sdk.model.SharedBufferParcel
import com.weartak.plugin.sdk.transport.TransportContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterHostLifecycleTest {
    @Test
    fun launcherAndPluginNamesMatchBuildVariant() {
        val context = RuntimeEnvironment.getApplication()
        val expectedPluginName = when (BuildConfig.BUILD_TYPE) {
            "dev" -> "Aster Dev (Evaluation)"
            "debug" -> "Aster Dev"
            else -> "Aster"
        }
        val expectedActivityName = if (BuildConfig.BUILD_TYPE == "dev") {
            "WearTAK Plugin Aster Dev"
        } else {
            "WearTAK Plugin $expectedPluginName"
        }
        val activity = context.packageManager.getActivityInfo(
            ComponentName(context, AsterPluginActivity::class.java),
            0,
        )
        assertEquals(expectedActivityName, activity.loadLabel(context.packageManager).toString())
        assertEquals(expectedPluginName, context.applicationInfo.loadLabel(context.packageManager).toString())
        val binder = AsterWearTakPluginBinder(PluginLifecycleMachine(), context)
        try {
            assertEquals(expectedPluginName, binder.pluginInfo.displayName)
        } finally {
            binder.closeIdentityWorker()
        }
    }

    @Test
    fun serviceDiscoveryAndActionFailuresAreReportedWithoutNativeRuntime() {
        val service = Robolectric.buildService(AsterWearTakPluginService::class.java).create()
        try {
            val plugin = IWearTakPlugin.Stub.asInterface(
                service.get().onBind(Intent(WearTakPluginContract.ACTION_PLUGIN_SERVICE)),
            )
            assertEquals(BuildConfig.APPLICATION_ID, plugin.pluginInfo.pluginId)
            assertEquals(PluginLifecycleState.BOUND, plugin.status.state)
            assertTerminalFailure(withFixture = false, expectedMessage = "reference.bundle missing")
            assertTerminalFailure(withFixture = true, expectedMessage = "native runtime is unavailable")
            assertTransportLeases(service.get(), plugin)
        } finally {
            service.destroy()
        }
    }

    @Test
    fun legacyAndV2InitializationBothAllowStart() {
        for (legacy in listOf(true, false)) {
            val binder = boundPlugin()
            val init = hostInit()
            if (legacy) binder.initializePlugin(init, null)
            else binder.initializePluginV2(init, null, null)
            assertEquals(PluginLifecycleState.READY, binder.status.state)
            binder.startPlugin()
            assertEquals(PluginLifecycleState.RUNNING, binder.status.state)
        }
    }

    @Test
    fun hostActionsBeforeStartAndAfterStopDoNotScheduleNativeWork() {
        val binder = boundPlugin()
        binder.invokeMainUiAction(AsterPluginRuntime.ACTION_PUBLISH_EVENT, Bundle())
        assertRejected(binder)
        binder.initializePluginV2(hostInit(), null, null)
        binder.startPlugin()
        binder.stopPlugin()
        binder.invokeMainUiAction(AsterPluginRuntime.ACTION_PUBLISH_EVENT, Bundle())
        assertRejected(binder)
        assertEquals(PluginLifecycleState.STOPPED, binder.status.state)
        val beforeShutdown = binder.mainUiState
        binder.shutdownPlugin()
        binder.invokeMainUiAction("after-shutdown", Bundle())
        assertEquals(
            beforeShutdown.getString("last_action"),
            binder.mainUiState.getString("last_action"),
        )
    }

    @Test
    fun hostedSchemaReflectsCurrentErrorsWithinUtf8Budget() {
        val binder = boundPlugin()
        val message = "\u20ac".repeat(300)
        AsterPluginRuntime.rejectAction("invalid", message)
        val subtitle = binder.mainUiSchema.cards.first { it.cardId == "aster-status" }.subtitle!!
        assertTrue(subtitle.toByteArray(Charsets.UTF_8).size <= 256)
        assertTrue(message.startsWith(subtitle))
        assertTrue(subtitle.isNotEmpty())
    }

    @Test
    @Suppress("DEPRECATION")
    fun verifiedHostControlIdentityRefreshesAndIsClearedOnDetach() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        info.signatures = arrayOf(Signature("abcd"))
        shadowOf(context.packageManager).installPackage(info)
        val binder = boundPlugin()
        binder.attachHost()
        var callsign = "Alpha"
        val controlBinder = Binder()
        val control = Proxy.newProxyInstance(
            IWearTakPluginControl::class.java.classLoader,
            arrayOf(IWearTakPluginControl::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "asBinder" -> controlBinder
                "getDeviceStatus" -> DeviceStatusParcel(
                    online = false,
                    summary = "",
                    telemetry = Bundle().apply {
                        putString(DeviceStatusContract.KEY_TAK_UID, "WEAROS_test")
                        putString(DeviceStatusContract.KEY_CALLSIGN, callsign)
                    },
                )
                else -> error("Unexpected control method ${method.name}")
            }
        } as IWearTakPluginControl
        val init = PluginInitParcel(
            hostPackageName = context.packageName,
            hostUid = Binder.getCallingUid(),
            pluginIdExpected = context.packageName,
            hostExtras = Bundle().apply {
                putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
                putBinder(TransportContract.EXTRA_CONTROL, LeaseBinder())
            },
        )
        try {
            binder.initializePluginV2(init, control, null)
            awaitIdentity(binder, "Alpha")
            assertTrue(binder.mainUiState.getBoolean("host_identity_ready"))
            assertTrue(binder.status.extras.getBoolean("host_identity_ready"))
            callsign = "Bravo"
            binder.onHostSettingsChanged(
                HostSettingsParcel(
                    revision = 1,
                    hostApiVersion = 1,
                    hostPackageName = context.packageName,
                    snapshotTimeUtcMillis = 0,
                ),
            )
            awaitIdentity(binder, "Bravo")
            binder.detachHost()
            assertNull(binder.currentHostIdentity())
            assertFalse(binder.mainUiState.getBoolean("host_identity_ready"))
            assertEquals("unavailable or incomplete", binder.status.extras.getString("host_identity_status"))
        } finally {
            binder.detachHost()
            binder.closeIdentityWorker()
        }
    }

    private fun awaitIdentity(binder: AsterWearTakPluginBinder, callsign: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (binder.currentHostIdentity()?.callsign != callsign && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(callsign, binder.currentHostIdentity()?.callsign)
    }

    @Suppress("DEPRECATION")
    private fun assertTransportLeases(service: AsterWearTakPluginService, plugin: IWearTakPlugin) {
        val localBinder = plugin as AsterWearTakPluginBinder
        assertEquals(null, localBinder.activeTransportBinding())
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        info.signatures = arrayOf(Signature("abcd"))
        shadowOf(context.packageManager).installPackage(info)
        val intent = Intent(WearTakPluginContract.ACTION_PLUGIN_SERVICE)
        fun init(lease: LeaseBinder, uid: Int = Binder.getCallingUid()) = PluginInitParcel(
            hostPackageName = context.packageName,
            hostUid = uid,
            pluginIdExpected = context.packageName,
            hostExtras = Bundle().apply {
                putInt(TransportContract.EXTRA_VERSION, TransportContract.VERSION)
                putBinder(TransportContract.EXTRA_CONTROL, lease)
            },
        )
        val forged = LeaseBinder()
        assertThrows(SecurityException::class.java) {
            plugin.initializePluginV3(init(forged, Binder.getCallingUid() + 1), null, null, null)
        }
        assertEquals(PluginLifecycleState.BOUND, plugin.status.state)
        assertEquals(0, forged.links)
        val first = LeaseBinder()
        plugin.initializePluginV3(init(first), null, null, null)
        assertEquals(PluginLifecycleState.READY, plugin.status.state)
        assertEquals(1, first.links)
        assertTrue(localBinder.activeTransportBinding()!!.isActive)
        val second = LeaseBinder()
        plugin.initializePluginV3(init(second), null, null, null)
        assertEquals(1, first.unlinks)
        assertEquals(1, second.links)
        service.onUnbind(intent)
        assertEquals(1, second.unlinks)
        assertEquals(null, localBinder.activeTransportBinding())
        val unbound = LeaseBinder()
        assertThrows(IllegalStateException::class.java) {
            plugin.initializePluginV3(init(unbound), null, null, null)
        }
        assertEquals(1, unbound.unlinks)
        service.onBind(intent)
        val racing = LeaseBinder { service.onUnbind(intent) }
        assertThrows(IllegalStateException::class.java) {
            plugin.initializePluginV3(init(racing), null, null, null)
        }
        assertEquals(1, racing.unlinks)
        service.onBind(intent)
        val third = LeaseBinder()
        plugin.initializePluginV3(init(third), null, null, null)
        assertEquals(1, third.links)
        plugin.shutdownPlugin()
        assertEquals(1, third.unlinks)
    }

    private fun assertTerminalFailure(withFixture: Boolean, expectedMessage: String) {
        val context = RuntimeEnvironment.getApplication()
        AsterPluginRuntime.initialize(context)
        val bundle = File(context.filesDir, "aster-evaluation/reference.bundle")
        if (withFixture) {
            assertTrue(bundle.parentFile!!.mkdirs())
            bundle.writeText("synthetic-test-only")
        }
        val binder = boundPlugin()
        val completed = CountDownLatch(1)
        val reported = AtomicReference<PluginErrorParcel?>()
        binder.registerHostCallback(object : IWearTakHostCallback.Stub() {
            override fun onSensorEvent(event: SensorEventParcel?) = Unit
            override fun onSensorBatchEvent(events: MutableList<SensorEventParcel>?) = Unit
            override fun onCotReadyEvent(event: CotReadyEventParcel?) = Unit
            override fun onPluginSettingsSchemaChanged() = Unit
            override fun onPluginSettingsValuesChanged() = Unit
            override fun onPluginMainUiSchemaChanged() = Unit
            override fun onPluginMainUiStateChanged() = Unit
            override fun onPluginStatusChanged(status: PluginStatusParcel?) = Unit
            override fun onSharedBufferAvailable(buffer: SharedBufferParcel?) = Unit
            override fun onPluginError(error: PluginErrorParcel?) {
                reported.set(error)
                completed.countDown()
            }
        })
        try {
            binder.initializePluginV2(hostInit(), null, null)
            binder.startPlugin()
            binder.invokeMainUiAction(AsterPluginRuntime.ACTION_PUBLISH_EVENT, Bundle())
            assertTrue("No terminal error callback", completed.await(10, TimeUnit.SECONDS))
            val state = binder.mainUiState
            assertFalse(state.getBoolean("action_pending"))
            assertEquals("failed", state.getString("action_state"))
            assertTrue(state.getString("last_message")!!.contains(expectedMessage))
            assertTrue(reported.get()!!.message.contains(expectedMessage))
            val hostedStatus = binder.mainUiSchema.cards.first { it.cardId == "aster-status" }
            assertEquals(state.getString("last_message"), hostedStatus.subtitle)
        } finally {
            binder.shutdownPlugin()
            if (withFixture) assertTrue(bundle.delete())
        }
    }

    private fun boundPlugin(): AsterWearTakPluginBinder {
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        return AsterWearTakPluginBinder(lifecycle, RuntimeEnvironment.getApplication())
    }

    private fun hostInit() = PluginInitParcel(
        hostPackageName = "com.weartak.test.host",
        hostUid = 12345,
        pluginIdExpected = BuildConfig.APPLICATION_ID,
        hostExtras = Bundle(),
    )

    private fun assertRejected(binder: AsterWearTakPluginBinder) {
        val state = binder.mainUiState
        assertEquals("failed", state.getString("action_state"))
        assertFalse(state.getBoolean("action_pending"))
        assertTrue(state.getString("last_message")!!.contains("Start the Aster plugin"))
    }

    private class LeaseBinder(private val onLink: () -> Unit = {}) : IBinder by Binder() {
        var links = 0
        var unlinks = 0
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            links++
            onLink()
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            unlinks++
            return true
        }
    }
}
