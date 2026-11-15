package com.weartak.plugin.aster.service

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import com.weartak.plugin.sdk.DeviceStatusContract
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.model.DeviceStatusParcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterHostIdentityTest {
    @Test
    fun offlineIdentityRequiresUidAndCallsignAndRefreshesOnlyForAuthenticatedRevisions() {
        val queue = Queue()
        val tracker = AsterHostIdentity(queue)
        val host = Host()
        tracker.replace(42, "host", host.control) { true }
        queue.runNext()
        assertNull(tracker.current())

        host.uid = "WEAROS_123"
        host.callsign = "Alpha"
        assertThrows(SecurityException::class.java) {
            tracker.settingsChanged(43, "host", 1)
        }
        tracker.settingsChanged(42, "host", 2)
        queue.runNext()
        assertEquals(AsterHostIdentity.Identity("WEAROS_123", "Alpha"), tracker.current())

        host.callsign = "Bravo"
        tracker.settingsChanged(42, "host", 1)
        assertEquals(0, queue.size)
        tracker.settingsChanged(42, "host", 3)
        assertNull(tracker.current())
        queue.runNext()
        assertEquals(AsterHostIdentity.Identity("WEAROS_123", "Bravo"), tracker.current())

        host.uid = "WEAROS_null"
        tracker.settingsChanged(42, "host", 4)
        queue.runNext()
        assertNull(tracker.current())
        host.uid = "WEAROS_123"
        host.callsign = " "
        tracker.settingsChanged(42, "host", 5)
        queue.runNext()
        assertNull(tracker.current())
    }

    @Test
    fun rebindAndDeathDiscardPendingQueriesAndResetRevision() {
        val queue = Queue()
        val tracker = AsterHostIdentity(queue)
        val first = Host().apply { uid = "first"; callsign = "One" }
        val second = Host().apply { uid = "second"; callsign = "Two" }
        tracker.replace(42, "host", first.control) { true }
        tracker.settingsChanged(42, "host", 10)
        tracker.replace(42, "host", second.control) { true }
        queue.runNext()
        queue.runNext()
        assertNull(tracker.current())
        queue.runNext()
        assertEquals(AsterHostIdentity.Identity("second", "Two"), tracker.current())
        second.callsign = "Updated"
        tracker.settingsChanged(42, "host", 1)
        second.binder.die()
        queue.runNext()
        assertNull(tracker.current())
    }

    @Test
    fun inactiveTransportFencesCachedIdentity() {
        val queue = Queue()
        val tracker = AsterHostIdentity(queue)
        val host = Host().apply { uid = "uid"; callsign = "Callsign" }
        var active = true
        tracker.replace(42, "host", host.control) { active }
        queue.runNext()
        assertEquals(AsterHostIdentity.Identity("uid", "Callsign"), tracker.current())
        active = false
        assertNull(tracker.current())
    }

    @Test
    fun failedQueryClearsIdentityAndLaterSnapshotCanRecover() {
        val queue = Queue()
        val tracker = AsterHostIdentity(queue)
        val host = Host().apply { uid = "uid"; callsign = "Callsign" }
        tracker.replace(42, "host", host.control) { true }
        queue.runNext()
        assertEquals(AsterHostIdentity.Identity("uid", "Callsign"), tracker.current())
        host.onQuery = { throw RemoteException("closed") }
        tracker.settingsChanged(42, "host", 1)
        queue.runNext()
        assertNull(tracker.current())
        host.onQuery = {}
        tracker.settingsChanged(42, "host", 2)
        queue.runNext()
        assertEquals(AsterHostIdentity.Identity("uid", "Callsign"), tracker.current())
    }

    @Test
    fun lateInFlightResultCannotSurviveDetach() {
        val worker = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val host = Host().apply {
            uid = "uid"
            callsign = "Callsign"
            onQuery = {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val tracker = AsterHostIdentity(worker)
        try {
            tracker.replace(42, "host", host.control) { true }
            check(started.await(10, TimeUnit.SECONDS))
            tracker.clear()
            release.countDown()
            worker.submit {}.get(10, TimeUnit.SECONDS)
            assertNull(tracker.current())
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    private class Queue : Executor {
        private val tasks = ArrayDeque<Runnable>()
        val size: Int get() = tasks.size
        override fun execute(command: Runnable) { tasks.add(command) }
        fun runNext() { tasks.removeFirst().run() }
    }

    private class Host {
        var uid: String? = null
        var callsign: String? = null
        var onQuery: () -> Unit = {}
        val binder = DeathBinder()
        val control = Proxy.newProxyInstance(
            IWearTakPluginControl::class.java.classLoader,
            arrayOf(IWearTakPluginControl::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "asBinder" -> binder
                "getDeviceStatus" -> {
                    onQuery()
                    DeviceStatusParcel(
                        online = false,
                        summary = "",
                        telemetry = Bundle().apply {
                            uid?.let { putString(DeviceStatusContract.KEY_TAK_UID, it) }
                            callsign?.let { putString(DeviceStatusContract.KEY_CALLSIGN, it) }
                        },
                    )
                }
                else -> error("Unexpected control method ${method.name}")
            }
        } as IWearTakPluginControl
    }

    private class DeathBinder : IBinder by Binder() {
        private var recipient: IBinder.DeathRecipient? = null
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            this.recipient = recipient
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            this.recipient = null
            return true
        }
        fun die() { recipient?.binderDied() }
    }
}
