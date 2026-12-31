package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactCatalogChange as CatalogChange
import ai.okou.android.artifacts.ArtifactQuery as Query
import ai.okou.android.artifacts.RelatedChatResource as ChatResource
import java.util.concurrent.*
import kotlin.time.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
class ChatResourcesRefreshTest {
    private inline fun TestScope.runStep(action: () -> Unit) {
        action()
        runCurrent()
    }

    @Test
    fun deniedRelatedReadDropsPendingDemandAndAllowsANewRefresh() =
        withResources { api, model, changes ->
            val paths = relationPaths(TEST_CHAT_PERSONAL)
            val started = Channel<String>(Channel.UNLIMITED)
            val releaseDenial = CountDownLatch(1)
            api.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath
                if (path in paths) {
                    val relation = checkNotNull(path)
                    val deny = releaseDenial.count != 0L && relation.endsWith("/communications")
                    check(started.trySend(relation).isSuccess)
                    if (deny) {
                        check(releaseDenial.await(8, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(403)
                    } else EmptyRelations.toJsonResponse()
                } else null
            }
            releaseLatches(releaseDenial) {
                val query = Query(chatThreadId = TEST_CHAT_PERSONAL)
                val catalog = model.observeCatalog(query)
                model.setActive(true, query)
                started.awaitPaths(paths)
                runStep { changes.emit(CatalogChange(list = true)) }

                releaseDenial.countDown()
                val denied = catalog.first {
                    it.relatedChats.failure == RelatedChatReadFailure.AccessLost
                }
                assertNull(denied.relatedChats.confirmed)
                runCurrent()
                assertEquals(denied.relatedChats, catalog.value.relatedChats)
                assertTrue(started.tryReceive().isFailure)

                changes.emit(CatalogChange(list = true))
                started.awaitPaths(paths)
                val recovered = catalog.first {
                    !it.relatedChats.checking && it.relatedChats.confirmed != null
                }
                assertEquals(emptyList<ChatResource>(), recovered.relatedChats.confirmed?.rows())
            }
        }

    @Test
    fun workflowResources403ClearsMemoryAndPersistedCacheWithoutFabricatingEmptySnapshot() {
        RecordingResourceCache(trackRelated = false).use { cache ->
            withArtifactCatalogModel(cache = cache) { api, model, _ ->
                val query = Query(chatThreadId = TEST_CHAT_PERSONAL)
                model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf("referenced-workflow"))
                model.setActive(true, query)
                model.awaitConfirmedResources(query)
                assertNotNull(cache.workflowSaved.receive())
                runCurrent()
                assertNotNull(cache.storedWorkflows)
                assertTrue(cache.workflowSaved.tryReceive().isFailure)

                api.onPath("/api/workflows") { MockResponse().setResponseCode(403) }
                model.setActive(false)
                model.setActive(true, query)
                val denied = model.observeCatalog(query).first { it.workflows.denied }
                assertNull(cache.workflowSaved.receive())
                runCurrent()
                assertNull(denied.workflows.confirmed)
                assertFalse(denied.workflows.failed)
                assertNull(cache.storedWorkflows)
                assertTrue(cache.workflowSaved.tryReceive().isFailure)
            }
        }
    }

    private fun withResources(
        verify:
            suspend TestScope.(
                ArtifactsTestApi,
                ArtifactCatalogModel,
                MutableSharedFlow<ArtifactCatalogChanges>,
            ) -> Unit,
    ) {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        withArtifactCatalogModel(catalogChanges = changes) { api, model, _ ->
            verify(api, model, changes)
        }
    }

    private fun relationPaths(threadId: String) =
        setOf(
            "/api/chat-threads/$threadId/relations/children",
            "/api/chat-threads/$threadId/relations/communications",
        )

    private suspend fun Channel<String>.awaitPaths(expected: Set<String>) =
        assertEquals(expected, List(expected.size) { receive() }.toSet())

    private suspend fun ArtifactCatalogModel.awaitConfirmedResources(query: Query) =
        observeCatalog(query).first {
            it.page != null &&
                it.reading == null &&
                it.relatedChats.confirmed != null &&
                !it.relatedChats.checking &&
                it.workflows.confirmed != null &&
                !it.workflows.checking
        }
}

private const val EmptyRelations = """{"items":[]}"""
