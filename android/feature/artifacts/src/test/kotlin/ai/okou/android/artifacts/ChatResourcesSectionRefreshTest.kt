package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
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
            cache ->
            val catalog = model.observeCatalog(chat)
            val childrenRequests = AtomicInteger()
            val communicationsRequests = AtomicInteger()
            val childrenStarted = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            api.onPath(childrenPath) {
                childrenRequests.incrementAndGet()
                childrenStarted.complete(Unit)
                createdResponse("Created v1", "2026-01-02T00:00:00Z")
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
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                assertEquals(
                    listOf("Created v1", "Communicating v1"),
                    catalog.value.relatedChats.confirmed?.rows()?.map { it.title },
                )
                release.countDown()
                val denied = catalog.first {
                    it.relatedChats.failure == RelatedChatReadFailure.AccessLost
                }
                assertNull(cache.relatedSaved.receive())
                runCurrent()
                assertAllNull(denied.relatedChats.confirmed, denied.relatedChats.refreshFailure)
                assertFalse(catalog.value.relatedChats.checking)
                assertEachCount(1, childrenRequests.get(), communicationsRequests.get())
                if (status == 401) {
                    assertEquals(401, (sessionFailures.single() as ApiFailure.Http).status)
                } else assertTrue(sessionFailures.isEmpty())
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
            cache ->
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
                assertNull(cache.workflowSaved.receive())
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

    private fun withConfirmedSections(
        sessionFailure: (Exception) -> Unit = { throw it },
        block:
            suspend TestScope.(
                ArtifactsTestApi,
                ArtifactCatalogModel,
                MutableSharedFlow<ArtifactCatalogChanges>,
                RecordingResourceCache,
            ) -> Unit,
    ) {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        RecordingResourceCache(trackRelated = true).use { cache ->
            withArtifactCatalogModel(
                catalogChanges = changes,
                cache = cache,
                sessionFailure = sessionFailure,
            ) { api, model, _ ->
                api.onPath(childrenPath) { createdResponse("Created v1", "2026-01-02T00:00:00Z") }
                api.onPath(communicationsPath) {
                    communicationsResponse("Communicating v1", "2026-01-01T00:00:00Z")
                }
                api.onPath("/api/workflows") { workflowsResponse("Workflow v1") }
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
                assertNotNull(cache.relatedSaved.receive())
                assertNotNull(cache.workflowSaved.receive())
                runCurrent()
                block(api, model, changes, cache)
            }
        }
    }
}

private const val CHILD_CHAT_ID = "22222222-2222-4222-8222-222222222222"
private const val COMM_CHAT_ID = "33333333-3333-4333-8333-333333333333"
private const val WORKFLOW_ID = "referenced-workflow"

private fun createdResponse(title: String, createdAt: String): MockResponse =
    """{"items":[{"threadId":"$CHILD_CHAT_ID","title":"$title","createdAt":"$createdAt","status":"idle"}]}"""
        .toJsonResponse()

private fun communicationsResponse(title: String, lastMessageAt: String): MockResponse =
    """{"items":[{"threadId":"$COMM_CHAT_ID","title":"$title","lastMessageAt":"$lastMessageAt","status":"idle"}]}"""
        .toJsonResponse()

private fun workflowsResponse(title: String): MockResponse =
    """[{"id":"$WORKFLOW_ID","name":"release","displayName":"$title"}]""".toJsonResponse()
