package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowService
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ComposerWorkflowCatalogTest {
    @get:Rule val temporary = TemporaryFolder()

    private val review = ComposerWorkflow("review", "review-changes", null, null)
    private val release = ComposerWorkflow("release", "release-check", null, null)

    private fun CoroutineScope.catalog(
        service: ComposerWorkflowService,
        file: File = temporary.newFile(),
    ) = ComposerWorkflowCatalog(service, file, this, { true }, { throw it })

    private suspend fun withCatalog(
        service: ComposerWorkflowService,
        file: File = temporary.newFile(),
        block: suspend CoroutineScope.(ComposerWorkflowCatalog) -> Unit = {},
    ) = coroutineScope {
        val catalog = catalog(service, file)
        catalog.refresh()
        block(catalog)
    }

    @Test
    fun showsTheCatalogWhileRecentHistoryIsStillLoading() = runTest {
        val recentRequested = CompletableDeferred<Unit>()
        val recentResponse = CompletableDeferred<List<String>>()
        val service =
            Service(
                recent = {
                    recentRequested.complete(Unit)
                    recentResponse.await()
                },
            ) {
                listOf(release)
            }
        withCatalog(service) { catalog ->
            try {
                recentRequested.await()
                assertEquals(listOf(release), catalog.state.value.snapshot?.workflows)
            } finally {
                recentResponse.complete(listOf(release.id))
            }
            assertEquals(
                listOf(release.id),
                catalog.state.first { it.snapshot?.recent?.isNotEmpty() == true }.snapshot?.recent,
            )
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recordsAnAcceptedCommandFromTheCatalogRefreshAlreadyInFlight() = runTest {
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshResponse = CompletableDeferred<List<ComposerWorkflow>>()
        val writes = mutableListOf<List<String>>()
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
            Service(
                record = { ids ->
                    writes += ids
                    ids
                },
            ) {
                refreshStarted.complete(Unit)
                refreshResponse.await()
            }
        withCatalog(service, file) { catalog ->
            try {
                refreshStarted.await()
                assertEquals(
                    ComposerWorkflowSnapshot(listOf(review), listOf(review.id)),
                    catalog.state.value.snapshot,
                )
                catalog.accepted("/release-check")
                runCurrent()
            } finally {
                refreshResponse.complete(listOf(review, release))
            }
        }
        assertEquals(listOf(listOf(release.id)), writes)
    }

    @Test
    fun failedRecentWritePromotesLocallyAndReopensWithTheConfirmedOrder() = runTest {
        val workflows = listOf(review, release)
        val confirmed = listOf(review.id)
        val file = temporary.newFile()
        val failingWrite =
            Service(
                recent = { confirmed },
                record = { throw ApiFailure.Http(503, null, null, null) },
            ) {
                workflows
            }
        withCatalog(failingWrite, file) { catalog ->
            catalog.state.first { it.snapshot?.recent == confirmed }
            catalog.accepted("/release-check")
            assertEquals(
                listOf(release.id, review.id),
                catalog.state
                    .first { it.snapshot?.recent?.firstOrNull() == release.id }
                    .snapshot
                    ?.recent,
            )
        }
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshResponse = CompletableDeferred<Unit>()
        val heldRead =
            Service(recent = { confirmed }) {
                refreshStarted.complete(Unit)
                refreshResponse.await()
                workflows
            }
        withCatalog(heldRead, file) { reopened ->
            try {
                refreshStarted.await()
                assertEquals(
                    ComposerWorkflowSnapshot(workflows, confirmed),
                    reopened.state.value.snapshot,
                )
            } finally {
                refreshResponse.complete(Unit)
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
            withCatalog(Service { listOf(item) }, file)

            val allowResponse = CompletableDeferred<Unit>()
            val reads = Channel<Unit>(3)
            val denied = Service {
                reads.send(Unit)
                allowResponse.await()
                throw ApiFailure.Http(403, null, null, null)
            }
            coroutineScope {
                val reopened =
                    catalog(denied, store.workflowCacheFile(identity.copy(sessionId = "session-b")))
                val otherAccount =
                    catalog(denied, store.workflowCacheFile(identity.copy(userId = "user-b")))
                val otherAccess =
                    catalog(
                        denied,
                        store.workflowCacheFile(identity.copy(authorizationScope = "scope-b")),
                    )
                reopened.refresh()
                otherAccount.refresh()
                otherAccess.refresh()
                try {
                    repeat(3) { reads.receive() }
                    val restored = reopened.state.first { it.snapshot != null }
                    assertEquals(
                        ComposerWorkflowSnapshot(listOf(item), listOf(item.id)),
                        restored.snapshot,
                    )
                    assertNull(otherAccount.state.value.snapshot)
                    assertNull(otherAccess.state.value.snapshot)
                } finally {
                    allowResponse.complete(Unit)
                    reads.close()
                }
                assertNull(reopened.state.first { it.failed }.snapshot)
            }
            assertFalse(file.exists())
        } finally {
            store.close()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun acceptedCommandRunsDuringRecentHistoryRetryWithoutBeingOverwritten() = runTest {
        val firstAttempt = CompletableDeferred<Unit>()
        val recentAttempts = mutableListOf<Long>()
        val writes = mutableListOf<List<String>>()
        val service =
            Service(
                recent = {
                    recentAttempts += testScheduler.currentTime
                    firstAttempt.complete(Unit)
                    if (recentAttempts.size == 1) throw ApiFailure.Http(503, null, null, null)
                    listOf(review.id)
                },
                record = { ids ->
                    writes += ids
                    ids
                },
            ) {
                listOf(review, release)
            }
        withCatalog(service) { catalog ->
            firstAttempt.await()
            runCurrent()
            assertEquals(listOf(0L), recentAttempts)

            catalog.accepted("/release-check")
            assertEquals(
                listOf(release.id),
                catalog.state.first { it.snapshot?.recent == listOf(release.id) }.snapshot?.recent,
            )
            assertEquals(listOf(listOf(release.id)), writes)

            advanceTimeBy(6_000L)
            runCurrent()
            assertEquals(listOf(0L), recentAttempts)
            assertEquals(listOf(release.id), catalog.state.value.snapshot?.recent)
        }
    }

    private class Service(
        private val recent: suspend () -> List<String> = { listOf("workflow") },
        private val record: suspend (List<String>) -> List<String> = { it },
        private val read: suspend () -> List<ComposerWorkflow>,
    ) : ComposerWorkflowService {
        override suspend fun composerWorkflows() = read()

        override suspend fun recentComposerWorkflows() = recent()

        override suspend fun recordComposerWorkflowUse(ids: List<String>) = record(ids)
    }
}
