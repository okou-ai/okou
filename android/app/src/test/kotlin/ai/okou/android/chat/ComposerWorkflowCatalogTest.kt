@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.workflows.*
import ai.okou.android.workflows.ComposerWorkflowSnapshot as WorkflowSnapshot
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ComposerWorkflowCatalogTest : AppFilesFixture() {

    private val reviewWorkflow = ComposerWorkflow("review", "review-changes", null, null)
    private val releaseWorkflow = ComposerWorkflow("release", "release-check", null, null)

    private fun WorkflowRepository.accepted(message: SendRequestVariant1UserMessage) =
        recordUse(sentWorkflowNames(message))

    private fun CoroutineScope.workflowCatalog(
        service: ComposerWorkflowService,
        file: File = temporary.newFile(),
    ) = WorkflowRepository(service, file, this, { true }, { throw it })

    private suspend fun withWorkflowCatalog(
        service: ComposerWorkflowService,
        file: File = temporary.newFile(),
        block: suspend CoroutineScope.(WorkflowRepository) -> Unit = {},
    ) = coroutineScope {
        val catalog = workflowCatalog(service, file)
        catalog.refresh()
        block(catalog)
    }

    @Test
    fun showsTheCatalogWhileRecentHistoryIsStillLoading() = runTest {
        val recentRequested = CompletableDeferred<Unit>()
        val recentResponse = CompletableDeferred<List<String>>()
        val service =
            WorkflowService(
                recent = {
                    recentRequested.signalAndAwait { recentResponse.await() }
                },
            ) {
                listOf(releaseWorkflow)
            }
        withWorkflowCatalog(service) { catalog ->
            try {
                recentRequested.await()
                assertEquals(listOf(releaseWorkflow), catalog.state.value.snapshot?.workflows)
            } finally {
                recentResponse.complete(listOf(releaseWorkflow.id))
            }
            assertEquals(
                listOf(releaseWorkflow.id),
                catalog.state.first { it.snapshot?.recent?.isNotEmpty() == true }.snapshot?.recent,
            )
        }
    }

    @Test
    fun pathsInAcceptedMessagesDoNotRefreshTheWorkflowCatalog() = runTest {
        val file = temporary.newFile()
        var reads = 0
        val service =
            WorkflowService(recent = { emptyList() }) {
                reads++
                listOf(releaseWorkflow)
            }
        withWorkflowCatalog(service, file) { catalog ->
            catalog.state.first { it.snapshot != null }
            catalog.accepted(wireMessage(listOf(textDraftPart("Inspect /tmp/build.log"))))
            catalog.accepted(wireMessage(listOf(textDraftPart("/release-check /usr/bin/env"))))
        }
        val saved = Json.decodeFromString<WorkflowSnapshot>(file.readText())
        assertEquals(listOf(releaseWorkflow.id), saved.recent)
        assertEquals(1, reads)
    }

    @Test
    fun recordsOnlyCommandsTypedInTheBodyAndQuoteNotes() = runTest {
        val writes = mutableListOf<List<String>>()
        var reads = 0
        val service =
            WorkflowService(
                recent = { emptyList() },
                record = { ids ->
                    writes += ids
                    ids
                },
            ) {
                reads++
                listOf(releaseWorkflow, reviewWorkflow)
            }
        val skill =
            ComposerMentionTarget.WorkspaceSkill(
                    CHAT_PROJECT,
                    "release-check",
                    "release-check/SKILL.md",
                    "workspace",
                )
                .messagePart()
        val title = ComposerMentionTarget.Artifact(CHAT_PERSONAL, "/release-check").messagePart()
        val quote =
            parseJsonObject(
                """{"type":"feedback","quote":"/release-check","note":[$skill,
                        {"type":"text","text":" /review-changes"}]}""",
            )

        withWorkflowCatalog(service) { catalog ->
            catalog.state.first { it.snapshot != null }
            catalog.accepted(wireMessage(listOf(skill, textDraftPart(" "), title)))
            catalog.accepted(wireMessage(listOf(title, textDraftPart("/release-check"), quote)))
            catalog.accepted(wireMessage(listOf(skill, textDraftPart(" /release-check"))))
        }

        assertEquals(listOf(listOf(reviewWorkflow.id), listOf(releaseWorkflow.id)), writes)
        assertEquals(1, reads)
    }

    @Test
    fun recordsAnAcceptedCommandFromTheCatalogRefreshAlreadyInFlight() = runTest {
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshResponse = CompletableDeferred<List<ComposerWorkflow>>()
        val writes = mutableListOf<List<String>>()
        var recentReads = 0
        val file = temporary.newFile()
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
        val service =
            WorkflowService(
                recent = {
                    recentReads++
                    listOf(reviewWorkflow.id)
                },
                record = { ids ->
                    writes += ids
                    ids + reviewWorkflow.id
                },
            ) {
                refreshStarted.signalAndAwait { refreshResponse.await() }
            }
        withWorkflowCatalog(service, file) { catalog ->
            try {
                refreshStarted.await()
                val expected = WorkflowSnapshot(listOf(reviewWorkflow), listOf(reviewWorkflow.id))
                assertEquals(expected, catalog.state.value.snapshot)
                runStep { catalog.accepted(wireMessage(listOf(textDraftPart("/release-check")))) }
            } finally {
                refreshResponse.complete(listOf(reviewWorkflow, releaseWorkflow))
            }
        }
        assertEquals(listOf(listOf(releaseWorkflow.id)), writes)
        assertEquals(0, recentReads)
        val saved = Json.decodeFromString<WorkflowSnapshot>(file.readText())
        assertEquals(listOf(releaseWorkflow.id, reviewWorkflow.id), saved.recent)
    }

    @Test
    fun failedRecentWritePromotesLocallyAndReopensWithTheConfirmedOrder() = runTest {
        val workflows = listOf(reviewWorkflow, releaseWorkflow)
        val confirmed = listOf(reviewWorkflow.id)
        val file = temporary.newFile()
        val failingWrite =
            WorkflowService(recent = { confirmed }, record = { throw httpError(503) }) { workflows }
        withWorkflowCatalog(failingWrite, file) { catalog ->
            catalog.state.first { it.snapshot?.recent == confirmed }
            catalog.accepted(wireMessage(listOf(textDraftPart("/release-check"))))
            assertEquals(
                listOf(releaseWorkflow.id, reviewWorkflow.id),
                catalog.state
                    .first { it.snapshot?.recent?.firstOrNull() == releaseWorkflow.id }
                    .snapshot
                    ?.recent,
            )
        }
        val refreshGate = SuspendGate()
        val heldRead =
            WorkflowService(recent = { confirmed }) {
                refreshGate.hold()
                workflows
            }
        withWorkflowCatalog(heldRead, file) { reopened ->
            completeOnExit(refreshGate.release) {
                refreshGate.started.await()
                assertEquals(WorkflowSnapshot(workflows, confirmed), reopened.state.value.snapshot)
            }
        }
    }

    @Test
    fun restoresConfirmedCatalogForTheSameScopeAndClearsItOnDeniedRead() = runTest {
        val store =
            ComposerJournalStore(ApplicationProvider.getApplicationContext(), temporary.root)
        val identity =
            WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a", "scope-a")
        val file = store.workflowCacheFile(identity)
        val item = ComposerWorkflow("workflow", "release-check", "Release check", null)
        try {
            withWorkflowCatalog(WorkflowService { listOf(item) }, file)

            val allowResponse = CompletableDeferred<Unit>()
            val reads = Channel<Unit>(4)
            val denied = WorkflowService {
                reads.send(Unit)
                allowResponse.await()
                throw httpError(403)
            }
            coroutineScope {
                val reopened =
                    workflowCatalog(
                        denied,
                        store.workflowCacheFile(identity.copy(sessionId = "session-b")),
                    )
                val otherAccount =
                    workflowCatalog(
                        denied,
                        store.workflowCacheFile(identity.copy(userId = "user-b")),
                    )
                val otherAccess =
                    workflowCatalog(
                        denied,
                        store.workflowCacheFile(identity.copy(authorizationScope = "scope-b")),
                    )
                val otherWorkspace =
                    workflowCatalog(
                        denied,
                        store.workflowCacheFile(identity.copy(workspaceId = "org-b")),
                    )
                reopened.refresh()
                otherWorkspace.refresh()
                otherAccount.refresh()
                otherAccess.refresh()
                try {
                    repeat(4) { reads.receive() }
                    val restored = reopened.state.first { it.snapshot != null }
                    assertEquals(WorkflowSnapshot(listOf(item), listOf(item.id)), restored.snapshot)
                    assertNull(otherAccount.state.value.snapshot)
                    assertNull(otherWorkspace.state.value.snapshot)
                    assertNull(otherAccess.state.value.snapshot)
                } finally {
                    allowResponse.complete(Unit)
                    reads.close()
                }
                assertNull(reopened.state.first { it.failed }.snapshot)
            }
            assertFalse(file.exists())
        } finally {
            withContext(NonCancellable) { withTimeout(5_000) { store.close() } }
        }
    }

    @Test
    fun acceptedCommandRunsDuringRecentHistoryRetryWithoutBeingOverwritten() = runTest {
        val firstAttempt = CompletableDeferred<Unit>()
        val recentAttempts = mutableListOf<Long>()
        val writes = mutableListOf<List<String>>()
        val service =
            WorkflowService(
                recent = {
                    recentAttempts += testScheduler.currentTime
                    firstAttempt.complete(Unit)
                    if (recentAttempts.size == 1) throw httpError(503)
                    listOf(reviewWorkflow.id)
                },
                record = { ids ->
                    writes += ids
                    ids
                },
            ) {
                listOf(reviewWorkflow, releaseWorkflow)
            }
        withWorkflowCatalog(service) { catalog ->
            runStep { firstAttempt.await() }
            assertEquals(listOf(0L), recentAttempts)

            catalog.accepted(wireMessage(listOf(textDraftPart("/release-check"))))
            catalog.state.first { it.snapshot?.recent == listOf(releaseWorkflow.id) }
            assertEquals(listOf(listOf(releaseWorkflow.id)), writes)

            expectAfter(6_000L) { assertEquals(listOf(0L), recentAttempts) }
            assertEquals(listOf(releaseWorkflow.id), catalog.state.value.snapshot?.recent)
        }
    }

    @Test
    fun hostAdapterReadsCurrentSnapshotLazilyAndTracksRefreshDenialAndRecency() = runTest {
        val file = temporary.newFile()
        val workflowSnapshot = WorkflowSnapshot(listOf(reviewWorkflow), listOf(reviewWorkflow.id))
        file.writeText(
            Json.encodeToString(workflowSnapshot),
        )
        val firstReadStarted = CompletableDeferred<Unit>()
        val firstReadGate = CompletableDeferred<List<ComposerWorkflow>>()
        var reads = 0
        var denyNext = false
        val service =
            WorkflowService(
                recent = { listOf(reviewWorkflow.id) },
                record = { ids -> ids + reviewWorkflow.id },
            ) {
                reads++
                when {
                    reads == 1 -> {
                        firstReadStarted.signalAndAwait { firstReadGate.await() }
                    }
                    denyNext -> throw httpError(403)
                    else -> listOf(reviewWorkflow, releaseWorkflow)
                }
            }
        coroutineScope {
            val repository = workflowCatalog(service, file)
            val adapter = repository.composerWorkflowCatalog()
            assertEquals(0, reads)
            assertNull(adapter.current().snapshot)

            val visit = launch { adapter.showSuggestions(CHAT_PERSONAL) }
            try {
                firstReadStarted.await()
                val expected = listOf(ComposerWorkflowChoice("review", "review-changes"))
                assertEquals(expected, adapter.current().snapshot?.workflows)
                assertEquals(listOf(reviewWorkflow.id), adapter.current().snapshot?.recent)

                val seen = mutableListOf<ComposerWorkflowState>()
                val collector = launch { adapter.updates.collect(seen::add) }
                try {
                    runStep {}
                    assertEquals(adapter.current(), seen.last())

                    firstReadGate.complete(listOf(reviewWorkflow, releaseWorkflow))
                    val loaded = adapter.updates.first { it.snapshot?.workflows?.size == 2 }
                    assertEquals(1, reads)
                    val expectedList = listOf("review", "release")
                    assertEquals(expectedList, loaded.snapshot?.workflows?.map { it.id })
                    assertEquals(loaded, adapter.current())

                    repository.accepted(wireMessage(listOf(textDraftPart("/release-check"))))
                    val recorded =
                        adapter.updates.first {
                            it.snapshot?.recent == listOf(releaseWorkflow.id, reviewWorkflow.id)
                        }
                    assertEquals(recorded, adapter.current())

                    denyNext = true
                    repository.refresh()
                    val denied = adapter.updates.first { it.failed }
                    runStep {}
                    assertNull(denied.snapshot)
                    assertEquals(1L, denied.accessGeneration)
                    assertEquals(denied, adapter.current())
                    assertEquals(denied, seen.last())
                } finally {
                    collector.cancelAndJoin()
                }
            } finally {
                firstReadGate.complete(listOf(reviewWorkflow, releaseWorkflow))
                visit.cancelAndJoin()
            }
        }
    }

    private class WorkflowService(
        private val recent: suspend () -> List<String> = { listOf("workflow") },
        private val record: suspend (List<String>) -> List<String> = { it },
        private val read: suspend () -> List<ComposerWorkflow>,
    ) : ComposerWorkflowService {
        override suspend fun composerWorkflows() = read()

        override suspend fun recentComposerWorkflows() = recent()

        override suspend fun recordComposerWorkflowUse(ids: List<String>) = record(ids)
    }
}
