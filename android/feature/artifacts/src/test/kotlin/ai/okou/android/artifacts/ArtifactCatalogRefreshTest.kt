package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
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
class ArtifactCatalogRefreshTest {
    private val chat = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
    private val change = ArtifactCatalogChange(artifactThreads = setOf(TEST_CHAT_PERSONAL))
    private val previewId = "10000000-1000-4000-8000-000000000010"

    @Test fun directChatPreviewRevalidatesWithoutACatalog() = checkPreview(null, direct = true)

    @Test fun allSearchPreviewRevalidatesWithoutACatalog() = checkPreview(null)

    @Test fun workspacePreviewRevalidatesItsOwnChat() = checkPreview(ArtifactQuery())

    @Test fun chatResourcesPreviewRevalidatesItsOwnChat() = checkPreview(chat)

    private fun checkPreview(query: ArtifactQuery?, direct: Boolean = false) {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        withArtifactCatalogModel(catalogChanges = changes) { api, model, _ ->
            val details = AtomicInteger()
            val grants = AtomicInteger()
            val catalogReads = AtomicInteger()
            api.onPath("/api/artifacts/catalog") {
                catalogReads.incrementAndGet()
                singleArtifactCatalogJson(previewId).toJsonResponse()
            }
            api.onPath("/api/artifacts/catalog/$previewId") {
                if (details.incrementAndGet() == 3) MockResponse().setResponseCode(403)
                else
                    websiteDetail(previewId, "Launch", "fixture", sourceChatId = TEST_CHAT_PERSONAL)
            }
            api.onPath("/api/host/sites/fixture/preview") {
                sitePreviewResponse("https://pv-${grants.incrementAndGet()}.okou.app/")
            }
            val catalog = model.observeCatalog(query ?: ArtifactQuery())
            model.setActive(true, query ?: ArtifactQuery(), showCatalog = query != null)
            if (query != null) catalog.first { it.page != null && it.reading == null }
            if (direct) {
                model.select(previewId, sourceChatId = TEST_CHAT_PERSONAL)
            } else {
                val item = ArtifactItem(previewId, "Launch", ArtifactKind.Website, null)
                val visit = checkNotNull(listOf(item).artifactVisit(previewId, query))
                model.showArtifactVisit(visit)
                model.previewStore.selectForVisit(visit, previewId, item)
            }
            val preview = model.observePreview(previewId)
            suspend fun awaitGrant(number: Int) {
                preview.first {
                    (it?.content as? ArtifactContent.HostedWeb)?.url?.host == "pv-$number.okou.app"
                }
            }
            awaitGrant(1)
            changes.emit(ArtifactCatalogChange(artifactThreads = setOf(TEST_CHAT_IN_PROJECT)))
            runCurrent()
            if (query != null) catalog.first { it.reading == null }
            changes.emit(change)
            awaitGrant(2)
            if (query != null) catalog.first { it.reading == null }
            changes.emit(ArtifactCatalogChange(resync = true))
            val denied = checkNotNull(preview.first { it?.problem == ArtifactProblem.Denied })
            assertAllNull(denied.content, denied.access, denied.info)
            assertEquals(3, details.get())
            assertEquals(2, grants.get())
            if (query == null) {
                assertEquals(0, catalogReads.get())
                assertNull(catalog.value.page)
            }
        }
    }

    @Test
    fun previewRetriesAbsorbEarlierInvalidationsWithoutStartingAnotherBurst() =
        checkPreviewRetries(invalidateLast = false)

    @Test
    fun previewChangesAfterTheLastDispatchTriggerOneFollowUp() =
        checkPreviewRetries(invalidateLast = true, recover = true)

    @Test
    fun failedPreviewKeepsItsLoadingClockWhileTheQueuedRefreshIsInFlight() =
        checkPreviewRetries(invalidateLast = true)

    private fun checkPreviewRetries(invalidateLast: Boolean, recover: Boolean = false) {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        val clock = TestTimeSource()
        withArtifactCatalogModel(catalogChanges = changes, snapshotClock = clock) { api, model, _ ->
            val attempts = AtomicInteger()
            val started = Channel<Int>(Channel.UNLIMITED)
            val first = CountDownLatch(1)
            val last = CountDownLatch(1)
            val followUp = CountDownLatch(1)
            api.onPath("/api/artifacts/catalog/$previewId") {
                val attempt = attempts.incrementAndGet()
                check(started.trySend(attempt).isSuccess)
                when (attempt) {
                    1 -> {
                        check(first.await(8, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(429).setHeader("Retry-After", "7")
                    }
                    2 -> MockResponse().setResponseCode(503)
                    3 -> {
                        check(last.await(8, TimeUnit.SECONDS))
                        if (recover) websiteDetail(previewId, "Old", "fixture")
                        else MockResponse().setResponseCode(503)
                    }
                    else -> {
                        check(followUp.await(8, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(403)
                    }
                }
            }
            api.onPath("/api/host/sites/fixture/preview") {
                sitePreviewResponse("https://pv-old.okou.app/")
            }
            releaseLatches(first, last, followUp) {
                val preview = model.observePreview(previewId)
                model.setActive(true, showCatalog = false)
                model.select(previewId)
                assertEquals(1, started.receive())
                val initial = checkNotNull(preview.value?.readStartedAt)
                clock += 1.seconds
                repeat(3) { changes.emit(change) }
                runCurrent()
                assertEquals(initial, preview.value?.readStartedAt)
                first.countDown()
                assertEquals(2, started.receive())
                assertEquals(7_000L, testScheduler.currentTime)
                assertEquals(3, started.receive())
                assertEquals(10_000L, testScheduler.currentTime)
                assertEquals(initial, preview.value?.readStartedAt)
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                if (invalidateLast) {
                    repeat(3) { changes.emit(ArtifactCatalogChange(resync = true)) }
                    runCurrent()
                }
                last.countDown()
                if (invalidateLast) {
                    assertEquals(4, started.receive())
                    val loading = checkNotNull(preview.value)
                    if (recover) {
                        assertTrue(loading.content is ArtifactContent.HostedWeb)
                    } else {
                        assertAllNull(loading.content, loading.problem)
                        assertEquals(initial, loading.readStartedAt)
                    }
                }
                followUp.countDown()
                val settled = checkNotNull(preview.first { it?.problem != null })
                val expected =
                    if (invalidateLast) ArtifactProblem.Denied else ArtifactProblem.Temporary
                assertEquals(expected, settled.problem)
                assertNull(settled.content)
                val expectedAttempts = if (invalidateLast) 4 else 3
                assertEquals(expectedAttempts, attempts.get())
                model.pause()
                changes.emit(change)
                runCurrent()
                assertEquals(expected, preview.value?.problem)
                assertEquals(expectedAttempts, attempts.get())
            }
        }
    }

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
                    .collect { if (it != null) failures.add(it) }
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
                if (attempt == 3) {
                    following.complete(Unit)
                    check(releaseFollowUp.await(8, TimeUnit.SECONDS))
                }
                if (recover && attempt == 3) singleArtifactCatalogJson("new").toJsonResponse()
                else MockResponse().setResponseCode(503)
            }
            releaseLatches(releaseFirst, releaseFollowUp) {
                changes.emit(change)
                started.await()
                repeat(3) { changes.emit(change) }
                runCurrent()
                releaseFirst.signalAndAwait { following.await() }
                assertTrue(api.cancelledRequests.tryReceive().isFailure)
                assertEquals(ArtifactCatalogRead.Refreshing, catalog.value.reading)
                assertEquals("confirmed", catalog.value.page?.items?.single()?.id)
                assertAllNull(catalog.value.failedRead, catalog.value.refreshFailure)
                assertTrue(failures.isEmpty())

                releaseFollowUp.countDown()
                val result = catalog.first { it.reading == null }
                assertEquals(3, attempts.get())
                if (recover) {
                    assertEquals("new", result.page?.items?.single()?.id)
                    assertNull(result.failedRead)
                    assertTrue(failures.isEmpty())
                } else {
                    assertEquals("confirmed", result.page?.items?.single()?.id)
                    assertEquals(ArtifactCatalogFailure.Refresh, result.failedRead)
                    assertEquals(listOf(checkNotNull(result.refreshFailure).order), failures)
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
                    singleArtifactCatalogJson("obsolete").toJsonResponse()
                } else singleArtifactCatalogJson("other").toJsonResponse()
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
                assertAllNull(previous.reading, previous.refreshFailure)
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
            assertAllNull(state.failedRead, state.refreshFailure)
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
        singleArtifactCatalogJson("confirmed")
            .replace(""""nextCursor":null""", """"nextCursor":"$cursor"""")
            .toJsonResponse()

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
