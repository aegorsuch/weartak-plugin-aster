package com.weartak.plugin.aster.transport

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterNativeOwnershipTest {
    @Test
    fun residentOwnershipRejectsDiagnosticsOtherOwnersAndStaleHandlesBeforeIo() = worker {
        val ownership = AsterNativeOwnership()
        val first = Any()
        val second = Any()
        ownership.startPilot(first) {}
        assertThrows(IllegalStateException::class.java) {
            ownership.diagnostic { fail("Competing diagnostic opened mission state") }
        }
        assertThrows(IllegalStateException::class.java) {
            ownership.startPilot(second) { fail("Competing peer opened mission state") }
        }
        assertThrows(IllegalStateException::class.java) {
            ownership.pilot(second) { fail("Wrong owner published") }
        }
        assertThrows(IllegalStateException::class.java) {
            ownership.stopPilot(second) { fail("Wrong owner stopped peer") }
        }
        assertEquals("published", ownership.pilot(first) { "published" })
        ownership.stopPilot(first) {}
        ownership.startPilot(second) {}
        assertThrows(IllegalStateException::class.java) {
            ownership.pilot(first) { fail("Stale owner published through replacement") }
        }
        assertThrows(IllegalStateException::class.java) {
            ownership.stopPilot(first) { fail("Stale owner stopped replacement") }
        }
        ownership.stopPilot(second) {}
        ownership.stopPilot(second) { fail("Repeated shutdown performed I/O") }
        assertEquals("reopened", ownership.diagnostic { "reopened" })
    }

    @Test
    fun uncertainStartupOrShutdownRequiresRestartInsteadOfReopeningState() = worker {
        for (failStartup in listOf(true, false)) {
            val ownership = AsterNativeOwnership()
            val owner = Any()
            if (failStartup) {
                assertThrows(IllegalStateException::class.java) {
                    ownership.startPilot(owner) { throw IllegalStateException("Unconfirmed startup") }
                }
            } else {
                ownership.startPilot(owner) {}
                assertThrows(IllegalStateException::class.java) {
                    ownership.stopPilot(owner) { throw IllegalStateException("Unconfirmed shutdown") }
                }
            }
            assertThrows(IllegalStateException::class.java) { ownership.diagnostic { fail("Unsafe reopen") } }
            assertThrows(IllegalStateException::class.java) { ownership.startPilot(Any()) { fail("Unsafe restart") } }
            assertThrows(IllegalStateException::class.java) { ownership.pilot(owner) { fail("Uncertain peer used") } }
        }
    }

    @Test
    fun diagnosticFailureReleasesOnlyItsBoundedLeaseAndMainThreadNeverPerformsIo() {
        val ownership = AsterNativeOwnership()
        assertThrows(IllegalStateException::class.java) {
            ownership.diagnostic { fail("Main-thread native I/O") }
        }
        worker {
            assertThrows(IllegalArgumentException::class.java) {
                ownership.diagnostic { throw IllegalArgumentException("Bounded diagnostic failed") }
            }
            assertEquals("retry", ownership.diagnostic { "retry" })
        }
    }

    private fun worker(action: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit(Callable { action() }).get(20, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }
}
