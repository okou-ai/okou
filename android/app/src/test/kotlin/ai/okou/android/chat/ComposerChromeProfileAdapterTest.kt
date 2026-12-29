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
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerChromeProfileAdapterTest {
    private val epoch = Instant.parse("2026-12-24T12:00:00Z")
    private val work = ComputerChromeProfile(CHAT_EVENT, "Work")
    private val personal = ComputerChromeProfile(CHAT_PERSONAL, "Personal")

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
                    computers =
                        StubDirectoryService(
                            devices = emptyList(),
                            listHandler = devices,
                            hostPresenceHandler = {
                                RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online)
                            },
                            releases = RemoteDeviceReleasesInfo(),
                            members = emptyList(),
                            usage = CloudComputersUsage(0, 0, 0),
                        ),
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
            assertEachCount(1, reads.get(), failures.size)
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
    fun resyncInvalidationInvalidatesAlreadyLoadedChoices(): Unit =
        withAdapter { adapter, _, invalidations, _ ->
            adapter.ensureEnabled()
            observeProfiles(adapter) { states, job ->
                val available = states.last() as ComposerChromeProfileRead.Available
                assertTrue(available.isCurrent())

                assertTrue(invalidations.tryEmit(ChatChanges(resync = true)))
                expectCurrent { assertFalse(available.isCurrent()) }
                assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
                assertTrue(job.isCompleted)
            }
        }

    @Test
    fun malformedProfileIsRejectedAfterOneDiscovery() {
        val discoveryCalls = AtomicInteger()
        withAdapter(
            discover = { _, _ ->
                discoveryCalls.incrementAndGet()
                listOf(ComputerChromeProfile("invalid-id", "Work"))
            },
        ) { adapter, _, _, _ ->
            adapter.ensureEnabled()
            val states = adapter.observeProfiles(MentionDeviceId).toList()
            assertEquals(1, discoveryCalls.get())
            assertEquals(ComposerChromeProfileRead.Unavailable, states.last())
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
            val authorizedFailureStates = adapter.observeProfiles(MentionDeviceId).toList()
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
                runStep { gate.complete(Unit) }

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
                runStep { gate.complete(Unit) }

                assertEquals(ComposerChromeProfileRead.Unavailable, retired401States.last())
                assertEquals(1, reportedFailures.size)
            } finally {
                gate.complete(Unit)
                retired401Job.cancel()
            }
        }
    }

    @Test
    fun deniedDevicesFailClosedWithZeroDiscoveryCalls() {
        val upperDeviceId = MentionDeviceId.uppercase(Locale.ROOT)
        val discoveryCalls = AtomicInteger()
        var device = allowedDevice(action = RemoteDevicePolicyAction.ASK)
        withAdapter(
            devices = { listOf(device) },
            discover = { _, _ ->
                discoveryCalls.incrementAndGet()
                listOf(work)
            },
        ) { adapter, _, _, _ ->
            adapter.ensureEnabled()
            suspend fun assertDenied(id: String) {
                val expected =
                    listOf(ComposerChromeProfileRead.Loading, ComposerChromeProfileRead.Unavailable)
                assertEquals(
                    "${device.sharedWithMe} $id",
                    expected,
                    adapter.observeProfiles(id).toList(),
                )
                assertEquals(0, discoveryCalls.get())
            }
            assertDenied(upperDeviceId)
            device = allowedDevice(sharedWithMe = true)
            assertDenied(upperDeviceId)
            assertDenied(MentionDeviceId)
        }
    }
}
