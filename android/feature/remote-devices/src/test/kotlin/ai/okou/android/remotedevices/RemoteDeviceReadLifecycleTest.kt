package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceReadLifecycleTest : RemoteDeviceDirectoryFixture() {
    private val directory = mutableListOf<Long>()
    private val cloud = mutableListOf<Long>()
    private val releases = mutableListOf<Long>()

    private fun TestScope.rateLimit(requests: MutableList<Long>): Nothing {
        requests += currentTime
        throw httpError(429, retryAfter = 9)
    }

    private fun TestScope.openRateLimitedCatalog(h: Harness) {
        h.service.listDevicesHandler = { rateLimit(directory) }
        h.service.cloudUsageHandler = { rateLimit(cloud) }
        h.service.releasesHandler = { rateLimit(releases) }
        runStep { h.model.setOpen(true) }
    }

    private fun assertCatalogRequests(vararg times: Long) {
        assertEquals("Directory", times.toList(), directory)
        assertEquals("Cloud usage", times.toList(), cloud)
        assertEquals("Releases", times.toList(), releases)
    }

    @Test
    fun quickReturnKeepsTheDeadlineAndRemainingAttempts() = runHarness { h ->
        openRateLimitedCatalog(h)
        advanceTimeBy(1_000)
        h.model.foregroundChanged(false)
        resync(h)
        advanceTimeBy(1_000)
        runStep { h.model.foregroundChanged(true) }
        advanceUntilIdle()

        assertCatalogRequests(0, 9_000, 18_000)
        assertEquals(RemoteDeviceReadFailure.Transient, h.ui.directoryFailure)
        assertTrue(h.ui.cloudFailed)
    }

    @Test
    fun retriesDoNotDispatchWhileBackgrounded() = runHarness { h ->
        openRateLimitedCatalog(h)
        h.model.foregroundChanged(false)
        advanceTimeBy(10_000)
        assertCatalogRequests(0)

        runStep { h.model.foregroundChanged(true) }
        assertCatalogRequests(0, 10_000)
        h.model.setOpen(false)
    }

    @Test
    fun losingWorkspaceAccessStopsTheScheduledReads() = runHarness { h ->
        openRateLimitedCatalog(h)
        h.model.foregroundChanged(false)
        h.authorized = false
        runStep { h.model.foregroundChanged(true) }
        advanceUntilIdle()
        assertCatalogRequests(0)
        assertFalse(h.ui.directoryRefreshing)
        assertFalse(h.ui.cloudRefreshing)
    }

    @Test
    fun closingWhilePausedLetsANewVisitReadImmediately() = runHarness { h ->
        openRateLimitedCatalog(h)
        h.model.foregroundChanged(false)
        h.model.setOpen(false)
        advanceTimeBy(2_000)
        h.model.setOpen(true)
        runStep { h.model.foregroundChanged(true) }
        advanceUntilIdle()
        assertCatalogRequests(0, 2_000, 11_000, 20_000)
    }

    @Test
    fun switchingToTheFolderPickerWhilePausedKeepsOnlyTheDirectoryWait() = runHarness { h ->
        openRateLimitedCatalog(h)
        h.model.foregroundChanged(false)
        h.model.setOpen(open = true, catalogOpen = false, folderPickerOnly = true)
        advanceTimeBy(2_000)
        runStep { h.model.foregroundChanged(true) }
        advanceTimeBy(1_000)
        runStep { h.model.setOpen(true) }
        advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L), directory)
        assertEquals(listOf(0L, 3_000L, 12_000L, 21_000L), cloud)
        assertEquals(cloud, releases)
    }

    @Test
    fun deletionConfirmedWhilePausedKeepsTheDirectoryDeadline() = runHarness { h ->
        val device = ownedDevice()
        openWith(h, device)
        val deletion = CompletableDeferred<Unit>()
        h.service.deleteHandler = { deletion.await() }
        runStep { h.model.deleteDevice(device.id) }
        h.service.listDevicesHandler = { rateLimit(directory) }
        invalidateDevices(h)
        advanceTimeBy(1_000)
        h.model.foregroundChanged(false)
        runStep { deletion.complete(Unit) }
        assertEquals(emptyList<RemoteDeviceItem>(), h.ui.devices)
        advanceTimeBy(1_000)
        runStep { h.model.foregroundChanged(true) }
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 18_000L), directory)
    }

    @Test
    fun resyncDuringLastFailureSettlesUntilANewEvent() = runHarness { h ->
        openRateLimitedCatalog(h)
        advanceTimeBy(18_000)
        val lastAttempt = CompletableDeferred<Nothing>()
        h.service.listDevicesHandler = { lastAttempt.await() }
        h.service.cloudUsageHandler = { lastAttempt.await() }
        runCurrent()
        resync(h)
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        h.service.cloudUsageHandler = { CloudComputersUsage(limit = 4, active = 1, available = 3) }
        runStep { lastAttempt.completeExceptionally(httpError(429, retryAfter = 9)) }

        assertEquals(3, h.service.listCalls)
        assertEquals(3, h.service.cloudUsageCalls)
        assertFalse(h.ui.directoryRefreshing)
        assertEquals(RemoteDeviceReadFailure.Transient, h.ui.directoryFailure)
        assertFalse(h.ui.cloudRefreshing)
        assertTrue(h.ui.cloudFailed)

        resync(h)
        assertEquals(listOf(device), h.ui.devices)
        assertNull(h.ui.directoryFailure)
        assertNotNull(h.ui.cloudUsage)
        assertFalse(h.ui.cloudFailed)
    }

    @Test
    fun resyncDuringSuccessfulLastAttemptReadsTheNewDirectoryOnce() = runHarness { h ->
        h.service.listDevicesHandler = { rateLimit(directory) }
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        advanceTimeBy(18_000)
        val stale = CompletableDeferred<List<RemoteDeviceItem>>()
        h.service.listDevicesHandler = { stale.await() }
        runCurrent()
        repeat(2) { resync(h) }
        val device = ownedDevice()
        h.service.listDevicesHandler = { listOf(device) }
        runStep { stale.complete(emptyList()) }

        assertEquals(4, h.service.listCalls)
        assertEquals(listOf(device), h.ui.devices)
        assertNotNull(h.ui.directoryConfirmedAt)
        assertFalse(h.ui.directoryRefreshing)
    }
}
