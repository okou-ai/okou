@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.ComposerChromeProfileRead.*
import androidx.lifecycle.ViewModelStore
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerChromeProfilePickerTest {
    private val epoch = Instant.parse("2026-12-24T12:00:00Z")
    private val target = ComposerChromeProfileTarget("desktop", null)
    private val work = ComputerChromeProfile("aabbccdd-1111-4444-a888-000000000001", "Work")
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val failures = mutableListOf<Exception>()
    private val hosts = mutableListOf<String>()
    private var lookups = 0
    private var authorized = true
    private var draftCurrent = true

    private fun withPicker(
        readSwitches: suspend () -> Set<String> = { setOf("okouChromeExtension") },
        resolve: suspend () -> ComposerChromeProfileTarget? = { target },
        discover: suspend (checkOwner: suspend () -> Unit) -> List<ComputerChromeProfile> = {
            it()
            listOf(work)
        },
        invalidations: Flow<Unit> = changes,
        block: suspend TestScope.(ComposerChromeProfiles, WorkspaceFeatureSwitches) -> Unit,
    ) = runTest {
        withTestMain(StandardTestDispatcher(testScheduler)) {
            val store = ViewModelStore()
            val switches =
                store.own("switches", WorkspaceFeatureSwitches(readSwitches) { authorized })
            val picker =
                ComposerChromeProfilePicker(
                    switches = switches,
                    resolveTarget = { deviceId ->
                        assertEquals(MentionDeviceId, deviceId)
                        lookups++
                        resolve()
                    },
                    discovery =
                        ChromeProfileDiscovery { host, checkOwner ->
                            hosts += host
                            discover(checkOwner)
                        },
                    invalidations = invalidations,
                    authorized = { authorized },
                    sessionFailure = failures::add,
                    now = { epoch + testScheduler.currentTime.milliseconds },
                )
            try {
                block(picker, switches)
            } finally {
                store.clear()
            }
        }
    }

    private suspend fun TestScope.observe(
        picker: ComposerChromeProfiles,
        check: suspend (List<ComposerChromeProfileRead>, Job) -> Unit,
    ) {
        picker.ensureEnabled()
        val states = mutableListOf<ComposerChromeProfileRead>()
        val job = launch {
            picker.observeProfiles(MentionDeviceId) { draftCurrent }.toList(states)
        }
        try {
            runCurrent()
            check(states, job)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun retriesUnknownSwitchButNeverReloadsKnownValues() {
        var reads = 0
        val error = httpError(401)
        withPicker(
            readSwitches = {
                if (++reads == 1) throw error
                setOf("okouChromeExtension")
            },
        ) { picker, switches ->
            assertFalse(picker.isEnabledNow())
            picker.ensureEnabled()
            assertEquals(listOf(error), failures)
            assertFalse(picker.isEnabledNow())

            picker.ensureEnabled()
            assertTrue(picker.enabled.first())
            assertTrue(picker.isEnabledNow())
            picker.ensureEnabled()
            switches.markDisabled("okouChromeExtension")
            picker.ensureEnabled()
            assertEquals(2, reads)
            assertFalse(picker.isEnabledNow())
            assertEquals(listOf(Unavailable), picker.observeProfiles(MentionDeviceId).toList())
            assertEquals(0, lookups)
        }
    }

    @Test
    fun immediateInvalidationPrecedesLoadingAndLookup() =
        withPicker(invalidations = flowOf(Unit)) { picker, _ ->
            picker.ensureEnabled()
            assertEquals(listOf(Unavailable), picker.observeProfiles(MentionDeviceId).toList())
            assertEquals(0, lookups)
        }

    @Test
    fun changeAtStartOfLookupCancelsItWithoutDiscovery() =
        withPicker(
            resolve = {
                changes.emit(Unit)
                awaitCancellation()
            },
        ) { picker, _ ->
            observe(picker) { states, job ->
                assertEquals(listOf(Loading, Unavailable), states)
                assertTrue(job.isCompleted)
                assertTrue(hosts.isEmpty())
            }
        }

    @Test
    fun missingGrantSkipsDiscovery() =
        withPicker(resolve = { null }) { picker, _ ->
            picker.ensureEnabled()
            assertEquals(
                listOf(Loading, Unavailable),
                picker.observeProfiles(MentionDeviceId).toList(),
            )
            assertTrue(hosts.isEmpty())
        }

    @Test
    fun losingWorkspaceAccessDuringLookupPreventsDiscovery() {
        val lookup = CompletableDeferred<ComposerChromeProfileTarget>()
        withPicker(resolve = { lookup.await() }) { picker, _ ->
            observe(picker) { states, job ->
                assertEquals(listOf(Loading), states)
                authorized = false
                runStep { lookup.complete(target) }
                assertFalse(picker.isEnabledNow())
                assertEquals(listOf(Loading, Unavailable), states)
                assertTrue(job.isCompleted)
                assertTrue(hosts.isEmpty())
            }
        }
    }

    @Test
    fun replacedDraftRetiresSuspendedLookupSilently() {
        val lookup = CompletableDeferred<ComposerChromeProfileTarget>()
        withPicker(resolve = { lookup.await() }) { picker, _ ->
            observe(picker) { states, job ->
                assertEquals(1, lookups)
                draftCurrent = false
                runStep { lookup.complete(target) }
                assertEquals(listOf(Loading), states)
                assertTrue(job.isCompleted)
                assertTrue(hosts.isEmpty())
            }
        }
    }

    @Test
    fun discoveryChecksTheEditorAgainBeforeProceeding() {
        val connected = CompletableDeferred<Unit>()
        withPicker(
            discover = { checkOwner ->
                connected.await()
                checkOwner()
                throw AssertionError("Superseded draft continued discovery")
            },
        ) { picker, _ ->
            observe(picker) { states, job ->
                assertEquals(listOf(target.host), hosts)
                draftCurrent = false
                runStep { connected.complete(Unit) }
                assertEquals(listOf(Loading), states)
                assertTrue(job.isCompleted)
            }
        }
    }

    @Test
    fun workspaceRetirementStopsDiscoveryAtTheOwnershipCallback() {
        val connected = CompletableDeferred<Unit>()
        withPicker(
            discover = { checkOwner ->
                connected.await()
                checkOwner()
                throw AssertionError("Retired workspace continued discovery")
            },
        ) { picker, _ ->
            observe(picker) { states, job ->
                authorized = false
                runStep { connected.complete(Unit) }
                assertEquals(listOf(Loading, Unavailable), states)
                assertTrue(job.isCompleted)
            }
        }
    }

    @Test
    fun ignoresResultWhenDraftChangesAfterTheLastOwnershipCheck() {
        val response = CompletableDeferred<List<ComputerChromeProfile>>()
        withPicker(
            discover = { checkOwner ->
                checkOwner()
                response.await()
            },
        ) { picker, _ ->
            observe(picker) { states, job ->
                draftCurrent = false
                runStep { response.complete(listOf(work)) }
                assertEquals(listOf(Loading), states)
                assertTrue(job.isCompleted)
            }
        }
    }

    @Test
    fun sessionFailuresAreReportedOnlyForTheActiveWorkspace() {
        val ready = CompletableDeferred<Unit>()
        val error = httpError(401)
        withPicker(
            discover = {
                if (hosts.size == 1) throw error
                ready.await()
                throw httpError(401)
            },
        ) { picker, _ ->
            picker.ensureEnabled()
            assertEquals(
                listOf(Loading, Unavailable),
                picker.observeProfiles(MentionDeviceId).toList(),
            )
            assertEquals(listOf(error), failures)
            observe(picker) { states, job ->
                authorized = false
                runStep { ready.complete(Unit) }
                assertEquals(listOf(Loading, Unavailable), states)
                assertTrue(job.isCompleted)
                assertEquals(listOf(error), failures)
            }
        }
    }

    @Test
    fun independentDiscoveryCancellationEndsLoading() =
        withPicker(discover = { throw CancellationException() }) { picker, _ ->
            observe(picker) { states, job ->
                assertEquals(listOf(Loading, Unavailable), states)
                assertTrue(job.isCompleted)
                assertTrue(failures.isEmpty())
            }
        }

    @Test
    fun expiryCancelsInFlightDiscovery() {
        val cancelled = CompletableDeferred<Unit>()
        withPicker(
            resolve = { target.copy(expiresAt = epoch + 5.seconds) },
            discover = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        ) { picker, _ ->
            observe(picker) { states, job ->
                assertEquals(listOf(Loading), states)
                advanceAndRun(5_000)
                assertTrue(cancelled.isCompleted)
                assertEquals(listOf(Loading, Unavailable), states)
                assertTrue(job.isCompleted)
            }
        }
    }

    @Test
    fun displayedChoicesExpireWithoutAnotherDirectoryRead() =
        withPicker(resolve = { target.copy(expiresAt = epoch + 61.seconds) }) { picker, _ ->
            observe(picker) { states, job ->
                val choices = states.last() as Available
                advanceAndRun(60_000)
                assertTrue(choices.isCurrent())
                advanceTimeBy(1_000)
                assertFalse(choices.isCurrent())
                runCurrent()
                assertEquals(listOf(Loading, choices, Unavailable), states)
                assertTrue(job.isCompleted)
                assertEquals(1, lookups)
                assertEquals(listOf(target.host), hosts)
            }
        }

    @Test
    fun deviceChangeRevokesDisplayedChoices() = withPicker { picker, _ ->
        observe(picker) { states, job ->
            val choices = states.last() as Available
            assertTrue(choices.isCurrent())
            runStep { assertTrue(changes.tryEmit(Unit)) }
            assertFalse(choices.isCurrent())
            assertEquals(listOf(Loading, choices, Unavailable), states)
            assertTrue(job.isCompleted)
        }
    }

    @Test
    fun deniedRefreshRetiresHeldProfilesAndAllowsFreshDiscovery() {
        var failure: ApiFailure? = null
        withPicker(
            readSwitches = {
                failure?.let { throw it }
                setOf("okouChromeExtension")
            },
        ) { picker, switches ->
            observe(picker) { states, job ->
                val held = states.last() as Available
                failure = httpError(503)
                expectFailure<ApiFailure.Http> { switches.read() }
                assertTrue(held.isCurrent())
                assertEquals(held, states.last())

                failure = httpError(403)
                expectFailure<ApiFailure.Http> { switches.read() }
                assertFalse(picker.isEnabledNow())
                assertFalse(held.isCurrent())
                job.join()
                assertEquals(Unavailable, states.last())

                failure = null
                picker.ensureEnabled()
                assertTrue(picker.isEnabledNow())
                assertFalse(held.isCurrent())
                assertTrue(failures.isEmpty())
            }
            observe(picker) { states, _ ->
                assertEquals(listOf(work), (states.last() as Available).profiles)
            }
        }
    }

    @Test
    fun immediateReenableCannotReviveChoicesBeforeTheObserverRuns() =
        withPicker(readSwitches = { throw httpError(403) }) { picker, switches ->
            val enabled = mapOf("okouChromeExtension" to true)
            switches.applyEffective(enabled)
            observe(picker) { states, job ->
                val held = states.last() as Available
                withContext(Dispatchers.Unconfined) {
                    expectFailure<ApiFailure.Http> { switches.read() }
                    switches.applyEffective(enabled)
                    assertTrue(picker.isEnabledNow())
                    assertFalse(held.isCurrent())
                }
                job.join()
                assertEquals(Unavailable, states.last())
            }
        }

    @Test
    fun switchChangeRevokesDisplayedChoices() = withPicker { picker, switches ->
        observe(picker) { states, job ->
            val choices = states.last() as Available
            switches.markDisabled("okouChromeExtension")
            assertFalse(choices.isCurrent())
            runCurrent()
            assertEquals(listOf(Loading, choices, Unavailable), states)
            assertTrue(job.isCompleted)
        }
    }

    @Test
    fun keepsDistinctIdsWithTheSameNameUntilCollectionStops() {
        val second = ComputerChromeProfile(CHAT_PERSONAL, work.name)
        val duplicate = work.copy(profileId = work.profileId.uppercase(), name = "Duplicate")
        withPicker(discover = { listOf(work, duplicate, second) }) { picker, _ ->
            lateinit var choices: Available
            observe(picker) { states, _ ->
                choices = states.last() as Available
                assertEquals(listOf(work, second), choices.profiles)
                assertTrue(choices.isCurrent())
            }
            assertFalse(choices.isCurrent())
        }
    }

    @Test
    fun validatesEveryProfileAndTheCountBeforeDeduplication() {
        var profiles = emptyList<ComputerChromeProfile>()
        withPicker(discover = { profiles }) { picker, _ ->
            picker.ensureEnabled()
            for (invalid in
                listOf(
                    listOf(work.copy(profileId = "invalid-id")),
                    listOf(work, work.copy(name = "")),
                    listOf(work.copy(name = "a".repeat(81))),
                    List(MaxComputerChromeProfiles + 1) { work },
                )) {
                profiles = invalid
                assertEquals(
                    listOf(Loading, Unavailable),
                    picker.observeProfiles(MentionDeviceId).toList(),
                )
            }
        }
    }
}
