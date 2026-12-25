@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.auth.*
import ai.okou.android.remotedevices.*
import androidx.lifecycle.ViewModelStore
import java.util.Locale
import java.util.concurrent.atomic.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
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
        host: String = id,
        expiresAt: String? = null,
        sharedWithMe: Boolean = false,
        action: RemoteDevicePolicyAction = RemoteDevicePolicyAction.ALLOW,
    ): RemoteDeviceItem =
        RemoteDeviceItem(
            id = id,
            displayName = "Mac",
            accessAllowed = action == RemoteDevicePolicyAction.ALLOW,
            sharedWithMe = sharedWithMe,
            supportsTunnelV3 = true,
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
                        id = host,
                        displayName = "Mac",
                        lastSeenAt = null,
                        supportsRemoteDesktop = true,
                    ),
                ),
        )

    private class PendingDiscovery {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()

        val discover: suspend (String, suspend () -> Unit) -> Nothing = { _, _ ->
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
    }

    private fun TestScope.observeProfiles(
        adapter: ComposerChromeProfiles,
        deviceId: String = MentionDeviceId,
        check: (List<ComposerChromeProfileRead>, Job) -> Unit,
    ) {
        val states = mutableListOf<ComposerChromeProfileRead>()
        val job = launch { adapter.observeProfiles(deviceId).collect(states::add) }
        try {
            runCurrent()
            check(states, job)
        } finally {
            job.cancel()
        }
    }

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
            val switches = WorkspaceFeatureSwitches(readSwitches, authorized::get)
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
            observeProfiles(adapter) { states, job ->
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
            }
        }
    }

    @Test
    fun timedGrantExpiryMidDiscoveryCancelsInFlightRead() {
        val expiry = (epoch + 30.seconds).toString()
        val discovery = PendingDiscovery()
        withAdapter(
            devices = { listOf(allowedDevice(expiresAt = expiry)) },
            discover = discovery.discover,
        ) { adapter, _, _, _ ->
            adapter.ensureEnabled()
            observeProfiles(adapter) { states, job ->
                assertTrue(discovery.started.isCompleted)
                assertEquals(listOf(ComposerChromeProfileRead.Loading), states)

                advanceTimeBy(30_000)
                runCurrent()
                assertTrue(discovery.cancelled.isCompleted)
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            }
        }
    }

    @Test
    fun disablingSwitchOrDeviceInvalidationCancelsDiscoveryWhileUnrelatedChangesDoNot() {
        val discovery = PendingDiscovery()
        withAdapter(discover = discovery.discover) { adapter, switches, invalidations, _ ->
            adapter.ensureEnabled()
            observeProfiles(adapter) { states, job ->
                assertTrue(discovery.started.isCompleted)

                // Unrelated realtime changes must keep the active request alive.
                assertTrue(invalidations.tryEmit(ChatChanges(templates = true)))
                runCurrent()
                assertFalse(discovery.cancelled.isCompleted)
                assertEquals(listOf(ComposerChromeProfileRead.Loading), states)

                // Turning off the feature switch cancels the active discovery immediately.
                switches.markDisabled("okouChromeExtension")
                runCurrent()
                assertTrue(discovery.cancelled.isCompleted)
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            }
        }
    }

    @Test
    fun resyncInvalidationInvalidatesAlreadyLoadedChoices(): Unit =
        withAdapter { adapter, _, invalidations, _ ->
            adapter.ensureEnabled()
            observeProfiles(adapter) { states, job ->
                val available = states.last() as ComposerChromeProfileRead.Available
                assertTrue(available.isCurrent())

                assertTrue(invalidations.tryEmit(ChatChanges(resync = true)))
                runCurrent()
                assertFalse(available.isCurrent())
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            }
        }

    @Test
    fun cancellingCollectorStopsActiveDiscoveryWithoutEmittingUnavailable() {
        val discovery = PendingDiscovery()
        withAdapter(discover = discovery.discover) { adapter, _, _, _ ->
            adapter.ensureEnabled()
            observeProfiles(adapter) { states, job ->
                assertTrue(discovery.started.isCompleted)

                job.cancel()
                runCurrent()
                assertTrue(discovery.cancelled.isCompleted)
                assertEquals(listOf(ComposerChromeProfileRead.Loading), states)
            }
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
                listOf(ComposerChromeProfileRead.Loading, ComposerChromeProfileRead.Unavailable),
                cancelledStates,
            )
            assertEquals(1, discoveryCalls.get())
        }
    }

    @Test
    fun mixedCaseDeviceIdMatchesDirectoryGrantEnforcesExpiryAndDeduplicatesProfiles() {
        val upperDeviceId = MentionDeviceId.uppercase(Locale.ROOT)
        val lowerHost = "99887766-5544-4333-8222-111111111111"
        val upperWork = ComputerChromeProfile("AABBCCDD-1111-4444-A888-000000000001", "Work")
        val lowerWork =
            ComputerChromeProfile("aabbccdd-1111-4444-a888-000000000001", "Work duplicate")
        val sameName = ComputerChromeProfile("ddeeff00-2222-4444-b888-000000000002", "Work")
        val expiry = (epoch + 30.seconds).toString()
        val dialedHosts = mutableListOf<String>()
        var currentDevices =
            listOf(allowedDevice(id = MentionDeviceId, host = lowerHost, expiresAt = expiry))
        withAdapter(
            devices = { currentDevices },
            discover = { host, checkOwner ->
                dialedHosts += host
                checkOwner()
                listOf(upperWork, lowerWork, sameName)
            },
        ) { adapter, _, _, _ ->
            adapter.ensureEnabled()
            observeProfiles(adapter, deviceId = upperDeviceId) { states, job ->
                val available = states.last() as ComposerChromeProfileRead.Available
                assertEquals(listOf(lowerHost), dialedHosts)
                assertEquals(listOf(upperWork, sameName), available.profiles)
                assertTrue(available.isCurrent())

                advanceTimeBy(30_000)
                runCurrent()
                assertFalse(available.isCurrent())
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            }

            // Lowercase request also matches an uppercase directory device entry.
            currentDevices = listOf(allowedDevice(id = upperDeviceId, host = lowerHost))
            observeProfiles(adapter, deviceId = MentionDeviceId) { states, _ ->
                val available = states.last() as ComposerChromeProfileRead.Available
                assertEquals(listOf(lowerHost, lowerHost), dialedHosts)
                assertEquals(listOf(upperWork, sameName), available.profiles)
                assertTrue(available.isCurrent())
            }
        }
    }

    @Test
    fun mixedCaseDeniedDeviceFailsClosedWithZeroDiscoveryCalls() {
        val upperDeviceId = MentionDeviceId.uppercase(Locale.ROOT)
        val discoveryCalls = AtomicInteger()
        var currentDevices =
            listOf(allowedDevice(id = MentionDeviceId, action = RemoteDevicePolicyAction.ASK))
        withAdapter(
            devices = { currentDevices },
            discover = { _, _ ->
                discoveryCalls.incrementAndGet()
                listOf(work)
            },
        ) { adapter, _, _, _ ->
            adapter.ensureEnabled()

            val askStates = mutableListOf<ComposerChromeProfileRead>()
            adapter.observeProfiles(upperDeviceId).collect(askStates::add)
            assertEquals(0, discoveryCalls.get())
            assertEquals(
                listOf(ComposerChromeProfileRead.Loading, ComposerChromeProfileRead.Unavailable),
                askStates,
            )

            currentDevices = listOf(allowedDevice(id = MentionDeviceId, sharedWithMe = true))
            val sharedStates = mutableListOf<ComposerChromeProfileRead>()
            adapter.observeProfiles(upperDeviceId).collect(sharedStates::add)
            assertEquals(0, discoveryCalls.get())
            assertEquals(
                listOf(ComposerChromeProfileRead.Loading, ComposerChromeProfileRead.Unavailable),
                sharedStates,
            )
        }
    }
}
