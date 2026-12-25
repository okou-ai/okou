package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ChatResourcesSectionRefreshTest {
    private val chat = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
    private val relatedChange = ArtifactCatalogChange(list = true)
    private val workflowChange = ArtifactCatalogChange(workflowThreads = setOf(TEST_CHAT_PERSONAL))
    private val childrenPath = "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children"
    private val communicationsPath =
        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/communications"

    @Test fun relatedChatRecoveryAfterRetriesIsSilent() = checkRelatedChatRefresh(recover = true)

    @Test fun relatedChatReportsOnlyTheFinalFailure() = checkRelatedChatRefresh(recover = false)

    private fun checkRelatedChatRefresh(recover: Boolean) =
        withConfirmedSections { api, model, changes, _, _ ->
            val catalog = model.observeCatalog(chat)
            val failures = mutableListOf<Long>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                catalog
                    .map { it.relatedChats.refreshFailure?.order }
                    .distinctUntilChanged()
                    .collect { order ->
                        if (order != null) failures.add(order)
                    }
            }

            val childrenAttempts = AtomicInteger()
            val communicationsAttempts = AtomicInteger()
            val firstChildren = CompletableDeferred<Unit>()
            val firstCommunications = CompletableDeferred<Unit>()
            val followUpChildren = CompletableDeferred<Unit>()
            val followUpCommunications = CompletableDeferred<Unit>()
            val releaseFirst = CountDownLatch(1)
            val releaseFollowUp = CountDownLatch(1)
            api.onPath(childrenPath) {
                val attempt = childrenAttempts.incrementAndGet()
                if (attempt == 1) {
                    firstChildren.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    followUpChildren.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                if (recover && attempt == 4) {
                    jsonResponse(createdJson(CHILD_CHAT_ID, "Created v2", "2026-01-03T00:00:00Z"))
                } else MockResponse().setResponseCode(503)
            }
            api.onPath(communicationsPath) {
                val attempt = communicationsAttempts.incrementAndGet()
                if (attempt == 1) {
                    firstCommunications.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    followUpCommunications.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                if (recover && attempt == 4) {
                    jsonResponse(
                        communicationsJson(
                            COMM_CHAT_ID,
                            "Communicating v2",
                            "2026-01-04T00:00:00Z",
                        ),
                    )
                } else MockResponse().setResponseCode(503)
            }
            releaseLatches(releaseFirst, releaseFollowUp) {
                changes.emit(relatedChange)
                firstChildren.await()
                firstCommunications.await()
                repeat(3) { changes.emit(relatedChange) }
                runCurrent()
                releaseFirst.countDown()
                followUpChildren.await()
                followUpCommunications.await()

                val interim = catalog.value.relatedChats
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                assertTrue(interim.checking)
                assertEquals(
                    listOf("Created v1", "Communicating v1"),
                    interim.confirmed?.rows()?.map { it.title },
                )
                assertNull(interim.failure)
                assertNull(interim.refreshFailure)
                assertTrue(failures.isEmpty())

                releaseFollowUp.countDown()
                val settled = catalog.first { !it.relatedChats.checking }.relatedChats
                if (recover) {
                    assertEquals(
                        listOf("Communicating v2", "Created v2"),
                        settled.confirmed?.rows()?.map { it.title },
                    )
                    assertNull(settled.failure)
                    assertNull(settled.refreshFailure)
                    assertTrue(failures.isEmpty())
                    assertEquals(4, childrenAttempts.get())
                    assertEquals(4, communicationsAttempts.get())
                } else {
                    assertEquals(
                        listOf("Created v1", "Communicating v1"),
                        settled.confirmed?.rows()?.map { it.title },
                    )
                    assertNull(settled.failure)
                    assertEquals(listOf(checkNotNull(settled.refreshFailure).order), failures)
                    assertEquals(6, childrenAttempts.get())
                    assertEquals(6, communicationsAttempts.get())
                }
            }
        }

    @Test
    fun relatedChatPartialSuccessPreservesUpdatedSourceAcrossFollowUpAndFinalFailure() =
        withConfirmedSections { api, model, changes, _, _ ->
            val catalog = model.observeCatalog(chat)
            val failures = mutableListOf<Long>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                catalog
                    .map { it.relatedChats.refreshFailure?.order }
                    .distinctUntilChanged()
                    .collect { order ->
                        if (order != null) failures.add(order)
                    }
            }

            val childrenAttempts = AtomicInteger()
            val communicationsAttempts = AtomicInteger()
            val firstChildren = CompletableDeferred<Unit>()
            val firstCommunications = CompletableDeferred<Unit>()
            val followUpChildren = CompletableDeferred<Unit>()
            val followUpCommunications = CompletableDeferred<Unit>()
            val releaseFirst = CountDownLatch(1)
            val releaseFollowUp = CountDownLatch(1)
            api.onPath(childrenPath) {
                val attempt = childrenAttempts.incrementAndGet()
                if (attempt == 1) {
                    firstChildren.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 2) {
                    followUpChildren.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 1) {
                    jsonResponse(createdJson(CHILD_CHAT_ID, "Created v2", "2026-01-03T00:00:00Z"))
                } else MockResponse().setResponseCode(503)
            }
            api.onPath(communicationsPath) {
                val attempt = communicationsAttempts.incrementAndGet()
                if (attempt == 1) {
                    firstCommunications.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    followUpCommunications.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    jsonResponse(
                        communicationsJson(
                            COMM_CHAT_ID,
                            "Communicating v2",
                            "2026-01-04T00:00:00Z",
                        ),
                    )
                } else MockResponse().setResponseCode(503)
            }
            releaseLatches(releaseFirst, releaseFollowUp) {
                changes.emit(relatedChange)
                firstChildren.await()
                firstCommunications.await()
                repeat(3) { changes.emit(relatedChange) }
                runCurrent()
                releaseFirst.countDown()
                followUpChildren.await()
                followUpCommunications.await()

                val interim = catalog.value.relatedChats
                assertTrue(interim.checking)
                assertEquals(
                    listOf("Created v2", "Communicating v1"),
                    interim.confirmed?.rows()?.map { it.title },
                )
                assertNull(interim.failure)
                assertNull(interim.refreshFailure)
                assertTrue(failures.isEmpty())

                releaseFollowUp.countDown()
                val settled = catalog.first { !it.relatedChats.checking }.relatedChats
                assertEquals(
                    listOf("Communicating v2", "Created v2"),
                    settled.confirmed?.rows()?.map { it.title },
                )
                assertNull(settled.failure)
                assertEquals(listOf(checkNotNull(settled.refreshFailure).order), failures)
                assertEquals(4, childrenAttempts.get())
                assertEquals(4, communicationsAttempts.get())
            }
        }

    @Test
    fun relatedChatPartialSuccessOnFinalRoundPreservesWorkingSourceAndSurfacesOneFailure() =
        withConfirmedSections { api, model, changes, _, _ ->
            val catalog = model.observeCatalog(chat)
            val failures = mutableListOf<Long>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                catalog
                    .map { it.relatedChats.refreshFailure?.order }
                    .distinctUntilChanged()
                    .collect { order ->
                        if (order != null) failures.add(order)
                    }
            }

            val childrenAttempts = AtomicInteger()
            val communicationsAttempts = AtomicInteger()
            api.onPath(childrenPath) {
                childrenAttempts.incrementAndGet()
                jsonResponse(createdJson(CHILD_CHAT_ID, "Created v2", "2026-01-03T00:00:00Z"))
            }
            api.onPath(communicationsPath) {
                communicationsAttempts.incrementAndGet()
                MockResponse().setResponseCode(503)
            }

            changes.emit(relatedChange)
            val settled = catalog.first { it.relatedChats.refreshFailure != null }.relatedChats
            assertFalse(settled.checking)
            assertEquals(
                listOf("Created v2", "Communicating v1"),
                settled.confirmed?.rows()?.map { it.title },
            )
            assertNull(settled.failure)
            assertEquals(listOf(checkNotNull(settled.refreshFailure).order), failures)
            assertEquals(1, childrenAttempts.get())
            assertEquals(3, communicationsAttempts.get())
        }

    @Test
    fun relatedChatDenialEvictsRowsAndDropsPendingRefresh() =
        checkRelatedChatAccessLoss(status = 403)

    @Test
    fun relatedChatExpiredSessionEvictsRowsAndDropsPendingRefresh() =
        checkRelatedChatAccessLoss(status = 401)

    private fun checkRelatedChatAccessLoss(status: Int) {
        val sessionFailures = mutableListOf<Exception>()
        withConfirmedSections(sessionFailure = { sessionFailures.add(it) }) {
            api,
            model,
            changes,
            relatedSaved,
            _ ->
            val catalog = model.observeCatalog(chat)
            val childrenRequests = AtomicInteger()
            val communicationsRequests = AtomicInteger()
            val childrenStarted = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            api.onPath(childrenPath) {
                childrenRequests.incrementAndGet()
                childrenStarted.complete(Unit)
                jsonResponse(createdJson(CHILD_CHAT_ID, "Created v1", "2026-01-02T00:00:00Z"))
            }
            api.onPath(communicationsPath) {
                communicationsRequests.incrementAndGet()
                started.complete(Unit)
                check(release.await(8, TimeUnit.SECONDS))
                MockResponse().setResponseCode(status)
            }
            releaseLatches(release) {
                changes.emit(relatedChange)
                childrenStarted.await()
                started.await()
                repeat(3) { changes.emit(relatedChange) }
                runCurrent()
                assertEquals(
                    listOf("Created v1", "Communicating v1"),
                    catalog.value.relatedChats.confirmed?.rows()?.map { it.title },
                )
                release.countDown()
                val denied = catalog.first {
                    it.relatedChats.failure == RelatedChatReadFailure.AccessLost
                }
                assertNull(relatedSaved.receive())
                runCurrent()
                assertNull(denied.relatedChats.confirmed)
                assertNull(denied.relatedChats.refreshFailure)
                assertFalse(catalog.value.relatedChats.checking)
                assertEquals(1, childrenRequests.get())
                assertEquals(1, communicationsRequests.get())
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                if (status == 401) {
                    assertEquals(401, (sessionFailures.single() as ApiFailure.Http).status)
                } else assertTrue(sessionFailures.isEmpty())
            }
        }
    }

    @Test fun workflowRecoveryAfterRetriesIsSilent() = checkWorkflowRefresh(recover = true)

    @Test fun workflowReportsOnlyTheFinalFailure() = checkWorkflowRefresh(recover = false)

    private fun checkWorkflowRefresh(recover: Boolean) =
        withConfirmedSections { api, model, changes, _, _ ->
            val catalog = model.observeCatalog(chat)
            val failures = mutableListOf<Long>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                catalog
                    .map { it.workflows.refreshFailure?.order }
                    .distinctUntilChanged()
                    .collect { order ->
                        if (order != null) failures.add(order)
                    }
            }

            val attempts = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val following = CompletableDeferred<Unit>()
            val releaseFirst = CountDownLatch(1)
            val releaseFollowUp = CountDownLatch(1)
            api.onPath("/api/workflows") {
                val attempt = attempts.incrementAndGet()
                if (attempt == 1) {
                    started.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    following.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                if (recover && attempt == 4) jsonResponse(workflowsJson("Workflow v2"))
                else MockResponse().setResponseCode(503)
            }
            releaseLatches(releaseFirst, releaseFollowUp) {
                changes.emit(workflowChange)
                started.await()
                repeat(3) { changes.emit(workflowChange) }
                runCurrent()
                releaseFirst.countDown()
                following.await()

                val interim = catalog.value.workflows
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                assertTrue(interim.checking)
                assertEquals(listOf("Workflow v1"), interim.confirmed?.items?.map { it.title })
                assertFalse(interim.failed)
                assertFalse(interim.denied)
                assertNull(interim.refreshFailure)
                assertTrue(failures.isEmpty())

                releaseFollowUp.countDown()
                val settled = catalog.first { !it.workflows.checking }.workflows
                if (recover) {
                    assertEquals(listOf("Workflow v2"), settled.confirmed?.items?.map { it.title })
                    assertFalse(settled.failed)
                    assertNull(settled.refreshFailure)
                    assertTrue(failures.isEmpty())
                    assertEquals(4, attempts.get())
                } else {
                    assertEquals(listOf("Workflow v1"), settled.confirmed?.items?.map { it.title })
                    assertFalse(settled.failed)
                    assertEquals(listOf(checkNotNull(settled.refreshFailure).order), failures)
                    assertEquals(6, attempts.get())
                }
            }
        }

    @Test
    fun workflowDenialEvictsDataAndDropsPendingRefresh() = checkWorkflowAccessLoss(status = 403)

    @Test
    fun workflowExpiredSessionEvictsDataAndDropsPendingRefresh() =
        checkWorkflowAccessLoss(status = 401)

    private fun checkWorkflowAccessLoss(status: Int) {
        val sessionFailures = mutableListOf<Exception>()
        withConfirmedSections(sessionFailure = { sessionFailures.add(it) }) {
            api,
            model,
            changes,
            _,
            workflowSaved ->
            val catalog = model.observeCatalog(chat)
            val requests = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            api.onPath("/api/workflows") {
                requests.incrementAndGet()
                started.complete(Unit)
                check(release.await(8, TimeUnit.SECONDS))
                MockResponse().setResponseCode(status)
            }
            releaseLatches(release) {
                changes.emit(workflowChange)
                started.await()
                repeat(3) { changes.emit(workflowChange) }
                runCurrent()
                assertEquals(
                    listOf("Workflow v1"),
                    catalog.value.workflows.confirmed?.items?.map { it.title },
                )
                release.countDown()
                val denied = catalog.first { it.workflows.denied }
                assertNull(workflowSaved.receive())
                runCurrent()
                assertNull(denied.workflows.confirmed)
                assertFalse(denied.workflows.failed)
                assertNull(denied.workflows.refreshFailure)
                assertFalse(catalog.value.workflows.checking)
                assertEquals(1, requests.get())
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                if (status == 401) {
                    assertEquals(401, (sessionFailures.single() as ApiFailure.Http).status)
                } else assertTrue(sessionFailures.isEmpty())
            }
        }
    }

    @Test
    fun coldRelatedAndWorkflowReadsDeferTemporaryFailureUntilFinalRefresh() {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        withArtifactCatalogModel(catalogChanges = changes) { api, model, _ ->
            val catalog = model.observeCatalog(chat)
            val relatedFailures = mutableListOf<Long>()
            val workflowFailures = mutableListOf<Long>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                catalog
                    .map { it.relatedChats.refreshFailure?.order }
                    .distinctUntilChanged()
                    .collect { order ->
                        if (order != null) relatedFailures.add(order)
                    }
            }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                catalog
                    .map { it.workflows.refreshFailure?.order }
                    .distinctUntilChanged()
                    .collect { order ->
                        if (order != null) workflowFailures.add(order)
                    }
            }

            val childrenAttempts = AtomicInteger()
            val communicationsAttempts = AtomicInteger()
            val workflowAttempts = AtomicInteger()
            val firstChildren = CompletableDeferred<Unit>()
            val firstCommunications = CompletableDeferred<Unit>()
            val firstWorkflows = CompletableDeferred<Unit>()
            val followUpChildren = CompletableDeferred<Unit>()
            val followUpCommunications = CompletableDeferred<Unit>()
            val followUpWorkflows = CompletableDeferred<Unit>()
            val releaseFirst = CountDownLatch(1)
            val releaseFollowUp = CountDownLatch(1)
            api.onPath(childrenPath) {
                val attempt = childrenAttempts.incrementAndGet()
                if (attempt == 1) {
                    firstChildren.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    followUpChildren.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                MockResponse().setResponseCode(503)
            }
            api.onPath(communicationsPath) {
                val attempt = communicationsAttempts.incrementAndGet()
                if (attempt == 1) {
                    firstCommunications.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    followUpCommunications.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                MockResponse().setResponseCode(503)
            }
            api.onPath("/api/workflows") {
                val attempt = workflowAttempts.incrementAndGet()
                if (attempt == 1) {
                    firstWorkflows.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    followUpWorkflows.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                MockResponse().setResponseCode(503)
            }
            releaseLatches(releaseFirst, releaseFollowUp) {
                model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf(WORKFLOW_ID))
                model.setActive(true, chat)
                firstChildren.await()
                firstCommunications.await()
                firstWorkflows.await()
                changes.emit(ArtifactCatalogChange(resync = true))
                runCurrent()
                releaseFirst.countDown()
                followUpChildren.await()
                followUpCommunications.await()
                followUpWorkflows.await()

                val interim = catalog.value
                assertTrue(interim.relatedChats.checking)
                assertNull(interim.relatedChats.confirmed)
                assertNull(interim.relatedChats.failure)
                assertNull(interim.relatedChats.refreshFailure)
                assertTrue(interim.workflows.checking)
                assertNull(interim.workflows.confirmed)
                assertFalse(interim.workflows.failed)
                assertFalse(interim.workflows.denied)
                assertNull(interim.workflows.refreshFailure)
                assertTrue(relatedFailures.isEmpty())
                assertTrue(workflowFailures.isEmpty())

                releaseFollowUp.countDown()
                val settled = catalog.first { !it.relatedChats.checking && !it.workflows.checking }
                assertNull(settled.relatedChats.confirmed)
                assertEquals(RelatedChatReadFailure.Temporary, settled.relatedChats.failure)
                assertNull(settled.relatedChats.refreshFailure)
                assertNull(settled.workflows.confirmed)
                assertTrue(settled.workflows.failed)
                assertNull(settled.workflows.refreshFailure)
                assertTrue(relatedFailures.isEmpty())
                assertTrue(workflowFailures.isEmpty())
                assertEquals(6, childrenAttempts.get())
                assertEquals(6, communicationsAttempts.get())
                assertEquals(6, workflowAttempts.get())
            }
        }
    }

    private fun withConfirmedSections(
        sessionFailure: (Exception) -> Unit = { throw it },
        block:
            suspend TestScope.(
                ArtifactsTestApi,
                ArtifactCatalogModel,
                MutableSharedFlow<ArtifactCatalogChanges>,
                Channel<ConfirmedRelatedChats?>,
                Channel<ConfirmedWorkflowResources?>,
            ) -> Unit,
    ) {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        val relatedSaved = Channel<ConfirmedRelatedChats?>(Channel.UNLIMITED)
        val workflowSaved = Channel<ConfirmedWorkflowResources?>(Channel.UNLIMITED)
        var storedRelated: ConfirmedRelatedChats? = null
        var storedWorkflows: ConfirmedWorkflowResources? = null
        val cache =
            object : ArtifactCatalogCache {
                override suspend fun loadArtifactCatalog(threadId: String) = null

                override suspend fun saveArtifactCatalog(
                    threadId: String,
                    snapshot: ConfirmedArtifactCatalog,
                    appendedTo: ConfirmedArtifactCatalog?,
                ) = Unit

                override suspend fun deleteArtifactCatalog(threadId: String?) = Unit

                override suspend fun invalidateArtifactCatalogs(ids: Set<String>) = Unit

                override suspend fun loadRelatedResources(threadId: String) = storedRelated

                override suspend fun saveRelatedResources(
                    threadId: String,
                    data: ConfirmedRelatedChats?,
                ) {
                    storedRelated = data
                    check(relatedSaved.trySend(data).isSuccess)
                }

                override suspend fun loadWorkflowResources(threadId: String) = storedWorkflows

                override suspend fun saveWorkflowResources(
                    threadId: String,
                    data: ConfirmedWorkflowResources?,
                ) {
                    storedWorkflows = data
                    check(workflowSaved.trySend(data).isSuccess)
                }

                override suspend fun deleteRelatedResources(threadId: String?) = Unit
            }
        try {
            withArtifactCatalogModel(
                catalogChanges = changes,
                cache = cache,
                sessionFailure = sessionFailure,
            ) { api, model, _ ->
                api.onPath(childrenPath) {
                    jsonResponse(createdJson(CHILD_CHAT_ID, "Created v1", "2026-01-02T00:00:00Z"))
                }
                api.onPath(communicationsPath) {
                    jsonResponse(
                        communicationsJson(
                            COMM_CHAT_ID,
                            "Communicating v1",
                            "2026-01-01T00:00:00Z",
                        ),
                    )
                }
                api.onPath("/api/workflows") { jsonResponse(workflowsJson("Workflow v1")) }
                model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf(WORKFLOW_ID))
                model.setActive(true, chat)
                model.observeCatalog(chat).first {
                    it.page != null &&
                        it.reading == null &&
                        it.relatedChats.confirmed != null &&
                        !it.relatedChats.checking &&
                        it.workflows.confirmed != null &&
                        !it.workflows.checking
                }
                assertNotNull(relatedSaved.receive())
                assertNotNull(workflowSaved.receive())
                runCurrent()
                block(api, model, changes, relatedSaved, workflowSaved)
            }
        } finally {
            relatedSaved.close()
            workflowSaved.close()
        }
    }
}

private const val CHILD_CHAT_ID = "22222222-2222-4222-8222-222222222222"
private const val COMM_CHAT_ID = "33333333-3333-4333-8333-333333333333"
private const val WORKFLOW_ID = "referenced-workflow"

private fun createdJson(threadId: String, title: String, createdAt: String): String =
    """{"items":[{"threadId":"$threadId","title":"$title","createdAt":"$createdAt","status":"idle"}]}"""

private fun communicationsJson(threadId: String, title: String, lastMessageAt: String): String =
    """{"items":[{"threadId":"$threadId","title":"$title","lastMessageAt":"$lastMessageAt","status":"idle"}]}"""

private fun workflowsJson(title: String): String =
    """[{"id":"$WORKFLOW_ID","name":"release","displayName":"$title"}]"""
