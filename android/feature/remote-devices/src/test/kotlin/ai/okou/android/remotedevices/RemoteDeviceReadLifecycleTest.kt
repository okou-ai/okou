package ai.okou.android.remotedevices

import ai.okou.android.api.ReadRetryPause
import ai.okou.android.api.httpError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceReadLifecycleTest : RemoteDeviceDirectoryFixture() {
    private val directory = mutableListOf<Long>()
    private val cloud = mutableListOf<Long>()
    private val releases = mutableListOf<Long>()

    private fun TestScope.rateLimit(requests: MutableList<Long>): Nothing {
        requests += currentTime
        throw httpError(429, retryAfter = ReadRetryPause.retryAfterSeconds)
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
    fun visibleReadsKeepTheirRetryAfterDeadlineAndBudgetAcrossPause() {
        ReadRetryPause.cases.forEach(::checkVisibleReadsAcrossPause)
    }

    private fun checkVisibleReadsAcrossPause(case: ReadRetryPause) = runHarness { h ->
        val device = ownedDevice()
        val requests = List(4) { mutableListOf<Long>() }
        val (devices, usage, versions, members) = requests
        h.service.releasesHandler = { rateLimit(versions) }
        openWith(h, device)
        h.service.orgMembersHandler = { rateLimit(members) }
        openSharingPanel(h, device)
        h.service.listDevicesHandler = { rateLimit(devices) }
        h.service.cloudUsageHandler = { rateLimit(usage) }
        resync(h)

        advanceTimeBy(case.pauseAtMillis)
        h.model.foregroundChanged(false)
        resync(h)
        advanceTimeBy(case.resumeAtMillis - case.pauseAtMillis)
        val beforePause = case.expectedAttemptsMillis.filter { it < case.pauseAtMillis }
        for (times in requests) assertEquals(beforePause, times)
        runStep { h.model.foregroundChanged(true) }
        advanceUntilIdle()

        for (times in requests) assertEquals(case.expectedAttemptsMillis, times)
        assertEquals(RemoteDeviceReadFailure.Transient, h.ui.directoryFailure)
        assertTrue(h.ui.cloudFailed)
        assertTrue(h.ui.orgMembersFailed)
        assertFalse(h.ui.directoryRefreshing)
        assertFalse(h.ui.cloudRefreshing)
        assertFalse(h.ui.orgMembersLoading)
        assertEquals(listOf(device), h.ui.devices)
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
        h.model.select(device.id)
        val deletion = CompletableDeferred<Unit>()
        h.service.deleteHandler = { deletion.await() }
        runStep { h.model.deleteDevice(checkNotNull(h.ui.deleteTarget)) }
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
}
