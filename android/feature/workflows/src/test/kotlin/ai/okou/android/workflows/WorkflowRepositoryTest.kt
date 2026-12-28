@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.workflows

import ai.okou.android.SuspendGate
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class WorkflowRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()

    private val file
        get() = temporary.root.resolve("commands.json")

    private val review = ComposerWorkflow("review", "review-changes", null, null)
    private val release = ComposerWorkflow("release", "release-check", null, null)
    private val workflows = listOf(review, release)
    private val confirmed = listOf(review.id)

    private fun savedCatalog() = Json.decodeFromString<ComposerWorkflowSnapshot>(file.readText())

    private suspend fun withCatalog(
        read: suspend () -> List<ComposerWorkflow> = { workflows },
        recent: suspend () -> List<String> = { confirmed },
        record: suspend (List<String>) -> List<String> = { it },
        block: suspend (WorkflowRepository) -> Unit = {},
    ): WorkflowDirectoryState {
        val service =
            object : ComposerWorkflowService {
                override suspend fun composerWorkflows() = read()

                override suspend fun recentComposerWorkflows() = recent()

                override suspend fun recordComposerWorkflowUse(ids: List<String>) = record(ids)
            }
        val repository = coroutineScope {
            val catalog = WorkflowRepository(service, file, this, { true }, { throw it })
            catalog.refresh()
            block(catalog)
            catalog
        }
        return repository.state.value
    }

    @Test
    fun catalogRefreshPublishesNewCommandsWhileRecentsArePending() = runTest {
        val history = SuspendGate()
        var commands = listOf(review)
        var recentReads = 0
        val loaded =
            withCatalog(
                read = { commands },
                recent = {
                    recentReads++
                    history.hold()
                    confirmed
                },
            ) { catalog ->
                completeOnExit(history.release) {
                    history.started.await()
                    assertEquals(
                        ComposerWorkflowSnapshot(commands, emptyList()),
                        catalog.state.value.snapshot,
                    )

                    commands = workflows
                    catalog.refresh()
                    val refreshed = catalog.state.first { it.snapshot?.workflows == workflows }
                    assertEquals(emptyList<String>(), refreshed.snapshot?.recent)
                }
            }
        assertEquals(1, recentReads)
        assertEquals(ComposerWorkflowSnapshot(workflows, confirmed), loaded.snapshot)
    }

    @Test
    fun recordsAnUncachedCommandUsingTheRefreshAlreadyInFlight() = runTest {
        // Snapshot persisted when the catalog serialized generated API rows directly.
        file.writeText(
            """
            {
              "workflows": [{"id":"review","name":"review-changes","displayName":null,"description":null}],
              "recent": ["review"]
            }
            """
                .trimIndent(),
        )
        val refresh = SuspendGate()
        val writes = mutableListOf<List<String>>()
        var reads = 0
        val loaded =
            withCatalog(
                read = {
                    reads++
                    refresh.hold()
                    workflows
                },
                recent = { throw AssertionError("Recording already supplies the recent order") },
                record = { ids ->
                    writes += ids
                    ids + confirmed
                },
            ) { catalog ->
                completeOnExit(refresh.release) {
                    refresh.started.await()
                    assertEquals(
                        ComposerWorkflowSnapshot(listOf(review), confirmed),
                        catalog.state.value.snapshot,
                    )
                    catalog.recordUse(setOf(release.name))
                    runCurrent()
                }
            }
        assertEquals(1, reads)
        assertEquals(listOf(listOf(release.id)), writes)
        assertEquals(
            ComposerWorkflowSnapshot(workflows, listOf(release.id, review.id)),
            loaded.snapshot,
        )
        assertEquals(loaded.snapshot, savedCatalog())
    }

    @Test
    fun failedRecentWritePromotesLocallyAndReopensWithTheConfirmedOrder() = runTest {
        val promoted =
            withCatalog(record = { throw httpError(503) }) { catalog ->
                catalog.state.first { it.snapshot?.recent == confirmed }
                catalog.recordUse(setOf(release.name))
            }
        assertEquals(listOf(release.id, review.id), promoted.snapshot?.recent)

        val refresh = SuspendGate()
        withCatalog(
            read = {
                refresh.hold()
                workflows
            },
        ) { reopened ->
            completeOnExit(refresh.release) {
                refresh.started.await()
                assertEquals(
                    ComposerWorkflowSnapshot(workflows, confirmed),
                    reopened.state.value.snapshot,
                )
            }
        }
    }

    @Test
    fun recordingDuringBackoffSupersedesTheRecentHistoryRetry() = runTest {
        val firstAttempt = CompletableDeferred<Unit>()
        val attempts = mutableListOf<Long>()
        val writes = mutableListOf<List<String>>()
        val loaded =
            withCatalog(
                recent = {
                    attempts += testScheduler.currentTime
                    firstAttempt.complete(Unit)
                    if (attempts.size == 1) throw httpError(503)
                    confirmed
                },
                record = { ids ->
                    writes += ids
                    ids
                },
            ) { catalog ->
                firstAttempt.await()
                catalog.recordUse(setOf(release.name))
                runCurrent()
                assertEquals(listOf(listOf(release.id)), writes)
                assertEquals(listOf(release.id), catalog.state.value.snapshot?.recent)
                advanceTimeBy(6_000L)
                runCurrent()
            }
        assertEquals(listOf(0L), attempts)
        assertEquals(listOf(release.id), loaded.snapshot?.recent)
    }

    @Test
    fun lateRecentReadCannotOverwriteTheRecordedOrderInMemoryOrOnDisk() = runTest {
        val history = SuspendGate()
        val loaded =
            withCatalog(
                recent = {
                    // Deliver the old response even after recording cancels this read.
                    withContext(NonCancellable) { history.hold() }
                    confirmed
                },
            ) { catalog ->
                completeOnExit(history.release) {
                    history.started.await()
                    catalog.recordUse(setOf(release.name))
                    runCurrent()
                    assertEquals(listOf(release.id), catalog.state.value.snapshot?.recent)
                }
            }
        val expected = ComposerWorkflowSnapshot(workflows, listOf(release.id))
        assertEquals(expected, loaded.snapshot)
        assertEquals(expected, savedCatalog())
    }

    @Test
    fun deniedRefreshRetiresTheRestoredCatalogAndDeletesItsFile() = runTest {
        withCatalog()
        assertEquals(ComposerWorkflowSnapshot(workflows, confirmed), savedCatalog())

        val denied = withCatalog(read = { throw httpError(403) })
        assertEquals(WorkflowDirectoryState(failed = true, accessGeneration = 1), denied)
        assertFalse(file.exists())
    }
}
