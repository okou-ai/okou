package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactCatalogChange as CatalogChange
import ai.okou.android.artifacts.ArtifactQuery as Query
import ai.okou.android.artifacts.RelatedChatResource as ChatResource
import java.io.ByteArrayOutputStream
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

    @Test
    fun unauthorizedArtifactCatalogStopsPaginatedReadAndBlocksSaveAndMediaRenewal() {
        var authorized = true
        withArtifactCatalogModel(authorized = { authorized }) { api, model, _ ->
            val startedSecond = Channel<Unit>(1)
            val releasedSecond = Channel<Unit>(1)
            val releaseSecond = CountDownLatch(1)
            var catalogRequests = 0
            var artifactDetailRequests = 0
            val twoItemPage =
                """{"artifacts":[{"id":"a1","title":"Artifact 1","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null},{"id":"a2","title":"Artifact 2","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}],"nextCursor":null}"""
            val partialPageWithCursor =
                """{"artifacts":[{"id":"a1","title":"Artifact 1","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}],"nextCursor":"cursor-page-2"}"""
            api.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath
                when {
                    path == "/api/artifacts/catalog" -> {
                        catalogRequests++
                        when (catalogRequests) {
                            1 -> twoItemPage.toJsonResponse()
                            2 -> {
                                startedSecond.trySend(Unit)
                                check(releaseSecond.await(8, TimeUnit.SECONDS))
                                releasedSecond.trySend(Unit)
                                partialPageWithCursor.toJsonResponse()
                            }
                            else -> twoItemPage.toJsonResponse()
                        }
                    }
                    path != null && path.startsWith("/api/artifacts/") -> {
                        artifactDetailRequests++
                        null
                    }
                    else -> null
                }
            }
            releaseLatches(releaseSecond) {
                val query = Query(chatThreadId = TEST_CHAT_PERSONAL)
                model.setActive(true, query)
                val initial =
                    model.observeCatalog(query).first {
                        it.page?.items?.size == 2 && it.reading == null
                    }
                assertEquals(1, catalogRequests)
                assertEquals(2, initial.page?.items?.size)

                model.setActive(false)
                model.setActive(true, query)
                startedSecond.receive()
                authorized = false
                releaseSecond.countDown()
                runStep { releasedSecond.receive() }

                assertEquals(2, catalogRequests)
                assertEquals(2, model.observeCatalog(query).value.page?.items?.size)
                model.save("a1") { ByteArrayOutputStream() }
                runCurrent()
                assertNull(model.saveResult.value)
                runStep { model.select("a1") }
                assertNull(model.previewStore.renewMediaAccess("a1"))
                assertEquals(0, artifactDetailRequests)
                model.setActive(false)
                runStep { model.setActive(true, query) }
                assertEquals(2, catalogRequests)
            }
        }
    }

    @Test
    fun workspaceChangesDuringAppendRefreshTheLoadedRangeOnce() =
        changesDuringAppendRefreshTheLoadedRangeOnce(Query())

    @Test
    fun chatChangesDuringAppendRefreshTheLoadedRangeOnce() =
        changesDuringAppendRefreshTheLoadedRangeOnce(Query(chatThreadId = TEST_CHAT_PERSONAL))

    private fun changesDuringAppendRefreshTheLoadedRangeOnce(query: Query) =
        withResources { api, model, changes ->
            val catalog = model.observeCatalog(query)
            val pages = Channel<String>(Channel.UNLIMITED)
            val release = CountDownLatch(1)
            val refresh = CountDownLatch(1)
            api.onPath("/api/artifacts/catalog") { request ->
                val cursor = request.requestUrl?.queryParameter("cursor")
                val version = if (release.count != 0L) "old" else "new"
                val id = "$version-${cursor ?: "first"}"
                check(pages.trySend(id).isSuccess)
                if (cursor == null) {
                    if (version == "new") check(refresh.await(8, TimeUnit.SECONDS))
                    singleArtifactCatalogJson(id)
                        .replace(
                            """"nextCursor":null""",
                            """"nextCursor":"second"""",
                        )
                        .toJsonResponse()
                } else {
                    check(release.await(8, TimeUnit.SECONDS))
                    singleArtifactCatalogJson(id).toJsonResponse()
                }
            }
            releaseLatches(release, refresh) {
                model.setActive(true, query)
                model.awaitReadyCatalog(query)
                assertEquals("old-first", pages.receive())
                if (query.chatThreadId != null) {
                    catalog.first { it.relatedChats.confirmed != null }
                    runStep {
                        changes.emit(CatalogChange(artifactThreads = setOf(TEST_CHAT_IN_PROJECT)))
                    }
                    assertNull(catalog.value.reading)
                }
                model.loadNext()
                assertEquals("old-second", pages.receive())
                repeat(3) {
                    runStep {
                        changes.emit(CatalogChange(artifactThreads = setOf(TEST_CHAT_PERSONAL)))
                    }
                }
                assertEquals(ArtifactCatalogRead.More, catalog.value.reading)
                assertEquals("old-first", catalog.value.page?.items?.single()?.id)
                assertTrue(pages.tryReceive().isFailure)
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                release.signalAndAwait { assertEquals("new-first", pages.receive()) }
                assertEquals(ArtifactCatalogRead.Refreshing, catalog.value.reading)
                val expectedList = listOf("old-first", "old-second")
                assertEquals(expectedList, catalog.value.page?.items?.map { it.id })
                refresh.countDown()
                val updated = catalog.first { it.page?.items?.firstOrNull()?.id == "new-first" }
                assertEquals(listOf("new-first", "new-second"), updated.page?.items?.map { it.id })
                assertEquals("new-second", pages.receive())
                runCurrent()
                assertAllNull(catalog.value.reading, catalog.value.refreshFailure)
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                assertTrue(pages.tryReceive().isFailure)
            }
        }

    private suspend fun ArtifactCatalogModel.awaitReadyCatalog(query: Query) =
        observeCatalog(query).first { it.page != null && it.reading == null }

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
