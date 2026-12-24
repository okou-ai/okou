@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.MentionDeviceId
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.clearAndJoin
import ai.okou.android.remotedevices.CloudComputersUsage
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.RemoteDeviceHostPresence
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice
import ai.okou.android.remotedevices.RemoteDeviceReleasesInfo
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience
import ai.okou.android.remotedevices.WorkspaceMemberSummary
import ai.okou.android.withTestMain
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComposerChromeProfileAdapterTest {
    private val epoch = Instant.parse("2026-12-24T12:00:00Z")
    private val work = ComputerChromeProfile(CHAT_EVENT, "Work")
    private val personal = ComputerChromeProfile(CHAT_PERSONAL, "Personal")

    private class FakeDirectory(var readDevices: suspend () -> List<RemoteDeviceItem>) :
        RemoteDeviceDirectoryService {
        override suspend fun listDevices(): List<RemoteDeviceItem> = readDevices()

        override suspend fun releases() = RemoteDeviceReleasesInfo()

        override suspend fun hostPresence(hostId: String) =
            RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online)

        override suspend fun orgMembers(): List<WorkspaceMemberSummary> = emptyList()

        override suspend fun cloudComputersUsage() = CloudComputersUsage(0, 0, 0)

        override suspend fun setServiceAccess(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            choice: RemoteDevicePolicyChoice,
        ) = Unit

        override suspend fun setSharing(
            deviceId: String,
            audience: RemoteDeviceSharingAudience,
        ) = Unit

        override suspend fun renameDevice(deviceId: String, displayName: String) = displayName

        override suspend fun deleteDevice(deviceId: String) = Unit

        override suspend fun updateDevice(deviceId: String, currentVersion: String) = Unit
    }

    private fun allowedDevice(
        id: String = MentionDeviceId,
        hostId: String = MentionDeviceId,
        expiresAt: String? = null,
        sharedWithMe: Boolean = false,
        supportsTunnelV3: Boolean = true,
        action: RemoteDevicePolicyAction = RemoteDevicePolicyAction.ALLOW,
    ): RemoteDeviceItem =
        RemoteDeviceItem(
            id = id,
            displayName = "Mac",
            accessAllowed = action == RemoteDevicePolicyAction.ALLOW,
            sharedWithMe = sharedWithMe,
            supportsTunnelV3 = supportsTunnelV3,
            services =
                listOf(
                    RemoteDeviceServicePolicy(
                        RemoteDevicePolicyService.DESKTOP,
                        action,
                        expiresAt,
                    ),
                ),
            connections =
                listOf(
                    RemoteDeviceConnectionInfo(
                        id = hostId,
                        displayName = "Mac",
                        lastSeenAt = null,
                        supportsRemoteDesktop = true,
                    ),
                ),
        )

    private fun withAdapter(
        readSwitches: suspend () -> Set<String> = { setOf("okouChromeExtension") },
        devices: suspend () -> List<RemoteDeviceItem> = { listOf(allowedDevice()) },
        discover:
            suspend (host: String, checkOwner: suspend () -> Unit) -> List<ComputerChromeProfile> =
            { _, checkOwner ->
                checkOwner()
                listOf(work, personal)
            },
        authorized: AtomicBoolean = AtomicBoolean(true),
        block:
            suspend TestScope.(
                ComposerChromeProfiles,
                WorkspaceFeatureSwitches,
                MutableSharedFlow<ChatChanges>,
                MutableList<Exception>,
            ) -> Unit,
    ) = runTest {
        withTestMain(StandardTestDispatcher(testScheduler)) {
            val store = ViewModelStore()
            val switches =
                WorkspaceFeatureSwitches(
                    readEnabled = readSwitches,
                    authorized = authorized::get,
                )
            store.put("switches", switches)
            val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
            val failures = mutableListOf<Exception>()
            val adapter =
                composerChromeProfiles(
                    switches = switches,
                    computers = FakeDirectory(devices),
                    discovery = ChromeProfileDiscovery(discover),
                    invalidations = invalidations,
                    authorized = authorized::get,
                    sessionFailure = failures::add,
                    now = { epoch + testScheduler.currentTime.milliseconds },
                )
            try {
                block(adapter, switches, invalidations, failures)
            } finally {
                withContext(NonCancellable) { store.clearAndJoin() }
            }
        }
    }

    @Test
    fun ensureEnabledReadsOnceWhenUnknownAndRoutesSessionFailuresOnlyWhenAuthorized() {
        val reads = AtomicInteger()
        val authorized = AtomicBoolean(true)
        withAdapter(
            readSwitches = {
                if (reads.incrementAndGet() == 1) throw httpError(401)
                setOf("okouChromeExtension")
            },
            authorized = authorized,
        ) { adapter, _, _, failures ->
            assertFalse(adapter.isEnabledNow())
            adapter.ensureEnabled()
            assertEquals(1, reads.get())
            assertEquals(1, failures.size)
            assertFalse(adapter.isEnabledNow())

            adapter.ensureEnabled()
            assertEquals(2, reads.get())
            assertTrue(adapter.isEnabledNow())
            assertTrue(adapter.enabled.first())

            // Already resolved switch does not trigger another read.
            adapter.ensureEnabled()
            assertEquals(2, reads.get())

            // Retiring the workspace immediately disables synchronous availability.
            authorized.set(false)
            assertFalse(adapter.isEnabledNow())
        }
    }

    @Test
    fun timedGrantExpiryInvalidatesLoadedChoicesAcrossSteppedDelays() {
        val expiry = (epoch + 90.seconds).toString()
        withAdapter(devices = { listOf(allowedDevice(expiresAt = expiry)) }) { adapter, _, _, _ ->
            adapter.ensureEnabled()
            val states = mutableListOf<ComposerChromeProfileRead>()
            val job = launch { adapter.observeProfiles(MentionDeviceId).collect(states::add) }
            try {
                runCurrent()
                val available = states.last() as ComposerChromeProfileRead.Available
                assertEquals(listOf(work, personal), available.profiles)
                assertTrue(available.isCurrent())

                // First 1-minute wake-up still precedes expiry.
                advanceTimeBy(60_000)
                runCurrent()
                assertTrue(available.isCurrent())
                assertEquals(available, states.last())

                // Reaching the exact expiry invalidates both the flow and the synchronous guard.
                advanceTimeBy(30_000)
                runCurrent()
                assertFalse(available.isCurrent())
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            } finally {
                job.cancel()
            }
        }
    }

    @Test
    fun timedGrantExpiryMidDiscoveryCancelsInFlightRead() {
        val expiry = (epoch + 30.seconds).toString()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        withAdapter(
            devices = { listOf(allowedDevice(expiresAt = expiry)) },
            discover = { _, _ ->
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        ) { adapter, _, _, _ ->
            adapter.ensureEnabled()
            val states = mutableListOf<ComposerChromeProfileRead>()
            val job = launch { adapter.observeProfiles(MentionDeviceId).collect(states::add) }
            try {
                runCurrent()
                assertTrue(started.isCompleted)
                assertEquals(listOf(ComposerChromeProfileRead.Loading), states)

                advanceTimeBy(30_000)
                runCurrent()
                assertTrue(cancelled.isCompleted)
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            } finally {
                job.cancel()
            }
        }
    }

    @Test
    fun disablingSwitchOrDeviceInvalidationCancelsDiscoveryWhileUnrelatedChangesDoNot() {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        withAdapter(
            discover = { _, _ ->
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        ) { adapter, switches, invalidations, _ ->
            adapter.ensureEnabled()
            val states = mutableListOf<ComposerChromeProfileRead>()
            val job = launch { adapter.observeProfiles(MentionDeviceId).collect(states::add) }
            try {
                runCurrent()
                assertTrue(started.isCompleted)

                // Unrelated realtime changes must keep the active request alive.
                assertTrue(invalidations.tryEmit(ChatChanges(templates = true)))
                runCurrent()
                assertFalse(cancelled.isCompleted)
                assertEquals(listOf(ComposerChromeProfileRead.Loading), states)

                // Turning off the feature switch cancels the active discovery immediately.
                switches.markDisabled("okouChromeExtension")
                runCurrent()
                assertTrue(cancelled.isCompleted)
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            } finally {
                job.cancel()
            }
        }
    }

    @Test
    fun resyncInvalidationInvalidatesAlreadyLoadedChoices() {
        withAdapter { adapter, _, invalidations, _ ->
            adapter.ensureEnabled()
            val states = mutableListOf<ComposerChromeProfileRead>()
            val job = launch { adapter.observeProfiles(MentionDeviceId).collect(states::add) }
            try {
                runCurrent()
                val available = states.last() as ComposerChromeProfileRead.Available
                assertTrue(available.isCurrent())

                assertTrue(invalidations.tryEmit(ChatChanges(resync = true)))
                runCurrent()
                assertFalse(available.isCurrent())
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            } finally {
                job.cancel()
            }
        }
    }

    @Test
    fun cancellingCollectorStopsActiveDiscoveryWithoutEmittingUnavailable() {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        withAdapter(
            discover = { _, _ ->
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        ) { adapter, _, _, _ ->
            adapter.ensureEnabled()
            val states = mutableListOf<ComposerChromeProfileRead>()
            val job = launch { adapter.observeProfiles(MentionDeviceId).collect(states::add) }
            runCurrent()
            assertTrue(started.isCompleted)

            job.cancel()
            runCurrent()
            assertTrue(cancelled.isCompleted)
            assertEquals(listOf(ComposerChromeProfileRead.Loading), states)
        }
    }

    @Test
    fun ineligibleDevicesAndMalformedDiscoveryResultsFailClosedWithoutExtraTransportCalls() {
        val discoveryCalls = AtomicInteger()
        var currentDevices = listOf(allowedDevice(sharedWithMe = true))
        var discovered = listOf(work)
        withAdapter(
            devices = { currentDevices },
            discover = { _, _ ->
                discoveryCalls.incrementAndGet()
                discovered
            },
        ) { adapter, _, _, _ ->
            adapter.ensureEnabled()

            val sharedStates = mutableListOf<ComposerChromeProfileRead>()
            adapter.observeProfiles(MentionDeviceId).collect(sharedStates::add)
            assertEquals(0, discoveryCalls.get())
            assertEquals(ComposerChromeProfileRead.Unavailable, sharedStates.last())

            // Allowed device returning malformed profile fails closed.
            currentDevices = listOf(allowedDevice())
            discovered = listOf(ComputerChromeProfile("invalid-id", "Work"))
            val malformedStates = mutableListOf<ComposerChromeProfileRead>()
            adapter.observeProfiles(MentionDeviceId).collect(malformedStates::add)
            assertEquals(1, discoveryCalls.get())
            assertEquals(ComposerChromeProfileRead.Unavailable, malformedStates.last())
        }
    }

    @Test
    fun workspaceRetirementMidDiscoveryBlocksLatePublicationAndSessionFailureReporting() {
        val authorized = AtomicBoolean(true)
        var gate = CompletableDeferred<Unit>()
        var failWithUnauthorized = false
        withAdapter(
            authorized = authorized,
            discover = { _, checkOwner ->
                gate.await()
                if (failWithUnauthorized) throw httpError(401)
                checkOwner()
                listOf(work)
            },
        ) { adapter, _, _, reportedFailures ->
            adapter.ensureEnabled()

            // An authorized workspace session failure surfaces to sessionFailure.
            failWithUnauthorized = true
            gate.complete(Unit)
            val authorizedFailureStates = mutableListOf<ComposerChromeProfileRead>()
            adapter.observeProfiles(MentionDeviceId).collect(authorizedFailureStates::add)
            assertEquals(ComposerChromeProfileRead.Unavailable, authorizedFailureStates.last())
            assertEquals(1, reportedFailures.size)

            // Retiring mid-discovery blocks late publication via checkOwner.
            failWithUnauthorized = false
            gate = CompletableDeferred()
            val states = mutableListOf<ComposerChromeProfileRead>()
            val job = launch { adapter.observeProfiles(MentionDeviceId).collect(states::add) }
            try {
                runCurrent()
                authorized.set(false)
                gate.complete(Unit)
                runCurrent()

                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertEquals(1, reportedFailures.size)
            } finally {
                gate.complete(Unit)
                job.cancel()
            }

            // A 401 completing after workspace retirement suppresses sessionFailure reporting.
            authorized.set(true)
            failWithUnauthorized = true
            gate = CompletableDeferred()
            val retired401States = mutableListOf<ComposerChromeProfileRead>()
            val retired401Job = launch {
                adapter.observeProfiles(MentionDeviceId).collect(retired401States::add)
            }
            try {
                runCurrent()
                authorized.set(false)
                gate.complete(Unit)
                runCurrent()

                assertEquals(ComposerChromeProfileRead.Unavailable, retired401States.last())
                assertEquals(1, reportedFailures.size)
            } finally {
                gate.complete(Unit)
                retired401Job.cancel()
            }
        }
    }

    @Test
    fun invalidationUponLoadingAndRetiredRequestStopObservationCleanly() {
        val directoryCalls = AtomicInteger()
        val discoveryCalls = AtomicInteger()
        var directoryGate = CompletableDeferred<Unit>()
        var throwUnexpectedCancellation = false
        withAdapter(
            devices = {
                directoryCalls.incrementAndGet()
                directoryGate.await()
                listOf(allowedDevice())
            },
            discover = { _, checkOwner ->
                discoveryCalls.incrementAndGet()
                if (throwUnexpectedCancellation) throw CancellationException("Remote stream closed")
                checkOwner()
                listOf(work)
            },
        ) { adapter, _, invalidations, _ ->
            adapter.ensureEnabled()
            val earlyStates = mutableListOf<ComposerChromeProfileRead>()
            val earlyJob = launch {
                adapter.observeProfiles(MentionDeviceId).collect { read ->
                    earlyStates += read
                    if (read == ComposerChromeProfileRead.Loading) {
                        assertTrue(invalidations.tryEmit(ChatChanges(remoteDevices = true)))
                    }
                }
            }
            try {
                runCurrent()
                assertEquals(
                    listOf(
                        ComposerChromeProfileRead.Loading,
                        ComposerChromeProfileRead.Unavailable,
                    ),
                    earlyStates,
                )
                assertTrue(earlyJob.isCompleted)
                assertEquals(0, discoveryCalls.get())
            } finally {
                earlyJob.cancel()
            }

            // A request already retired at entry starts neither directory nor discovery work.
            val callsBeforeRetiredEntry = directoryCalls.get()
            directoryGate.complete(Unit)
            val retiredStates = mutableListOf<ComposerChromeProfileRead>()
            adapter
                .observeProfiles(MentionDeviceId, isRequestCurrent = { false })
                .collect(retiredStates::add)
            assertEquals(listOf(ComposerChromeProfileRead.Loading), retiredStates)
            assertEquals(callsBeforeRetiredEntry, directoryCalls.get())
            assertEquals(0, discoveryCalls.get())

            // Retiring mid-directory prevents dialing discovery and completes without Unavailable.
            val requestCurrent = AtomicBoolean(true)
            directoryGate = CompletableDeferred()
            val midDirectoryStates = mutableListOf<ComposerChromeProfileRead>()
            val midDirectoryJob = launch {
                adapter
                    .observeProfiles(MentionDeviceId, isRequestCurrent = requestCurrent::get)
                    .collect(midDirectoryStates::add)
            }
            try {
                runCurrent()
                assertEquals(callsBeforeRetiredEntry + 1, directoryCalls.get())
                requestCurrent.set(false)
                directoryGate.complete(Unit)
                runCurrent()

                assertEquals(listOf(ComposerChromeProfileRead.Loading), midDirectoryStates)
                assertTrue(midDirectoryJob.isCompleted)
                assertEquals(0, discoveryCalls.get())
            } finally {
                directoryGate.complete(Unit)
                midDirectoryJob.cancel()
            }

            // An unexpected callee CancellationException fails closed to Unavailable.
            throwUnexpectedCancellation = true
            val cancelledStates = mutableListOf<ComposerChromeProfileRead>()
            adapter.observeProfiles(MentionDeviceId).collect(cancelledStates::add)
            assertEquals(
                listOf(
                    ComposerChromeProfileRead.Loading,
                    ComposerChromeProfileRead.Unavailable,
                ),
                cancelledStates,
            )
            assertEquals(1, discoveryCalls.get())
        }
    }
}
