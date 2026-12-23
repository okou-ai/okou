package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.releaseLatches
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun workspaceRecoveryAfterRetriesIsSilent() = checkRefresh(ArtifactQuery(), recover = true)

    @Test fun chatRecoveryAfterRetriesIsSilent() = checkRefresh(chat, recover = true)

    @Test fun workspaceReportsOnlyTheFinalFailure() = checkRefresh(ArtifactQuery(), recover = false)

    @Test fun chatReportsOnlyTheFinalFailure() = checkRefresh(chat, recover = false)

    private fun checkRefresh(query: ArtifactQuery, recover: Boolean) =
        withConfirmedCatalog(query) { api, model, changes ->
            val catalog = model.observeCatalog(query)
            val failures = mutableListOf<Long>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                catalog
                    .map { it.refreshFailure?.order }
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
            api.onPath("/api/artifacts/catalog") {
                val attempt = attempts.incrementAndGet()
                if (attempt == 1) {
                    started.complete(Unit)
                    check(releaseFirst.await(8, TimeUnit.SECONDS))
                }
                if (attempt == 4) {
                    following.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                if (recover && attempt == 4) artifactJsonResponse(singleArtifactCatalogJson("new"))
                else MockResponse().setResponseCode(503)
            }
            releaseLatches(releaseFirst, releaseFollowUp) {
                changes.emit(change)
                started.await()
                repeat(3) { changes.emit(change) }
                runCurrent()
                releaseFirst.countDown()
                following.await()
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                assertEquals(ArtifactCatalogRead.Refreshing, catalog.value.reading)
                assertEquals("confirmed", catalog.value.page?.items?.single()?.id)
                assertNull(catalog.value.failedRead)
                assertNull(catalog.value.refreshFailure)
                assertTrue(failures.isEmpty())

                releaseFollowUp.countDown()
                val result = catalog.first { it.reading == null }
                if (recover) {
                    assertEquals("new", result.page?.items?.single()?.id)
                    assertNull(result.failedRead)
                    assertTrue(failures.isEmpty())
                    assertEquals(4, attempts.get())
                } else {
                    assertEquals("confirmed", result.page?.items?.single()?.id)
                    assertEquals(ArtifactCatalogFailure.Refresh, result.failedRead)
                    assertEquals(listOf(checkNotNull(result.refreshFailure).order), failures)
                    assertEquals(6, attempts.get())
                }
            }
        }

    @Test
    fun switchingChatsCancelsTheOldReadAndDropsItsPendingRefresh() =
        retireChatRead(ArtifactQuery(chatThreadId = TEST_CHAT_IN_PROJECT))

    @Test fun leavingResourcesCancelsTheReadAndDropsItsPendingRefresh() = retireChatRead(null)

    private fun retireChatRead(next: ArtifactQuery?) =
        withConfirmedCatalog(chat) { api, model, changes ->
            val requests = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            api.onPath("/api/artifacts/catalog") { request ->
                if (request.requestUrl?.queryParameter("chatThreadId") == TEST_CHAT_PERSONAL) {
                    requests.incrementAndGet()
                    started.complete(Unit)
                    check(release.await(8, TimeUnit.SECONDS))
                    artifactJsonResponse(singleArtifactCatalogJson("obsolete"))
                } else artifactJsonResponse(singleArtifactCatalogJson("other"))
            }
            releaseLatches(release) {
                changes.emit(change)
                started.await()
                changes.emit(change)
                runCurrent()
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                if (next == null) model.setActive(false) else model.query(next, debounce = false)
                api.cancelledRequests.receive()
                release.countDown()
                if (next != null) {
                    val current = model.observeCatalog(next).first { it.reading == null }
                    assertEquals("other", current.page?.items?.single()?.id)
                    assertNull(current.refreshFailure)
                }
                runCurrent()
                val previous = model.observeCatalog(chat).value
                assertEquals("confirmed", previous.page?.items?.single()?.id)
                assertNull(previous.reading)
                assertNull(previous.refreshFailure)
                assertEquals(1, requests.get())
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
            }
        }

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
                assertNull(denied.page)
                assertNull(denied.refreshFailure)
                assertNull(catalog.value.reading)
                assertEquals(1, requests.get())
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                if (status == 401) {
                    assertEquals(401, (sessionFailures.single() as ApiFailure.Http).status)
                } else assertTrue(sessionFailures.isEmpty())
            }
        }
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

    @Test
    fun queuedRefreshKeepsTheFailedChatPageWhenItsCursorIsUnchanged() =
        refreshAfterFailedAppend(chat, firstPage("second")) { state ->
            assertEquals("second", state.page?.nextCursor)
            assertEquals(ArtifactCatalogFailure.More, state.failedRead)
            assertNull(state.refreshFailure)
        }

    @Test
    fun aNewWorkspaceCursorRetiresTheFailedPage() =
        refreshAfterFailedAppend(ArtifactQuery(), firstPage("changed")) { state ->
            assertEquals("changed", state.page?.nextCursor)
            assertNull(state.failedRead)
            assertNull(state.refreshFailure)
        }

    @Test
    fun workspaceRefreshFailureIsReportedSeparatelyFromTheFailedPage() =
        refreshAfterFailedAppend(ArtifactQuery(), MockResponse().setResponseCode(400)) { state ->
            assertEquals("second", state.page?.nextCursor)
            assertEquals(ArtifactCatalogFailure.More, state.failedRead)
            assertNotNull(state.refreshFailure)
        }

    private fun refreshAfterFailedAppend(
        query: ArtifactQuery,
        response: MockResponse,
        verify: (ArtifactCatalogState) -> Unit,
    ) =
        withConfirmedCatalog(query) { api, model, changes ->
            val catalog = model.observeCatalog(query)
            val requests = Channel<String>(Channel.UNLIMITED)
            val releaseAppend = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            api.onPath("/api/artifacts/catalog") { request ->
                val cursor = request.requestUrl?.queryParameter("cursor")
                check(requests.trySend(cursor ?: "first").isSuccess)
                if (cursor == null) {
                    check(releaseRefresh.await(8, TimeUnit.SECONDS))
                    response
                } else {
                    check(releaseAppend.await(8, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(503)
                }
            }
            releaseLatches(releaseAppend, releaseRefresh) {
                model.loadNext()
                assertEquals("second", requests.receive())
                changes.emit(change)
                runCurrent()
                releaseAppend.countDown()
                repeat(2) { assertEquals("second", requests.receive()) }
                assertEquals("first", requests.receive())
                assertEquals(ArtifactCatalogRead.Refreshing, catalog.value.reading)
                assertEquals(ArtifactCatalogFailure.More, catalog.value.failedRead)
                assertNull(catalog.value.refreshFailure)

                releaseRefresh.countDown()
                val result = catalog.first { it.reading == null }
                assertEquals("confirmed", result.page?.items?.single()?.id)
                verify(result)
                assertTrue(requests.tryReceive().isFailure)
            }
        }

    private fun firstPage(cursor: String) =
        artifactJsonResponse(
            singleArtifactCatalogJson("confirmed")
                .replace(""""nextCursor":null""", """"nextCursor":"$cursor""""),
        )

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
            api.onPath("/api/artifacts/catalog") { firstPage("second") }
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
