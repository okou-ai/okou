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
class ArtifactCatalogRefreshTest {
    private val chat = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
    private val change = ArtifactCatalogChange(artifactThreads = setOf(TEST_CHAT_PERSONAL))

    @Test
    fun workspaceDenialClearsRowsAndDropsQueuedResync() =
        checkAccessLoss(ArtifactQuery(), ArtifactCatalogChange(resync = true), 403)

    @Test
    fun chatDenialClearsRowsWithoutRunningThePendingRefresh() = checkAccessLoss(chat, change, 403)

    @Test
    fun expiredSessionStopsPendingReadsAndReportsSessionLoss() = checkAccessLoss(chat, change, 401)

    private fun checkAccessLoss(query: ArtifactQuery, trigger: ArtifactCatalogChange, status: Int) {
        val sessionFailures = mutableListOf<Exception>()
        withConfirmedCatalog(query, sessionFailure = { sessionFailures.add(it) }) {
            api,
            model,
            changes ->
            val requests = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            api.onPath("/api/artifacts/catalog") {
                requests.incrementAndGet()
                started.complete(Unit)
                check(release.await(8, TimeUnit.SECONDS))
                MockResponse().setResponseCode(status)
            }
            releaseLatches(release) {
                val catalog = model.observeCatalog(query)
                changes.emit(trigger)
                started.await()
                changes.emit(trigger)
                runCurrent()
                assertEquals("confirmed", catalog.value.page?.items?.single()?.id)
                release.countDown()
                val denied = catalog.first { it.failedRead == ArtifactCatalogFailure.Denied }
                runCurrent()
                assertAllNull(denied.page, denied.refreshFailure, catalog.value.reading)
                assertEquals(1, requests.get())
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                if (status == 401) {
                    assertEquals(401, (sessionFailures.single() as ApiFailure.Http).status)
                } else assertTrue(sessionFailures.isEmpty())
            }
        }
    }

    @Test
    fun fullyOverlappingPageAdvancesTheCursorWithoutReplacingConfirmedRows() =
        withConfirmedCatalog(chat) { api, model, _ ->
            val catalog = model.observeCatalog(chat)
            val first = checkNotNull(catalog.value.page)
            api.onPath("/api/artifacts/catalog") { request ->
                when (request.requestUrl?.queryParameter("cursor")) {
                    "second" ->
                        singleArtifactCatalogJson("confirmed", "Changed", nextCursor = "third")
                            .toJsonResponse()
                    "third" -> singleArtifactCatalogJson("last").toJsonResponse()
                    else -> MockResponse().setResponseCode(400)
                }
            }
            model.loadNext()
            val second = catalog.first { it.reading == null }
            assertEquals(first.copy(nextCursor = "third"), second.page)

            model.loadNext()
            val page = checkNotNull(catalog.first { it.reading == null }.page)
            assertEquals(listOf("confirmed", "last"), page.items.map { it.id })
            assertNull(page.nextCursor)
        }

    @Test
    fun failedAppendKeepsTheCursorAndDoesNotReportARefreshFailure() =
        withConfirmedCatalog(chat) { api, model, _ ->
            val attempts = AtomicInteger()
            api.onPath("/api/artifacts/catalog") {
                attempts.incrementAndGet()
                MockResponse().setResponseCode(503)
            }
            model.loadNext()
            val failed = model.observeCatalog(chat).first { it.reading == null }
            assertEquals(ArtifactCatalogFailure.More, failed.failedRead)
            assertEquals("confirmed", failed.page?.items?.single()?.id)
            assertEquals("second", failed.page?.nextCursor)
            assertNull(failed.refreshFailure)
            assertEquals(3, attempts.get())
        }

    private fun withConfirmedCatalog(
        query: ArtifactQuery,
        sessionFailure: (Exception) -> Unit = { throw it },
        block:
            suspend TestScope.(
                ArtifactsTestApi,
                ArtifactCatalogModel,
                MutableSharedFlow<ArtifactCatalogChanges>,
            ) -> Unit,
    ) {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        withArtifactCatalogModel(catalogChanges = changes, sessionFailure = sessionFailure) {
            api,
            model,
            _ ->
            api.onPath("/api/artifacts/catalog") {
                singleArtifactCatalogJson("confirmed", nextCursor = "second").toJsonResponse()
            }
            model.setActive(true, query)
            model.observeCatalog(query).first {
                it.page != null &&
                    it.reading == null &&
                    (query.chatThreadId == null || it.relatedChats.confirmed != null)
            }
            block(api, model, changes)
        }
    }
}
