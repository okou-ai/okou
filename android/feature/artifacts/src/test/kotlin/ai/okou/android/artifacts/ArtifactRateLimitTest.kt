package ai.okou.android.artifacts

import ai.okou.android.*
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
class ArtifactRateLimitTest {
    private val resync = ArtifactCatalogChange(resync = true)
    private val artifactChange = ArtifactCatalogChange(artifactThreads = setOf(TEST_CHAT_PERSONAL))
    private val catalogPath = "/api/artifacts/catalog"
    private val id = "10000000-1000-4000-8000-000000000010"
    private val previewPath = "$catalogPath/$id"
    private val workflowPath = "/api/workflows"
    private val children = "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children"
    private val communications = "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/communications"

    @Test fun previewResyncRespectsTheRateLimit() = checkRead(previewPath, artifactChange)

    @Test fun firstPageResyncRespectsTheRateLimit() = checkRead(catalogPath, artifactChange)

    @Test
    fun workflowResyncRespectsTheRateLimit() =
        checkRead(workflowPath, ArtifactCatalogChange(workflowThreads = setOf(TEST_CHAT_PERSONAL)))

    @Test
    fun createdChatResyncStillRechecksCommunications() =
        checkRead(children, ArtifactCatalogChange(list = true), sibling = communications)

    @Test
    fun communicationResyncStillRechecksCreatedChats() =
        checkRead(communications, ArtifactCatalogChange(list = true), sibling = children)

    private class HeldResponse {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        fun hold() {
            started.complete(Unit)
            check(release.await(8, TimeUnit.SECONDS))
        }
    }

    @Test
    fun previewChangeBatchedWithResyncStillRevalidatesAccessAfterRateLimiting() {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        withArtifactCatalogModel(catalogChanges = changes) { api, model, _ ->
            val preview = model.observePreview(id)
            val last = HeldResponse()
            val attempts = AtomicInteger()
            api.onPath(previewPath) {
                val attempt = attempts.incrementAndGet()
                if (attempt == 3) last.hold()
                if (attempt > 3) MockResponse().setResponseCode(403) else rateLimited()
            }
            releaseLatches(last.release) {
                model.setActive(true, showCatalog = false)
                model.select(id, sourceChatId = TEST_CHAT_PERSONAL)
                last.started.await()
                changes.emit(artifactChange.copy(resync = true))
                changes.emit(resync)
                runCurrent()
                last.release.countDown()
                val settled = checkNotNull(preview.first { it?.problem != null })
                assertEquals(ArtifactProblem.Denied, settled.problem)
                assertAllNull(settled.content, settled.access, settled.info)
                assertEquals(4, attempts.get())
            }
        }
    }

    private fun rateLimited() = MockResponse().setResponseCode(429).setHeader("Retry-After", "9")

    private fun checkRead(path: String, trigger: ArtifactCatalogChange, sibling: String? = null) {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        val retryScheduled = CompletableDeferred<Unit>()
        var awaitingRetry = false
        withArtifactCatalogModel(
            catalogChanges = changes,
            authorized = {
                // The retry checks access before suspending for the server delay.
                if (awaitingRetry) retryScheduled.complete(Unit)
                true
            },
        ) { api, model, _ ->
            val query =
                if (path == previewPath || path == catalogPath) ArtifactQuery()
                else ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            val catalog = model.observeCatalog(query)
            val preview = model.observePreview(id)
            api.onPath(catalogPath) { singleArtifactCatalogJson(id).toJsonResponse() }
            api.onPath(previewPath) { websiteDetail(id, "Launch", "fixture", TEST_CHAT_PERSONAL) }
            api.onPath("/api/host/sites/fixture/preview") {
                sitePreviewResponse("https://pv-ok.okou.app/")
            }
            if (path == workflowPath) model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf("task"))
            model.setActive(true, query, showCatalog = path != previewPath)
            if (path == previewPath) {
                model.select(id, sourceChatId = TEST_CHAT_PERSONAL)
                preview.first { it?.content is ArtifactContent.HostedWeb }
            } else {
                catalog.first {
                    it.page != null &&
                        !it.relatedChats.checking &&
                        !it.workflows.checking &&
                        (sibling == null || it.relatedChats.confirmed != null) &&
                        (path != workflowPath || it.workflows.confirmed != null)
                }
            }
            val feedback =
                when (path) {
                    previewPath ->
                        preview.map { it?.problem?.takeIf { p -> p == ArtifactProblem.Temporary } }
                    catalogPath -> catalog.map { it.refreshFailure }
                    workflowPath -> catalog.map { it.workflows.refreshFailure }
                    else -> catalog.map { it.relatedChats.refreshFailure }
                }
            val failures = mutableListOf<Long>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                feedback.distinctUntilChanged().filterNotNull().collect { failures += currentTime }
            }

            suspend fun round(duringBackoff: Boolean = false, deny: Boolean = false) {
                val start = currentTime
                val times = CopyOnWriteArrayList<Long>()
                val held = HeldResponse()
                val releaseSibling = CountDownLatch(1)
                val siblingCalls = AtomicInteger()
                if (sibling != null) {
                    api.onPath(sibling) {
                        siblingCalls.incrementAndGet()
                        if (duringBackoff) check(releaseSibling.await(8, TimeUnit.SECONDS))
                        """{"items":[]}""".toJsonResponse()
                    }
                }
                api.onPath(path) {
                    times += testScheduler.currentTime
                    if (times.size == (if (duringBackoff) 1 else 3)) held.hold()
                    if (deny && times.size == 3) MockResponse().setResponseCode(403)
                    else rateLimited()
                }
                releaseLatches(held.release, releaseSibling) {
                    changes.emit(trigger)
                    held.started.await()
                    runCurrent()
                    if (duringBackoff) {
                        // Hold the sibling so only this response can reach the retry check.
                        awaitingRetry = true
                        held.release.countDown()
                        retryScheduled.await()
                        awaitingRetry = false
                        advanceTimeBy(1_000L)
                    }
                    changes.emit(resync)
                    runCurrent()
                    held.release.countDown()
                    releaseSibling.countDown()
                    if (path == previewPath) preview.first { it?.problem != null }
                    else
                        catalog.first {
                            it.reading == null &&
                                !it.relatedChats.checking &&
                                !it.workflows.checking
                        }
                    assertEquals(listOf(start, start + 9_000L, start + 18_000L), times)
                    assertEquals(start + 18_000L, currentTime)
                    if (sibling != null && !deny) assertEquals(2, siblingCalls.get())
                }
            }

            round()
            assertEquals(listOf(18_000L), failures)
            when (path) {
                previewPath -> assertTrue(preview.value?.content is ArtifactContent.HostedWeb)
                catalogPath -> assertEquals(id, catalog.value.page?.items?.single()?.id)
                workflowPath -> assertNotNull(catalog.value.workflows.confirmed)
                else -> assertNotNull(catalog.value.relatedChats.confirmed)
            }

            advanceTimeBy(1_000L)
            round(duringBackoff = true)
            assertEquals(listOf(18_000L, 37_000L), failures)

            round(deny = true)
            assertEquals(listOf(18_000L, 37_000L), failures)
            val state = catalog.value
            when (path) {
                previewPath -> {
                    assertEquals(ArtifactProblem.Denied, preview.value?.problem)
                    assertAllNull(
                        preview.value?.content,
                        preview.value?.access,
                        preview.value?.info,
                    )
                }
                catalogPath -> {
                    assertEquals(ArtifactCatalogFailure.Denied, state.failedRead)
                    assertNull(state.page)
                }
                workflowPath -> {
                    assertTrue(state.workflows.denied)
                    assertNull(state.workflows.confirmed)
                }
                else -> {
                    assertEquals(RelatedChatReadFailure.AccessLost, state.relatedChats.failure)
                    assertNull(state.relatedChats.confirmed)
                }
            }
        }
    }
}
