package ai.okou.android.artifacts

import ai.okou.android.chat.ChatAttachmentReference
import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import coil3.asImage
import coil3.imageLoader
import coil3.memory.MemoryCache
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactCatalogKeyedObservationTest {
    private class CollectorScope(private val scope: TestScope, private val jobs: MutableList<Job>) {
        fun <T> collect(flow: StateFlow<T>): List<T> {
            val values = mutableListOf<T>()
            jobs +=
                scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                    flow.collect { values += it }
                }
            return values
        }
    }

    private suspend fun TestScope.withCollectors(block: suspend CollectorScope.() -> Unit) {
        val jobs = mutableListOf<Job>()
        try {
            CollectorScope(this, jobs).block()
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private fun withKeyedCatalog(
        unavailable: Flow<Set<String>> = emptyFlow(),
        catalogChanges: Flow<ArtifactCatalogChanges> = emptyFlow(),
        snapshotClock: TimeSource? = null,
        routes: (ArtifactsTestApi.(HttpUrl, String) -> MockResponse?)? = null,
        block: suspend TestScope.(ArtifactsTestApi, ArtifactCatalogModel, ViewModelStore) -> Unit,
    ) =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ArtifactsTestApi().use { api ->
                    if (routes != null) {
                        api.commandResponse = { request ->
                            val url = checkNotNull(request.requestUrl)
                            api.routes(url, url.encodedPath)
                        }
                    }
                    val model =
                        if (snapshotClock != null) {
                            ArtifactCatalogModel(
                                api.artifacts,
                                catalogChanges = catalogChanges,
                                unavailableThreads = unavailable,
                                snapshotClock = snapshotClock,
                            ) {
                                throw AssertionError("Unexpected session failure", it)
                            }
                        } else {
                            ArtifactCatalogModel(
                                api.artifacts,
                                catalogChanges = catalogChanges,
                                unavailableThreads = unavailable,
                            ) {
                                throw AssertionError("Unexpected session failure", it)
                            }
                        }
                    owners.put("catalog", model)
                    block(api, model, owners)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    private suspend fun ArtifactCatalogModel.awaitCatalog(
        query: ArtifactQuery,
        clearFailure: Boolean = false,
    ): ArtifactCatalogState =
        observeCatalog(query).first {
            it.page != null && it.reading == null && (!clearFailure || it.failedRead == null)
        }

    private suspend fun ArtifactCatalogModel.switchCatalog(
        query: ArtifactQuery,
        clearFailure: Boolean = false,
    ): ArtifactCatalogState {
        query(query, debounce = false)
        return awaitCatalog(query, clearFailure)
    }

    private suspend fun ArtifactCatalogModel.awaitText(
        id: String,
        clearProblem: Boolean = false,
    ): ArtifactPreviewState? =
        observePreview(id).first {
            it?.content is ArtifactContent.Text && (!clearProblem || it.problem == null)
        }

    private suspend fun ArtifactCatalogModel.selectText(
        id: String,
        sourceChatId: String? = null,
        clearProblem: Boolean = false,
    ): ArtifactPreviewState? {
        if (sourceChatId != null) select(id, sourceChatId = sourceChatId) else select(id)
        return awaitText(id, clearProblem)
    }

    private fun ArtifactCatalogModel.previewProblem(id: String): ArtifactProblem? =
        observePreview(id).value?.problem

    private fun ArtifactsTestApi.fileDetailResponse(
        id: String,
        title: String = "File $id",
        sourceChatId: String? = null,
        bytePath: String = "/artifact-bytes/$id.md",
        filename: String = "$id.md",
        contentType: String = "text/markdown",
    ): MockResponse =
        artifactJsonResponse(
            fileDetail(
                id = id,
                title = title,
                sourceChatId = sourceChatId,
                fileUrl = server.url(bytePath).toString(),
                filename = filename,
                contentType = contentType,
            ),
        )

    private fun ArtifactsTestApi.fileUrlResponse(path: String): MockResponse {
        val download = server.url(path).toString()
        return artifactJsonResponse(
            """{"url":"$download","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$download","publicUrl":null,"previewImageUrl":null}""",
        )
    }

    @Test
    fun concurrentObserversRetainInactiveResourcesAndDoNotMutateLruOrder() {
        val catalogRequests = CopyOnWriteArrayList<String>()
        val detailRequests = CopyOnWriteArrayList<String>()
        withKeyedCatalog(
            routes = { url, path ->
                when {
                    path == "/api/artifacts/catalog" -> {
                        val threadId = url.queryParameter("chatThreadId") ?: "workspace"
                        catalogRequests += threadId
                        artifactJsonResponse(singleCatalog("art-$threadId"))
                    }
                    path.startsWith("/api/artifacts/catalog/") -> {
                        val id = path.removePrefix("/api/artifacts/catalog/")
                        detailRequests += id
                        fileDetailResponse(
                            id,
                            title = "Doc $id",
                            sourceChatId = TEST_CHAT_PERSONAL,
                            bytePath = "/artifact-bytes/$id",
                        )
                    }
                    path.startsWith("/artifact-bytes/") ->
                        MockResponse().setBody("Body for ${path.removePrefix("/artifact-bytes/")}")
                    path.endsWith("/relations/children") -> artifactJsonResponse("""{"items":[]}""")
                    path.endsWith("/relations/communications") ->
                        artifactJsonResponse(
                            """{"items":[{"threadId":"$TEST_CHAT_IN_PROJECT","title":"Related to $path","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                        )
                    else -> null
                }
            },
        ) { _, model, _ ->
            // 1. Load 8 chat catalogs (fills the 8-entry LRU), then passively observe
            // chat 1 without mutating LRU order, then load chat 9 so chat 1 is evicted.
            val threadIds =
                (1..9).map { "10000000-1000-4000-8000-" + it.toString().padStart(12, '0') }
            val queries = threadIds.map { ArtifactQuery(chatThreadId = it) }
            model.setActive(true, queries.first())
            model.awaitCatalog(queries.first())
            for (index in 1..7) model.switchCatalog(queries[index])

            val requestsBeforePassiveCatalog = catalogRequests.size
            assertEquals(
                listOf("art-${threadIds.first()}"),
                model.observeCatalog(queries[0]).value.page?.items?.map { it.id },
            )
            withCollectors {
                collect(model.observeCatalog(queries[0]))
                runCurrent()
            }
            assertEquals(requestsBeforePassiveCatalog, catalogRequests.size)

            model.switchCatalog(queries[8])
            assertNull(model.observeCatalog(queries[0]).value.catalog)
            assertNotNull(model.observeCatalog(queries[1]).value.catalog)

            // 2. Load 3 document previews (fills the 3-document LRU), passively observe
            // doc-1 without refreshing LRU order, then load doc-4 so doc-1 is evicted.
            for (id in listOf("doc-1", "doc-2", "doc-3")) model.selectText(id)
            val requestsBeforePassivePreview = detailRequests.size
            assertNotNull(model.observePreview("doc-1").value?.content)
            withCollectors {
                collect(model.observePreview("doc-1"))
                runCurrent()
            }
            assertEquals(requestsBeforePassivePreview, detailRequests.size)

            model.selectText("doc-4")
            assertNull(model.observePreview("doc-1").value)
            assertNotNull(model.observePreview("doc-2").value?.content)
            assertNotNull(model.observePreview("doc-3").value?.content)
            assertNotNull(model.observePreview("doc-4").value?.content)

            // 3. Concurrent active + inactive catalog observers keep confirmed artifacts,
            // related chats, and workflows for inactive Chat A while Chat B is active.
            val queryA = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            val queryB = ArtifactQuery(chatThreadId = TEST_CHAT_IN_PROJECT)
            model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf("referenced-workflow"))
            model.query(queryA, debounce = false)
            model.observeCatalog(queryA).first {
                it.page != null &&
                    it.reading == null &&
                    it.relatedChats.confirmed != null &&
                    !it.relatedChats.checking &&
                    it.workflows.confirmed != null &&
                    !it.workflows.checking
            }

            withCollectors {
                val observedA = collect(model.observeCatalog(queryA))
                val requestsBeforeSwitch = catalogRequests.size
                model.switchCatalog(queryB)
                runCurrent()

                val inactiveA = observedA.last()
                assertEquals(queryA, inactiveA.query)
                assertEquals(
                    listOf("art-$TEST_CHAT_PERSONAL"),
                    inactiveA.page?.items?.map { it.id },
                )
                assertNotNull(inactiveA.relatedChats.confirmed)
                assertNotNull(inactiveA.workflows.confirmed)
                assertNull(inactiveA.reading)
                assertEquals(requestsBeforeSwitch + 1, catalogRequests.size)

                // Clearing workflow references for inactive Chat A drops cached workflows.
                model.relatedWorkflowIds(TEST_CHAT_PERSONAL, emptySet())
                runCurrent()
                assertNull(observedA.last().workflows.confirmed)
                assertNull(model.observeCatalog(queryA).value.workflows.confirmed)
            }
            model.setActive(false)
        }
    }

    @Test
    fun inactiveChatRevocationEvictsAffectedCatalogAndPreviewsWhileRetainingOtherChats() {
        val loadingStarted = CountDownLatch(1)
        val releaseLoading = CountDownLatch(1)
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { url, path ->
                when {
                    path == "/api/artifacts/catalog" ->
                        artifactJsonResponse(
                            singleCatalog(
                                "art-${checkNotNull(url.queryParameter("chatThreadId"))}",
                            ),
                        )
                    path == "/api/artifacts/catalog/art-a" ->
                        fileDetailResponse(
                            "art-a",
                            "Chat A note",
                            TEST_CHAT_PERSONAL,
                            "/artifact-bytes/art-a",
                        )
                    path == "/api/artifacts/catalog/art-unknown" ->
                        fileDetailResponse(
                            "art-unknown",
                            "Unknown source note",
                            null,
                            "/artifact-bytes/art-unknown",
                        )
                    path == "/api/artifacts/catalog/art-b" ->
                        fileDetailResponse(
                            "art-b",
                            "Chat B note",
                            TEST_CHAT_IN_PROJECT,
                            "/artifact-bytes/art-b",
                        )
                    path == "/api/artifacts/catalog/art-b-unknown" ->
                        fileDetailResponse(
                            "art-b-unknown",
                            "Chat B unknown source note",
                            null,
                            "/artifact-bytes/art-b-unknown",
                        )
                    path == "/api/artifacts/catalog/art-b-loading" -> {
                        loadingStarted.countDown()
                        check(releaseLoading.await(8, TimeUnit.SECONDS))
                        fileDetailResponse(
                            "art-b-loading",
                            "Chat B loading note",
                            TEST_CHAT_IN_PROJECT,
                            "/artifact-bytes/art-b-loading",
                        )
                    }
                    path.startsWith("/artifact-bytes/") ->
                        MockResponse().setBody("Body ${path.removePrefix("/artifact-bytes/")}")
                    path.endsWith("/relations/children") ||
                        path.endsWith("/relations/communications") ->
                        artifactJsonResponse("""{"items":[]}""")
                    else -> null
                }
            },
        ) { _, model, _ ->
            try {
                val queryA = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
                val queryB = ArtifactQuery(chatThreadId = TEST_CHAT_IN_PROJECT)

                // Populate Chat A catalog, art-a, and unknown-source preview, then switch to
                // Chat B and art-b.
                model.setActive(true, queryA)
                model.awaitCatalog(queryA)
                model.selectText("art-a", sourceChatId = TEST_CHAT_PERSONAL)
                model.selectText("art-unknown")

                model.switchCatalog(queryB)
                model.selectText("art-b", sourceChatId = TEST_CHAT_IN_PROJECT)

                withCollectors {
                    val catalogA = collect(model.observeCatalog(queryA))
                    val catalogB = collect(model.observeCatalog(queryB))
                    val previewA = collect(model.observePreview("art-a"))
                    val previewUnknown = collect(model.observePreview("art-unknown"))
                    val previewB = collect(model.observePreview("art-b"))
                    val previewUnloaded = collect(model.observePreview("unloaded-other"))

                    // Revoke inactive Chat A while Chat B catalog & preview are active.
                    unavailable.value = setOf(TEST_CHAT_PERSONAL)
                    runCurrent()

                    assertEquals(ArtifactCatalogFailure.ChatUnavailable, catalogA.last().failedRead)
                    assertNull(catalogA.last().catalog)
                    assertNull(catalogA.last().relatedChats.confirmed)
                    assertNull(catalogA.last().workflows.confirmed)

                    assertNull(previewA.last())
                    assertNull(previewUnknown.last())
                    assertNull(previewUnloaded.last())

                    // Chat B catalog and confirmed Chat B preview remain completely intact.
                    assertNull(catalogB.last().failedRead)
                    assertEquals(
                        listOf("art-$TEST_CHAT_IN_PROJECT"),
                        catalogB.last().page?.items?.map { it.id },
                    )
                    assertNull(previewB.last()?.problem)
                    assertEquals(
                        "Body art-b",
                        (previewB.last()?.content as? ArtifactContent.Text)?.text,
                    )

                    // An active loading preview in Chat B (info == null) must NOT be killed
                    // when an unrelated Chat C becomes unavailable.
                    model.select("art-b-loading", sourceChatId = TEST_CHAT_IN_PROJECT)
                    runCurrent()
                    check(loadingStarted.await(8, TimeUnit.SECONDS))
                    unavailable.value = setOf(TEST_CHAT_PERSONAL, "chat-c")
                    runCurrent()
                    assertNull(model.previewProblem("art-b-loading"))
                    releaseLoading.countDown()
                    val loaded = model.awaitText("art-b-loading")
                    assertEquals(
                        "Body art-b-loading",
                        (loaded?.content as? ArtifactContent.Text)?.text,
                    )

                    // An active loaded preview in Chat B with unknown sourceChatId must stay
                    // cached in `previews` when an unrelated chat becomes unavailable.
                    model.selectText("art-b-unknown", sourceChatId = TEST_CHAT_IN_PROJECT)
                    unavailable.value = setOf(TEST_CHAT_PERSONAL, "chat-c", "chat-d")
                    runCurrent()
                    assertNull(model.previewProblem("art-b-unknown"))
                    model.select("art-b", sourceChatId = TEST_CHAT_IN_PROJECT)
                    assertEquals(
                        "Body art-b-unknown",
                        (model.observePreview("art-b-unknown").value?.content
                                as? ArtifactContent.Text)
                            ?.text,
                    )

                    // Recovery removes Chat A from unavailableThreads and allows reopening.
                    unavailable.value = emptySet()
                    runCurrent()
                    assertNull(catalogA.last().failedRead)
                    val reopened = model.switchCatalog(queryA)
                    assertEquals(
                        listOf("art-$TEST_CHAT_PERSONAL"),
                        reopened.page?.items?.map { it.id },
                    )

                    // Active Chat A catalog also automatically reloads when recovering from
                    // ChatUnavailable while visible in foreground.
                    unavailable.value = setOf(TEST_CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(ArtifactCatalogFailure.ChatUnavailable, catalogA.last().failedRead)
                    unavailable.value = emptySet()
                    val reloadedActive = model.awaitCatalog(queryA)
                    assertEquals(
                        listOf("art-$TEST_CHAT_PERSONAL"),
                        reloadedActive.page?.items?.map { it.id },
                    )
                }
                model.setActive(false)
            } finally {
                releaseLoading.countDown()
            }
        }
    }

    @Test
    fun workspaceDenialNotifiesAllMountedAndResubscribedObserversAndClearResets() {
        withKeyedCatalog(
            routes = { url, path ->
                when {
                    path == "/api/artifacts/catalog" ->
                        artifactJsonResponse(
                            singleCatalog("art-${url.queryParameter("kind") ?: "all"}"),
                        )
                    path.startsWith("/api/artifacts/catalog/") -> {
                        val id = path.removePrefix("/api/artifacts/catalog/")
                        fileDetailResponse(
                            id,
                            title = "Title $id",
                            bytePath = "/artifact-bytes/$id",
                        )
                    }
                    path.startsWith("/artifact-bytes/") -> MockResponse().setBody("content")
                    else -> null
                }
            },
        ) { _, model, owners ->
            val all = ArtifactQuery(ArtifactFilter.All)
            val files = ArtifactQuery(ArtifactFilter.Files)
            val images = ArtifactQuery(ArtifactFilter.Images)
            model.setActive(true, all)
            model.awaitCatalog(all)
            model.selectText("art-all")
            model.switchCatalog(files)
            model.selectText("art-file")

            withCollectors {
                val allCatalog = collect(model.observeCatalog(all))
                val filesCatalog = collect(model.observeCatalog(files))
                val allPreview = collect(model.observePreview("art-all"))
                val filePreview = collect(model.observePreview("art-file"))

                model.evictDeniedCatalogs()
                runCurrent()

                assertEquals(ArtifactCatalogFailure.Denied, allCatalog.last().failedRead)
                assertNull(allCatalog.last().catalog)
                assertEquals(ArtifactCatalogFailure.Denied, filesCatalog.last().failedRead)
                assertNull(filesCatalog.last().catalog)
                assertEquals(ArtifactProblem.Denied, allPreview.last()?.problem)
                assertNull(allPreview.last()?.content)
                assertEquals(ArtifactProblem.Denied, filePreview.last()?.problem)
                assertNull(filePreview.last()?.content)

                // Unmounted queries subscribed after denial also observe Denied immediately.
                assertEquals(
                    ArtifactCatalogFailure.Denied,
                    model.observeCatalog(images).value.failedRead,
                )
                assertEquals(ArtifactProblem.Denied, model.previewProblem("unmounted-art"))

                // A preview loaded after workspace denial is not poisoned back to Denied
                // once it leaves the active preview slot.
                model.selectText("art-after-denial")
                model.selectText("art-after-denial-2")
                assertNotNull(model.observePreview("art-after-denial").value?.content)
                assertNull(model.previewProblem("art-after-denial"))

                // Clearing the ViewModel resets mounted observers AND clears cached/denied
                // state for subsequent unmounted reads.
                owners.clear()
                runCurrent()
                assertNull(allCatalog.last().failedRead)
                assertNull(allCatalog.last().catalog)
                assertNull(allPreview.last())
                assertNull(filePreview.last())
                assertNull(model.observeCatalog(images).value.failedRead)
                assertNull(model.observeCatalog(all).value.catalog)
                assertNull(model.observePreview("unmounted-art").value)
                assertNull(model.observePreview("art-after-denial").value)
                assertNull(model.observePreview("art-after-denial-2").value)
                assertNull(model.saveResult.value)
            }
        }
    }

    @Test
    fun catalogObserverIgnoresPreviewAndSaveMutations() {
        val checklistId = "art-checklist"
        val summaryId = "art-summary"
        val checklistBody = "# Release checklist\n- Verify tests\n"
        val checklistRef = "checklist1.md"
        withKeyedCatalog(
            routes = { _, path ->
                val checklistBytesUrl = server.url("/artifact-bytes/$checklistId").toString()
                when (path) {
                    "/api/artifacts/catalog" -> artifactJsonResponse(singleCatalog(checklistId))
                    "/api/artifacts/catalog/$checklistId" ->
                        artifactJsonResponse(
                            fileDetail(
                                id = checklistId,
                                title = "Release checklist",
                                sourceChatId = null,
                                fileUrl = "/artifacts/$checklistRef",
                                filename = "checklist.md",
                                contentType = "text/markdown",
                            ),
                        )
                    "/api/artifact-references/$checklistRef" ->
                        artifactJsonResponse(
                            """{"artifactId":"$checklistId","url":"$checklistBytesUrl","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$checklistBytesUrl","downloadAllowed":true,"filename":"checklist.md","contentType":"text/markdown","target":{"kind":"file","id":"$checklistId"}}""",
                        )
                    "/api/artifact-references/$checklistRef/download" ->
                        artifactJsonResponse(
                            """{"kind":"file","filename":"checklist.md","contentType":"text/markdown","url":"$checklistBytesUrl"}""",
                        )
                    "/api/artifacts/catalog/$summaryId" ->
                        fileDetailResponse(
                            summaryId,
                            "Summary",
                            null,
                            "/artifact-bytes/$summaryId",
                        )
                    "/artifact-bytes/$checklistId" -> MockResponse().setBody(checklistBody)
                    "/artifact-bytes/$summaryId" -> MockResponse().setBody("Summary body")
                    else -> null
                }
            },
        ) { _, model, _ ->
            val all = ArtifactQuery(ArtifactFilter.All)
            model.setActive(true, all)
            model.awaitCatalog(all)

            withCollectors {
                val emissions = collect(model.observeCatalog(all))
                runCurrent()
                val baseline = emissions.size

                val saved = ByteArrayOutputStream()
                model.selectText(checklistId)
                model.save(checklistId) { saved }
                model.saveResult.first { it == (checklistId to ArtifactSaveResult.Saved) }
                assertEquals(checklistBody, saved.toString(Charsets.UTF_8.name()))
                model.selectText(summaryId)
                runCurrent()

                assertEquals(baseline, emissions.size)
            }
            model.setActive(false)
        }
    }

    @Test
    fun reselectingSamePreviewInAnotherChatUpdatesSourceContextAndReloadsAfterEviction() {
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { _, path ->
                when (path) {
                    "/api/artifacts/catalog/art-shared" ->
                        fileDetailResponse(
                            "art-shared",
                            "Shared note",
                            null,
                            "/artifact-bytes/art-shared",
                        )
                    "/artifact-bytes/art-shared" -> MockResponse().setBody("Shared body")
                    else -> null
                }
            },
        ) { _, model, _ ->
            model.setActive(true, showCatalog = false)
            model.selectText("art-shared", sourceChatId = TEST_CHAT_PERSONAL)

            // Re-open the same preview ID from Chat B without an intermediate select(null).
            model.select("art-shared", sourceChatId = TEST_CHAT_IN_PROJECT)
            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()
            assertNull(model.previewProblem("art-shared"))
            assertNotNull(model.observePreview("art-shared").value?.content)

            // Evicting Chat B now evicts Chat B's active preview.
            unavailable.value = setOf(TEST_CHAT_PERSONAL, TEST_CHAT_IN_PROJECT)
            runCurrent()
            assertEquals(ArtifactProblem.Missing, model.previewProblem("art-shared"))
            assertNull(model.observePreview("art-shared").value?.content)

            // Re-selecting the same preview ID from a healthy chat reloads it.
            val reloaded = model.selectText("art-shared", sourceChatId = "chat-c")
            assertNull(reloaded?.problem)
            model.setActive(false)
        }
    }

    @Test
    fun evictedChatSequenceBlocksNeighborReadsAndPreservesMissingAcrossResubscription() {
        val detailRequests = CopyOnWriteArrayList<String>()
        val catalogRequests = CopyOnWriteArrayList<String>()
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { url, path ->
                when {
                    path == "/api/artifacts/catalog" -> {
                        catalogRequests += url.queryParameter("cursor").orEmpty()
                        artifactJsonResponse(singleCatalog("seq-3"))
                    }
                    path == "/api/artifacts/catalog/art-fail" -> MockResponse().setResponseCode(400)
                    path.startsWith("/api/artifacts/catalog/") -> {
                        val id = path.removePrefix("/api/artifacts/catalog/")
                        detailRequests += id
                        fileDetailResponse(
                            id,
                            title = "Doc $id",
                            sourceChatId =
                                if (id == "art-b") TEST_CHAT_IN_PROJECT else TEST_CHAT_PERSONAL,
                            bytePath = "/artifact-bytes/$id",
                        )
                    }
                    path.startsWith("/artifact-bytes/") -> MockResponse().setBody("content")
                    else -> null
                }
            },
        ) { _, model, _ ->
            // 1. Sequence preview with catalogVisible = false: evicting Chat A prevents
            // prepareNeighbors, loadPreviewEdge, and readPreview from refetching or
            // overwriting Missing.
            val firstItem = ArtifactItem("seq-1", "Seq 1", ArtifactKind.File, null)
            val secondItem = ArtifactItem("seq-2", "Seq 2", ArtifactKind.File, null)
            val visit =
                ArtifactPreviewVisit(
                    threadId = TEST_CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry("seq-1", "Seq 1", item = firstItem),
                            ArtifactPreviewEntry("seq-2", "Seq 2", item = secondItem),
                        ),
                    start = 0,
                    query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL),
                    cursor = "page-2",
                )
            model.setActive(true, showCatalog = false)
            model.showArtifactVisit(visit)
            model.select("seq-1", firstItem, sourceChatId = TEST_CHAT_PERSONAL)
            model.awaitText("seq-1")
            model.previewStore.prepareNeighbors(visit, 0, ready = true)
            model.awaitText("seq-2")

            withCollectors {
                val seq2States = collect(model.observePreview("seq-2"))
                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                assertEquals(ArtifactProblem.Missing, model.previewProblem("seq-1"))
                assertNull(seq2States.last())

                val detailsBefore = detailRequests.size
                val catalogsBefore = catalogRequests.size
                model.previewStore.prepareNeighbors(visit, 0, ready = true)
                model.previewStore.loadPreviewEdge(visit)
                model.select("seq-2", secondItem, sourceChatId = TEST_CHAT_PERSONAL)
                runCurrent()

                assertEquals(detailsBefore, detailRequests.size)
                assertEquals(catalogsBefore, catalogRequests.size)
                assertEquals(ArtifactProblem.Missing, seq2States.last()?.problem)
            }

            // 2. Inactive cached preview is evicted to null by chat loss and fails closed
            // on re-selection while unavailable; an active preview with a non-revoked error
            // transitions to fail-closed Missing with item cleared.
            unavailable.value = emptySet()
            runCurrent()
            model.showArtifactVisit(null)
            model.selectText("art-unsub", sourceChatId = TEST_CHAT_PERSONAL)
            model.select(
                "art-fail",
                ArtifactItem("art-fail", "Fail", ArtifactKind.File, null),
                sourceChatId = TEST_CHAT_PERSONAL,
            )
            model.observePreview("art-fail").first { it?.problem == ArtifactProblem.Unavailable }

            withCollectors {
                val failedStates = collect(model.observePreview("art-fail"))
                runCurrent()
                assertEquals(ArtifactProblem.Unavailable, failedStates.last()?.problem)

                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()

                assertNull(model.observePreview("art-unsub").value)
                assertEquals(ArtifactProblem.Missing, failedStates.last()?.problem)
                assertNull(failedStates.last()?.item)

                val unsubRequestsBefore = detailRequests.count { it == "art-unsub" }
                model.select("art-unsub", sourceChatId = TEST_CHAT_PERSONAL)
                runCurrent()
                assertEquals(ArtifactProblem.Missing, model.previewProblem("art-unsub"))
                assertEquals(unsubRequestsBefore, detailRequests.count { it == "art-unsub" })

                unavailable.value = emptySet()
                runCurrent()
                model.selectText(
                    "art-unsub",
                    sourceChatId = TEST_CHAT_PERSONAL,
                    clearProblem = true,
                )
            }
            model.setActive(false)
        }
    }

    @Test
    fun reenteringHubOnDifferentFilterClearsExpiredPreviousCatalogForMountedObserver() {
        val clock = TestTimeSource()
        withKeyedCatalog(
            snapshotClock = clock,
            routes = { url, path ->
                if (path == "/api/artifacts/catalog") {
                    artifactJsonResponse(
                        singleCatalog("art-${url.queryParameter("kind") ?: "all"}"),
                    )
                } else null
            },
        ) { _, model, _ ->
            val all = ArtifactQuery(ArtifactFilter.All)
            val files = ArtifactQuery(ArtifactFilter.Files)
            model.setActive(true, all)
            model.awaitCatalog(all)
            model.setActive(false)
            clock += 10.minutes

            withCollectors {
                val allStates = collect(model.observeCatalog(all))
                model.setActive(true, files)
                model.awaitCatalog(files)
                runCurrent()
                assertNull(allStates.last().catalog)
            }
            model.setActive(false)
        }
    }

    @Test
    fun successfulCatalogReadReconcilesMountedDeniedAndMissingObservers() {
        var chatPersonalStatus = 200
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { url, path ->
                when {
                    path == "/api/artifacts/catalog" -> {
                        val threadId = url.queryParameter("chatThreadId")
                        if (threadId == TEST_CHAT_PERSONAL && chatPersonalStatus != 200) {
                            MockResponse().setResponseCode(chatPersonalStatus)
                        } else {
                            artifactJsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                        }
                    }
                    path == "/api/artifacts/catalog/art-personal" ->
                        fileDetailResponse("art-personal", "Personal File", TEST_CHAT_PERSONAL)
                    path == "/api/artifacts/catalog/art-project" ->
                        fileDetailResponse("art-project", "Project File", TEST_CHAT_IN_PROJECT)
                    path.startsWith("/artifact-bytes/") -> MockResponse().setBody("# Content")
                    else -> null
                }
            },
        ) { _, model, _ ->
            val queryA = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            val queryB = ArtifactQuery(chatThreadId = TEST_CHAT_IN_PROJECT)
            val queryAll = ArtifactQuery(ArtifactFilter.All)

            // 1. A 404 chat catalog read evicts inactive cached previews for that chat to
            // null, and a subsequent 200 catalog read restores catalog access.
            model.setActive(true, queryA)
            model.awaitCatalog(queryA)
            model.selectText("art-personal", sourceChatId = TEST_CHAT_PERSONAL)
            model.select(null)

            withCollectors {
                val previewAStates = collect(model.observePreview("art-personal"))
                runCurrent()
                chatPersonalStatus = 404
                model.setActive(false)
                model.setActive(true, queryA)
                model.observeCatalog(queryA).first {
                    it.failedRead == ArtifactCatalogFailure.Missing
                }
                runCurrent()
                assertNull(previewAStates.last())

                chatPersonalStatus = 200
                model.setActive(false)
                model.setActive(true, queryA)
                model.awaitCatalog(queryA, clearFailure = true)
                runCurrent()
                assertNull(previewAStates.last())
            }

            // 2. Recovering from workspace-wide denial clears mounted Denied catalog and
            // preview observers while preserving unrelated unavailable-chat failures.
            model.selectText("art-project", sourceChatId = TEST_CHAT_IN_PROJECT)
            model.select(null)
            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()

            withCollectors {
                val queryAStates = collect(model.observeCatalog(queryA))
                val queryAllStates = collect(model.observeCatalog(queryAll))
                val previewBStates = collect(model.observePreview("art-project"))
                runCurrent()
                model.evictDeniedCatalogs()
                runCurrent()
                assertEquals(ArtifactCatalogFailure.Denied, queryAStates.last().failedRead)
                assertEquals(ArtifactCatalogFailure.Denied, queryAllStates.last().failedRead)
                assertEquals(ArtifactProblem.Denied, previewBStates.last()?.problem)

                model.switchCatalog(queryB, clearFailure = true)
                runCurrent()

                assertEquals(ArtifactCatalogFailure.ChatUnavailable, queryAStates.last().failedRead)
                assertNull(queryAllStates.last().failedRead)
                assertNull(previewBStates.last())
            }
            model.setActive(false)
        }
    }

    @Test
    fun keyedPreviewLinkEditorsEvictOnUnavailableChatAndPreserveSharedCacheOnChildClear() {
        val cachedId = "10000000-1000-4000-8000-000000000202"
        val healthyId = "10000000-1000-4000-8000-000000000203"
        val directId = "10000000-1000-4000-8000-000000000205"
        val sitePreviewRequests = CopyOnWriteArrayList<String>()
        val sitesBySlug =
            mapOf("cached-a" to cachedId, "healthy-b" to healthyId, "direct-unavail" to directId)
        val slugsById = sitesBySlug.entries.associate { (slug, id) -> id to slug }
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { _, path ->
                when {
                    path == "/api/artifacts/catalog/$cachedId" ->
                        artifactJsonResponse(
                            websiteDetail(
                                cachedId,
                                "Cached Site A",
                                TEST_CHAT_PERSONAL,
                                "cached-a",
                            ),
                        )
                    path == "/api/artifacts/catalog/$healthyId" ->
                        artifactJsonResponse(
                            websiteDetail(
                                healthyId,
                                "Healthy Site B",
                                TEST_CHAT_IN_PROJECT,
                                "healthy-b",
                            ),
                        )
                    path.startsWith("/api/host/sites/") && path.endsWith("/url") -> {
                        val slug = path.removePrefix("/api/host/sites/").removeSuffix("/url")
                        val siteId = checkNotNull(sitesBySlug[slug])
                        artifactJsonResponse(
                            """{"siteId":"$siteId","artifactId":"$siteId","publicSlug":"$slug","url":"https://$slug.okou.app/","isActive":true,"effectiveUrl":"https://$slug.okou.app/"}""",
                        )
                    }
                    path.startsWith("/api/host/sites/") && path.endsWith("/preview") -> {
                        sitePreviewRequests += path
                        MockResponse().setResponseCode(500)
                    }
                    path.startsWith("/api/artifacts/") && path.endsWith("/visibility") -> {
                        val id = path.removePrefix("/api/artifacts/").removeSuffix("/visibility")
                        val address = "https://${checkNotNull(slugsById[id])}.okou.app/"
                        artifactJsonResponse(
                            """{"artifactId":"$id","kind":"hosted-site","visibility":"public","audienceRole":"viewer","ownerUrl":"$address","shareUrl":"$address","shortUrl":"$address","organization":{"id":"org","name":"Launch team"}}""",
                        )
                    }
                    else -> null
                }
            },
        ) { api, model, owners ->
            val childOwners = ViewModelStore()
            val siblingOwners = ViewModelStore()
            try {
                model.setActive(true, showCatalog = false)

                // 1. Load cached-a (stays in `previews` LRU) and healthy-b (active).
                model.select(cachedId, sourceChatId = TEST_CHAT_PERSONAL)
                val cachedSource =
                    checkNotNull(
                        model
                            .observePreview(cachedId)
                            .first { it?.content is ArtifactContent.WebsiteCover }
                            ?.linkSource,
                    )

                model.select(healthyId, sourceChatId = TEST_CHAT_IN_PROJECT)
                val healthySource =
                    checkNotNull(
                        model
                            .observePreview(healthyId)
                            .first { it?.content is ArtifactContent.WebsiteCover }
                            ?.linkSource,
                    )

                val cachedEditor = model.linkEditor(cachedSource)
                val healthyEditor = model.linkEditor(healthySource)
                cachedEditor.refresh()
                healthyEditor.refresh()
                cachedEditor.state.first { it.phase == ArtifactLinkPhase.Ready }
                healthyEditor.state.first { it.phase == ArtifactLinkPhase.Ready }

                // Evicting inactive Chat A invalidates cached Chat A's link editor while
                // leaving healthy Chat B's link editor intact.
                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()

                assertEquals(ArtifactLinkPhase.Idle, cachedEditor.state.value.phase)
                assertNull(cachedEditor.state.value.usable)
                assertNotSame(cachedEditor, model.linkEditor(cachedSource))

                assertEquals(ArtifactLinkPhase.Ready, healthyEditor.state.value.phase)
                assertEquals(
                    ArtifactAudience.PUBLIC,
                    healthyEditor.state.value.usable?.audience,
                )
                assertSame(healthyEditor, model.linkEditor(healthySource))

                // 2. Selecting a direct hosted-site link in an already-unavailable chat fails
                // closed without calling site preview and evicts its pre-cached link editor.
                val directSource =
                    ArtifactLinkSource.Website("https://direct-unavail.okou.app/".toHttpUrl())
                val directEditor = model.linkEditor(directSource)
                directEditor.refresh()
                directEditor.state.first { it.phase == ArtifactLinkPhase.Ready }

                val directUrl = "https://direct-unavail.okou.app/report"
                model.select(directUrl, sourceChatId = TEST_CHAT_PERSONAL)
                runCurrent()

                assertEquals(ArtifactProblem.Missing, model.previewProblem(directUrl))
                assertTrue(sitePreviewRequests.isEmpty())
                assertEquals(ArtifactLinkPhase.Idle, directEditor.state.value.phase)
                assertNull(directEditor.state.value.usable)
                assertNotSame(directEditor, model.linkEditor(directSource))

                // 3. Clearing a borrowing child model does not clear the shared link cache,
                // while clearing the owning model clears it.
                fun borrowModel() =
                    ArtifactCatalogModel(
                        api.artifacts,
                        sharedInlineImages = model.inlineImages,
                        sharedLinkEditors = model.linkEditors,
                    ) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                val child = borrowModel()
                val sibling = borrowModel()
                childOwners.put("child", child)
                siblingOwners.put("sibling", sibling)

                assertSame(healthyEditor, child.linkEditor(healthySource))
                childOwners.clear()
                runCurrent()
                assertEquals(ArtifactLinkPhase.Ready, healthyEditor.state.value.phase)
                assertSame(healthyEditor, model.linkEditor(healthySource))
                assertSame(healthyEditor, sibling.linkEditor(healthySource))

                owners.clear()
                runCurrent()
                assertEquals(ArtifactLinkPhase.Idle, healthyEditor.state.value.phase)
                assertNull(healthyEditor.state.value.usable)
                assertNotSame(healthyEditor, sibling.linkEditor(healthySource))
            } finally {
                childOwners.clear()
                siblingOwners.clear()
            }
        }
    }

    @Test
    fun activeAndFailClosedEvictedPreviewsRecoverAcrossForegroundPausedAndInactiveStates() {
        val detailRequests = CopyOnWriteArrayList<String>()
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { url, path ->
                when {
                    path == "/api/artifacts/catalog" ->
                        artifactJsonResponse(
                            singleCatalog("art-${url.queryParameter("chatThreadId") ?: "all"}"),
                        )
                    path.startsWith("/api/artifacts/catalog/") -> {
                        val id = path.removePrefix("/api/artifacts/catalog/")
                        detailRequests += id
                        fileDetailResponse(
                            id,
                            sourceChatId = if (id == "art-shared") null else TEST_CHAT_PERSONAL,
                        )
                    }
                    path.startsWith("/artifact-bytes/") -> MockResponse().setBody("# Recovered")
                    else -> null
                }
            },
        ) { _, model, _ ->
            val queryA = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            model.setActive(true, queryA)
            model.awaitCatalog(queryA)

            // 1. Active foreground preview reloads on explicit resume/reselect once its
            // chat recovers.
            model.selectText("art-personal", sourceChatId = TEST_CHAT_PERSONAL)
            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()
            assertEquals(ArtifactProblem.Missing, model.previewProblem("art-personal"))

            unavailable.value = emptySet()
            runCurrent()
            model.pause()
            model.resume()
            model.awaitText("art-personal", clearProblem = true)

            // 2. Active paused preview does not hit the network while paused and reloads
            // once resumed.
            model.pause()
            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()
            assertEquals(ArtifactProblem.Missing, model.previewProblem("art-personal"))
            val requestsWhilePaused = detailRequests.count { it == "art-personal" }
            unavailable.value = emptySet()
            runCurrent()
            assertEquals(requestsWhilePaused, detailRequests.count { it == "art-personal" })

            model.resume()
            model.awaitText("art-personal", clearProblem = true)
            assertTrue(detailRequests.count { it == "art-personal" } > requestsWhilePaused)

            // 3. Inactive preview evicted without select(null) allows re-selecting the same
            // artifact ID once its chat recovers and the model becomes active again.
            withCollectors {
                val inactiveStates = collect(model.observePreview("art-personal"))
                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                assertEquals(ArtifactProblem.Missing, inactiveStates.last()?.problem)
                model.setActive(false)
                unavailable.value = emptySet()
                runCurrent()

                model.select("art-personal", sourceChatId = TEST_CHAT_PERSONAL)
                model.setActive(true, showCatalog = false)
                model.awaitText("art-personal", clearProblem = true)
            }

            // 4. Fail-closed readPreview clears on select(null) and reloads on explicit
            // re-selection once the chat becomes available again.
            model.select(null)
            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()

            model.select("art-uncached-1", sourceChatId = TEST_CHAT_PERSONAL)
            runCurrent()
            assertEquals(ArtifactProblem.Missing, model.previewProblem("art-uncached-1"))
            assertEquals(0, detailRequests.count { it == "art-uncached-1" })

            withCollectors {
                val failClosedInactiveStates = collect(model.observePreview("art-uncached-1"))
                model.select(null)
                runCurrent()
                assertNull(failClosedInactiveStates.last())

                model.select("art-uncached-2", sourceChatId = TEST_CHAT_PERSONAL)
                runCurrent()
                assertEquals(ArtifactProblem.Missing, model.previewProblem("art-uncached-2"))
                assertEquals(0, detailRequests.count { it == "art-uncached-2" })

                unavailable.value = emptySet()
                runCurrent()
                model.selectText(
                    "art-uncached-2",
                    sourceChatId = TEST_CHAT_PERSONAL,
                    clearProblem = true,
                )
                assertEquals(1, detailRequests.count { it == "art-uncached-2" })
            }

            // 5. Re-selecting the same artifact ID from a healthy chat reloads even when
            // the earlier selection inherited chat context from the active catalog query.
            model.select(null)
            model.setActive(false)
            model.setActive(true, queryA)
            model.awaitCatalog(queryA)
            model.selectText("art-shared")
            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()
            assertEquals(ArtifactProblem.Missing, model.previewProblem("art-shared"))
            model.selectText("art-shared", sourceChatId = TEST_CHAT_IN_PROJECT, clearProblem = true)
            model.setActive(false)
        }
    }

    @Test
    fun workspaceDenialRecoveryReloadsActivePreviewAndDemotesUnavailableChatPreviewsToMissing() {
        val detailRequests = CopyOnWriteArrayList<String>()
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { url, path ->
                when {
                    path == "/api/artifacts/catalog" ->
                        artifactJsonResponse(
                            singleCatalog("art-${url.queryParameter("chatThreadId") ?: "all"}"),
                        )
                    path == "/api/artifacts/catalog/art-personal" -> {
                        detailRequests += "art-personal"
                        fileDetailResponse("art-personal", "Personal File", TEST_CHAT_PERSONAL)
                    }
                    path == "/api/artifacts/catalog/art-project" -> {
                        detailRequests += "art-project"
                        fileDetailResponse("art-project", "Project File", TEST_CHAT_IN_PROJECT)
                    }
                    path.startsWith("/artifact-bytes/") -> MockResponse().setBody("# Content")
                    else -> null
                }
            },
        ) { _, model, _ ->
            val queryA = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            val queryB = ArtifactQuery(chatThreadId = TEST_CHAT_IN_PROJECT)
            val queryAll = ArtifactQuery(ArtifactFilter.All)

            // 1. Healthy active preview reloads on explicit resume after workspace denial
            // recovery while an inactive preview from an unavailable chat evicts to null,
            // shows Denied during workspace denial, and clears back to null on recovery.
            model.setActive(true, queryA)
            model.awaitCatalog(queryA)
            model.selectText("art-personal", sourceChatId = TEST_CHAT_PERSONAL)
            model.select(null)
            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()

            model.switchCatalog(queryB)
            model.selectText("art-project", sourceChatId = TEST_CHAT_IN_PROJECT)

            withCollectors {
                val personalStates = collect(model.observePreview("art-personal"))
                runCurrent()
                assertNull(personalStates.last())

                model.evictDeniedCatalogs()
                runCurrent()
                assertEquals(ArtifactProblem.Denied, personalStates.last()?.problem)
                assertEquals(ArtifactProblem.Denied, model.previewProblem("art-project"))

                val personalRequestsBeforeRecovery = detailRequests.count { it == "art-personal" }
                model.switchCatalog(queryAll, clearFailure = true)
                runCurrent()
                assertNull(personalStates.last())
                assertEquals(
                    personalRequestsBeforeRecovery,
                    detailRequests.count { it == "art-personal" },
                )

                model.pause()
                model.resume()
                model.awaitText("art-project", clearProblem = true)

                unavailable.value = emptySet()
                runCurrent()
                assertNull(personalStates.last())
            }

            // 2. Active preview belonging to a still-unavailable chat transitions Denied ->
            // Missing without hitting the network when workspace denial clears, and reloads
            // on explicit resume once its chat recovers.
            model.select(null)
            model.switchCatalog(queryA)
            model.selectText("art-personal", sourceChatId = TEST_CHAT_PERSONAL)

            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()
            assertEquals(ArtifactProblem.Missing, model.previewProblem("art-personal"))

            model.evictDeniedCatalogs()
            runCurrent()
            assertEquals(ArtifactProblem.Denied, model.previewProblem("art-personal"))

            val requestsBeforeWorkspaceRecovery = detailRequests.count { it == "art-personal" }
            model.switchCatalog(queryB, clearFailure = true)
            runCurrent()
            assertEquals(ArtifactProblem.Missing, model.previewProblem("art-personal"))
            assertEquals(
                requestsBeforeWorkspaceRecovery,
                detailRequests.count { it == "art-personal" },
            )

            unavailable.value = emptySet()
            runCurrent()
            model.pause()
            model.resume()
            model.awaitText("art-personal", clearProblem = true)
            assertEquals(
                requestsBeforeWorkspaceRecovery + 1,
                detailRequests.count { it == "art-personal" },
            )
            model.setActive(false)
        }
    }

    @Test
    fun sameIdReselectToUnavailableChatFailsClosedAndCatalogMissingDoesNotMaskDirectPreview() {
        var chatPersonalStatus = 200
        val unavailable = MutableStateFlow(setOf(TEST_CHAT_PERSONAL))
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { url, path ->
                when {
                    path == "/api/artifacts/catalog" -> {
                        val threadId = url.queryParameter("chatThreadId")
                        if (threadId == TEST_CHAT_PERSONAL && chatPersonalStatus != 200) {
                            MockResponse().setResponseCode(chatPersonalStatus)
                        } else {
                            artifactJsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                        }
                    }
                    path == "/api/artifacts/catalog/art-shared" ->
                        fileDetailResponse("art-shared", "Shared File", null)
                    path == "/api/artifacts/catalog/art-personal" ->
                        fileDetailResponse("art-personal", "Personal File", TEST_CHAT_PERSONAL)
                    path.startsWith("/artifact-bytes/") -> MockResponse().setBody("# Content")
                    else -> null
                }
            },
        ) { _, model, _ ->
            // 1. Re-selecting an already-active preview ID under an unavailable chat
            // fails closed immediately, then recovers once that chat returns.
            model.setActive(true, showCatalog = false)
            model.selectText("art-shared", sourceChatId = TEST_CHAT_IN_PROJECT)

            model.select("art-shared", sourceChatId = TEST_CHAT_PERSONAL)
            runCurrent()
            assertEquals(ArtifactProblem.Missing, model.previewProblem("art-shared"))
            assertNull(model.observePreview("art-shared").value?.content)

            unavailable.value = emptySet()
            runCurrent()
            model.selectText("art-shared", sourceChatId = TEST_CHAT_PERSONAL, clearProblem = true)

            // Moving a cached shared preview into a healthy chat must not let an unrelated
            // chat's eviction invalidate its active preview or document overlay via the
            // stale `previews` LRU entry.
            model.select(null)
            model.pause()
            model.select("art-shared", sourceChatId = TEST_CHAT_IN_PROJECT)
            val overlayVisit =
                ArtifactPreviewVisit(
                    artifactDocumentImageScope("art-shared"),
                    listOf(ArtifactPreviewEntry("doc-img", "Doc Image")),
                    0,
                )
            assertTrue(model.previewStore.openDocumentVisit("art-shared", "doc-img", overlayVisit))
            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()
            assertNotNull(model.previewStore.documentOverlay)
            assertTrue(model.observePreview("art-shared").value?.content is ArtifactContent.Text)
            unavailable.value = emptySet()
            runCurrent()
            model.resume()

            // 2. A point-in-time 404 catalog eviction evicts inactive previews to null and
            // does not mask a subsequent direct preview selection in that chat.
            val queryA = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            model.select(null)
            model.setActive(false)
            model.setActive(true, queryA)
            model.awaitCatalog(queryA)
            model.selectText("art-personal", sourceChatId = TEST_CHAT_PERSONAL)
            model.select(null)

            chatPersonalStatus = 404
            model.setActive(false)
            model.setActive(true, queryA)
            model.observeCatalog(queryA).first { it.failedRead == ArtifactCatalogFailure.Missing }
            assertNull(model.observePreview("art-personal").value)

            val directLoaded =
                model.selectText(
                    "art-personal",
                    sourceChatId = TEST_CHAT_PERSONAL,
                    clearProblem = true,
                )
            assertEquals("Personal File", directLoaded?.info?.item?.title)
            model.setActive(false)
        }
    }

    @Test
    fun outlivingSaveRevocationUpdatesInactiveMountedImageWithoutResurrectingBitmap() {
        val pngBytes =
            ByteArrayOutputStream()
                .also {
                    Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                        .compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                .toByteArray()
        val decoded = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val memoryCache =
            ApplicationProvider.getApplicationContext<Context>().imageLoader.memoryCache
        val mountedSaveStarted = CountDownLatch(1)
        val releaseMountedSave = CountDownLatch(1)
        val cachedSaveStarted = CountDownLatch(1)
        val releaseCachedSave = CountDownLatch(1)
        var revokeMountedSave = false
        var revokeCachedSave = false
        withKeyedCatalog(
            routes = { url, path ->
                when {
                    path == "/api/web/file-url" &&
                        url.queryParameter("file_id") == "upload-mounted" ->
                        if (revokeMountedSave) {
                            mountedSaveStarted.countDown()
                            check(releaseMountedSave.await(8, TimeUnit.SECONDS))
                            MockResponse().setResponseCode(403)
                        } else {
                            fileUrlResponse("/downloads/upload-mounted.png")
                        }
                    path == "/api/web/file-url" &&
                        url.queryParameter("file_id") == "upload-cached" ->
                        if (revokeCachedSave) {
                            cachedSaveStarted.countDown()
                            check(releaseCachedSave.await(8, TimeUnit.SECONDS))
                            MockResponse().setResponseCode(404)
                        } else {
                            fileUrlResponse("/downloads/upload-cached.png")
                        }
                    path.startsWith("/downloads/") ->
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(pngBytes))
                    else -> null
                }
            },
        ) { _, model, _ ->
            try {
                suspend fun loadAndRetainImage(
                    fileId: String,
                    filename: String,
                    keyName: String,
                ): String {
                    val id =
                        ChatAttachmentReference(fileId, filename, "image/png").attachmentPreviewId()
                    model.select(id, sourceChatId = TEST_CHAT_PERSONAL)
                    val loaded =
                        model.observePreview(id).first {
                            it?.content is ArtifactContent.OriginalImage && it.access?.save != null
                        }
                    val cacheKey = MemoryCache.Key(keyName)
                    memoryCache?.set(cacheKey, MemoryCache.Value(decoded.asImage()))
                    model.previewStore.retainDecodedImage(
                        id,
                        loaded?.content as ArtifactContent.OriginalImage,
                        decoded,
                        cacheKey,
                    )
                    return id
                }

                model.setActive(true, showCatalog = false)

                // 1. Active preview whose save hits ChatAttachmentAccessLost transitions to
                // Denied with content == null (never resurrecting its Coil-cached bitmap).
                val mountedId =
                    loadAndRetainImage("upload-mounted", "mounted.png", "test-revoked-mounted")
                withCollectors {
                    val mountedStates = collect(model.observePreview(mountedId))
                    revokeMountedSave = true
                    model.save(mountedId) { ByteArrayOutputStream() }
                    runCurrent()
                    check(mountedSaveStarted.await(8, TimeUnit.SECONDS))

                    releaseMountedSave.countDown()
                    model.saveResult.first { it == (mountedId to ArtifactSaveResult.Denied) }
                    runCurrent()

                    val revokedMounted = mountedStates.last()
                    assertNotNull(revokedMounted)
                    assertEquals(ArtifactProblem.Denied, revokedMounted?.problem)
                    assertNull(revokedMounted?.content)
                    assertNull(revokedMounted?.access)
                }

                // 2. Inactive preview backed only by `previews` whose outliving save hits 404
                // ChatAttachmentAccessLost is evicted cleanly to null without resurrecting its
                // Coil-cached bitmap.
                val cachedId =
                    loadAndRetainImage("upload-cached", "cached.png", "test-revoked-cached")
                revokeCachedSave = true
                model.save(cachedId) { ByteArrayOutputStream() }
                runCurrent()
                check(cachedSaveStarted.await(8, TimeUnit.SECONDS))

                // Deactivate while unmounted so only `previews[cachedId]` holds the record.
                model.select(null)
                runCurrent()

                withCollectors {
                    val cachedStates = collect(model.observePreview(cachedId))
                    runCurrent()
                    assertTrue(cachedStates.last()?.content is ArtifactContent.Image)

                    releaseCachedSave.countDown()
                    model.saveResult.first { it == null }
                    runCurrent()

                    assertNull(cachedStates.last())
                }
                model.setActive(false)
            } finally {
                releaseMountedSave.countDown()
                releaseCachedSave.countDown()
            }
        }
    }

    @Test
    fun postInfoUnavailableChatFailsClosedBeforeContentAndEvictsLinkEditor() {
        val bytesRequests = CopyOnWriteArrayList<String>()
        val coverRequests = CopyOnWriteArrayList<String>()
        val unavailable = MutableStateFlow(setOf(TEST_CHAT_PERSONAL))
        withKeyedCatalog(
            unavailable = unavailable,
            routes = { _, path ->
                when {
                    path == "/api/artifacts/catalog" ->
                        artifactJsonResponse(singleCatalog("art-hidden-file"))
                    path == "/api/artifacts/catalog/art-hidden-file" ->
                        fileDetailResponse(
                            "art-hidden-file",
                            "Hidden File",
                            TEST_CHAT_PERSONAL,
                            "/artifact-bytes/art-hidden-file",
                        )
                    path == "/api/artifacts/catalog/art-hidden-site" ->
                        artifactJsonResponse(
                            """{"id":"art-hidden-site","title":"Hidden Site","kind":"hosted-site","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":{"url":"${server.url("/site-cover/secret.png")}"},"sourceChatThreadId":"$TEST_CHAT_PERSONAL","site":{"id":"art-hidden-site","slug":"secret-site","publicSlug":"secret-site","url":"https://secret-site.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                        )
                    path == "/api/host/sites/secret-site/url" ->
                        artifactJsonResponse(
                            """{"siteId":"art-hidden-site","artifactId":"art-hidden-site","publicSlug":"secret-site","url":"https://secret-site.okou.app/","isActive":true,"effectiveUrl":"https://secret-site.okou.app/"}""",
                        )
                    path == "/api/artifacts/art-hidden-site/visibility" ->
                        artifactJsonResponse(
                            """{"artifactId":"art-hidden-site","kind":"hosted-site","visibility":"public","audienceRole":"viewer","ownerUrl":"https://secret-site.okou.app/","shareUrl":"https://secret-site.okou.app/","shortUrl":"https://secret-site.okou.app/","organization":{"id":"org","name":"Launch team"}}""",
                        )
                    path.startsWith("/artifact-bytes/") -> {
                        bytesRequests += path
                        MockResponse().setBody("Sensitive body")
                    }
                    path.startsWith("/site-cover/") -> {
                        coverRequests += path
                        MockResponse().setResponseCode(404)
                    }
                    else -> null
                }
            },
        ) { _, model, _ ->
            // Open from Workspace Hub (`sourceChatId == null`) while TEST_CHAT_PERSONAL is
            // already unavailable.
            val all = ArtifactQuery(ArtifactFilter.All)
            model.setActive(true, all)
            model.awaitCatalog(all)

            model.select("art-hidden-file")
            val hiddenFile =
                model.observePreview("art-hidden-file").first {
                    it?.problem == ArtifactProblem.Missing
                }
            assertNull(hiddenFile?.content)
            assertTrue(bytesRequests.isEmpty())

            // Pre-cache a link editor for the hosted site, then select it without a local
            // sourceChatId: it must fail closed before fetching cover bytes and evict the
            // link editor.
            val siteSource =
                ArtifactLinkSource.Website(
                    "https://secret-site.okou.app/".toHttpUrl(),
                    "art-hidden-site",
                    1,
                    artifactId = "art-hidden-site",
                )
            val siteEditor = model.linkEditor(siteSource)
            siteEditor.refresh()
            siteEditor.state.first { it.phase == ArtifactLinkPhase.Ready }

            model.select("art-hidden-site")
            val hiddenSite =
                model.observePreview("art-hidden-site").first {
                    it?.problem == ArtifactProblem.Missing
                }
            assertNull(hiddenSite?.content)
            assertTrue(coverRequests.isEmpty())
            assertEquals(ArtifactLinkPhase.Idle, siteEditor.state.value.phase)
            assertNull(siteEditor.state.value.usable)
            assertNotSame(siteEditor, model.linkEditor(siteSource))

            // Recovering the chat lets explicit resume reload the selected preview and
            // allows reopening the file preview.
            unavailable.value = emptySet()
            runCurrent()
            model.pause()
            model.resume()
            val recoveredSite =
                model.observePreview("art-hidden-site").first {
                    it?.content is ArtifactContent.WebsiteCover && it.problem == null
                }
            assertEquals("Hidden Site", recoveredSite?.info?.item?.title)

            val recoveredFile = model.selectText("art-hidden-file", clearProblem = true)
            assertEquals(
                "Sensitive body",
                (recoveredFile?.content as? ArtifactContent.Text)?.text,
            )
            assertEquals(listOf("/artifact-bytes/art-hidden-file"), bytesRequests)
            model.setActive(false)
        }
    }

    @Test
    fun offMainPdfReleaseDispatchesToMainAndClearedModelIgnoresLateRelease() {
        val pdfId = "10000000-1000-4000-8000-000000000109"
        withKeyedCatalog(
            routes = { _, path ->
                when (path) {
                    "/api/artifacts/catalog/$pdfId" ->
                        artifactJsonResponse(
                            """{"id":"$pdfId","title":"Off-main PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$TEST_CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-off-main-1","filename":"off-main.pdf","contentType":"application/pdf","size":64,"url":"${server.url("/artifact-bytes/off-main.pdf")}","previewImageUrl":null}}""",
                        )
                    "/artifact-bytes/off-main.pdf" -> MockResponse().setBody("%PDF-1.7 off-main")
                    else -> null
                }
            },
        ) { _, model, owners ->
            model.setActive(true, showCatalog = false)

            val mainThread = Thread.currentThread()
            var sawPdf = false
            var clearThread: Thread? = null
            val previewFlow = model.observePreview(pdfId)
            val previewObserver =
                launch(Dispatchers.Unconfined) {
                    previewFlow.collect { state ->
                        if (state?.content is ArtifactContent.Pdf) {
                            sawPdf = true
                        } else if (sawPdf && state?.content == null && clearThread == null) {
                            clearThread = Thread.currentThread()
                        }
                    }
                }
            try {
                model.select(pdfId, ArtifactItem(pdfId, "Off-main PDF", ArtifactKind.Pdf, null))
                val firstSource =
                    (previewFlow.first { it?.content is ArtifactContent.Pdf }?.content
                            as ArtifactContent.Pdf)
                        .source

                val offMainPin = checkNotNull(firstSource.pin())
                model.pause()
                runCurrent()
                assertSame(
                    firstSource,
                    (previewFlow.value?.content as? ArtifactContent.Pdf)?.source,
                )

                // Closing the last pin on Dispatchers.IO must hop onto Main rather than
                // mutating model state directly on the IO worker thread.
                var closeThread: Thread? = null
                withContext(Dispatchers.IO) {
                    closeThread = Thread.currentThread()
                    offMainPin.close()
                }
                runCurrent()
                assertNotSame(mainThread, closeThread)
                assertSame(mainThread, clearThread)
                assertNull(previewFlow.value?.content)
                assertNull(previewFlow.value?.readStartedAt)

                // Reopen, clear the model while a pin is held, then release off-Main.
                model.resume()
                val secondSource =
                    (previewFlow.first { it?.content is ArtifactContent.Pdf }?.content
                            as ArtifactContent.Pdf)
                        .source
                val latePin = checkNotNull(secondSource.pin())
                owners.clear()
                withContext(Dispatchers.IO) { latePin.close() }
                runCurrent()
                assertNull(previewFlow.value)
            } finally {
                previewObserver.cancel()
            }
        }
    }

    @Test
    fun evictedSelectedPreviewRecoversOnResumeAndSameIdReselectWhileUnavailableChatStaysFailClosed() {
        val renewStarted = CountDownLatch(1)
        val releaseRenew = CountDownLatch(1)
        var chatPersonalCatalogStatus = 200
        var allCatalogStatus = 200
        val gateVideoRenew = AtomicBoolean(false)
        val detailRequests = CopyOnWriteArrayList<String>()
        val changes = MutableSharedFlow<ArtifactCatalogChanges>(extraBufferCapacity = 4)
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withKeyedCatalog(
            unavailable = unavailable,
            catalogChanges = changes,
            routes = { url, path ->
                when (path) {
                    "/api/artifacts/catalog" -> {
                        val threadId = url.queryParameter("chatThreadId")
                        val status =
                            when (threadId) {
                                TEST_CHAT_PERSONAL -> chatPersonalCatalogStatus
                                null -> allCatalogStatus
                                else -> 200
                            }
                        if (status != 200) MockResponse().setResponseCode(status)
                        else artifactJsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                    }
                    "/api/artifacts/catalog/art-project" -> {
                        detailRequests += "art-project"
                        fileDetailResponse("art-project", "Project File", TEST_CHAT_IN_PROJECT)
                    }
                    "/api/artifacts/catalog/art-personal" -> {
                        detailRequests += "art-personal"
                        fileDetailResponse("art-personal", "Personal File", TEST_CHAT_PERSONAL)
                    }
                    "/api/artifacts/catalog/art-denied" -> {
                        detailRequests += "art-denied"
                        MockResponse().setResponseCode(403)
                    }
                    "/api/artifacts/catalog/art-video" -> {
                        detailRequests += "art-video"
                        if (gateVideoRenew.get()) {
                            renewStarted.countDown()
                            check(releaseRenew.await(8, TimeUnit.SECONDS))
                        }
                        fileDetailResponse(
                            "art-video",
                            "Clip",
                            null,
                            "/artifact-bytes/clip.mp4",
                            filename = "clip.mp4",
                            contentType = "video/mp4",
                        )
                    }
                    else ->
                        if (path.startsWith("/artifact-bytes/")) MockResponse().setBody("# Body")
                        else null
                }
            },
        ) { _, model, _ ->
            try {
                // 1. After workspace denial, resume() and reopening the same link with the same
                // sourceChatId both re-check and reload a healthy preview.
                model.select("art-project", sourceChatId = TEST_CHAT_IN_PROJECT)
                model.setActive(true, showCatalog = false)
                model.awaitText("art-project")

                model.evictDeniedCatalogs()
                runCurrent()
                assertEquals(ArtifactProblem.Denied, model.previewProblem("art-project"))

                model.pause()
                model.resume()
                model.awaitText("art-project", clearProblem = true)

                model.evictDeniedCatalogs()
                runCurrent()
                assertEquals(ArtifactProblem.Denied, model.previewProblem("art-project"))

                model.setActive(false)
                model.select("art-project", sourceChatId = TEST_CHAT_IN_PROJECT)
                model.setActive(true, showCatalog = false)
                model.awaitText("art-project", clearProblem = true)

                // 2. An unavailable chat stays fail-closed across pause/resume and same-ID
                // re-selection while workspace denial remains active, and catalog read keeps
                // reporting Denied instead of downgrading to ChatUnavailable.
                val queryA = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
                val queryB = ArtifactQuery(chatThreadId = TEST_CHAT_IN_PROJECT)
                val queryAll = ArtifactQuery(ArtifactFilter.All)
                model.setActive(false)
                model.select(null)
                model.setActive(true, queryA)
                model.awaitCatalog(queryA)
                model.selectText("art-personal", sourceChatId = TEST_CHAT_PERSONAL)

                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                model.evictDeniedCatalogs()
                runCurrent()
                val personalRequestsBefore = detailRequests.count { it == "art-personal" }

                model.pause()
                model.resume()
                runCurrent()
                assertEquals(
                    ArtifactCatalogFailure.Denied,
                    model.observeCatalog(queryA).value.failedRead,
                )
                assertEquals(ArtifactProblem.Denied, model.previewProblem("art-personal"))
                model.select("art-personal", sourceChatId = TEST_CHAT_PERSONAL)
                runCurrent()
                assertEquals(personalRequestsBefore, detailRequests.count { it == "art-personal" })
                assertEquals(ArtifactProblem.Denied, model.previewProblem("art-personal"))

                // 3. A point-in-time 404 chat catalog eviction while a preview is still
                // selected does not trap resume() or reopening the same link on Missing.
                unavailable.value = emptySet()
                model.switchCatalog(queryB, clearFailure = true)
                model.switchCatalog(queryA)
                model.selectText(
                    "art-personal",
                    sourceChatId = TEST_CHAT_PERSONAL,
                    clearProblem = true,
                )

                chatPersonalCatalogStatus = 404
                model.setActive(false)
                model.setActive(true, queryA)
                model.observeCatalog(queryA).first {
                    it.failedRead == ArtifactCatalogFailure.Missing
                }
                assertEquals(ArtifactProblem.Missing, model.previewProblem("art-personal"))

                model.setActive(false)
                model.select("art-personal", sourceChatId = TEST_CHAT_PERSONAL)
                model.setActive(true, showCatalog = false)
                model.awaitText("art-personal", clearProblem = true)

                model.setActive(false)
                model.setActive(true, queryA)
                model.observeCatalog(queryA).first {
                    it.failedRead == ArtifactCatalogFailure.Missing
                }
                assertEquals(ArtifactProblem.Missing, model.previewProblem("art-personal"))
                chatPersonalCatalogStatus = 200
                model.pause()
                model.resume()
                model.awaitText("art-personal", clearProblem = true)
                model.awaitCatalog(queryA, clearFailure = true)

                // 4. Direct Denied survives same-slot reselect, chat unavailability, and
                // catalogChanges resync without extra reads.
                val deniedItem = ArtifactItem("art-denied", "Denied Doc", ArtifactKind.File, null)
                model.select("art-denied", item = deniedItem, sourceChatId = TEST_CHAT_PERSONAL)
                model.observePreview("art-denied").first { it?.problem == ArtifactProblem.Denied }
                val callsAfterDenied = detailRequests.count { it == "art-denied" }
                model.select("art-denied", item = deniedItem, sourceChatId = TEST_CHAT_PERSONAL)
                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                assertEquals(ArtifactProblem.Denied, model.previewProblem("art-denied"))
                assertNull(model.observePreview("art-denied").value?.item)
                changes.tryEmit(ArtifactCatalogChange(resync = true))
                model.select("art-denied", item = deniedItem, sourceChatId = TEST_CHAT_PERSONAL)
                runCurrent()
                unavailable.value = emptySet()
                runCurrent()
                model.select("art-denied", item = deniedItem, sourceChatId = TEST_CHAT_PERSONAL)
                runCurrent()
                assertEquals(ArtifactProblem.Denied, model.previewProblem("art-denied"))
                assertEquals(callsAfterDenied, detailRequests.count { it == "art-denied" })

                // 5. Workspace-hub selection (sourceChatId = null) retains blockedChatId across
                // workspace denial, transitions Denied -> Missing -> null without leaking
                // reads, hydrates item on inactive reselect, and reloads once active.
                model.select(null)
                model.switchCatalog(queryAll)
                model.selectText("art-personal", clearProblem = true)
                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                allCatalogStatus = 403
                model.evictDeniedCatalogs()
                runCurrent()
                val callsDuringDenial = detailRequests.count { it == "art-personal" }

                model.pause()
                model.resume()
                model.observeCatalog(queryAll).first {
                    it.failedRead == ArtifactCatalogFailure.Denied && it.reading == null
                }
                model.select("art-personal")
                runCurrent()
                assertEquals(callsDuringDenial, detailRequests.count { it == "art-personal" })
                assertEquals(ArtifactProblem.Denied, model.previewProblem("art-personal"))

                allCatalogStatus = 200
                model.pause()
                model.resume()
                model.awaitCatalog(queryAll, clearFailure = true)
                runCurrent()
                assertEquals(callsDuringDenial, detailRequests.count { it == "art-personal" })
                assertEquals(ArtifactProblem.Missing, model.previewProblem("art-personal"))

                unavailable.value = emptySet()
                runCurrent()
                assertNull(model.observePreview("art-personal").value)
                model.setActive(false)
                val hydratedItem =
                    ArtifactItem("art-personal", "Personal File", ArtifactKind.File, null)
                model.select("art-personal", item = hydratedItem)
                assertEquals(hydratedItem, model.observePreview("art-personal").value?.item)
                assertNull(model.previewProblem("art-personal"))
                model.setActive(true, showCatalog = false)
                model.awaitText("art-personal", clearProblem = true)

                // 6. Media renewal refuses evicted previews without network calls and discards
                // in-flight renewals racing with chat eviction.
                model.select(null)
                model.select("art-video", sourceChatId = TEST_CHAT_PERSONAL)
                model.observePreview("art-video").first {
                    it?.content is ArtifactContent.Media && it.problem == null
                }
                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                val videoCallsBeforeRenew = detailRequests.count { it == "art-video" }
                assertNull(model.previewStore.renewMediaAccess("art-video"))
                assertEquals(videoCallsBeforeRenew, detailRequests.count { it == "art-video" })

                unavailable.value = emptySet()
                runCurrent()
                model.pause()
                model.resume()
                model.observePreview("art-video").first {
                    it?.content is ArtifactContent.Media && it.problem == null
                }
                gateVideoRenew.set(true)
                val inFlightRenew = async { model.previewStore.renewMediaAccess("art-video") }
                runCurrent()
                assertTrue(renewStarted.await(8, TimeUnit.SECONDS))
                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                releaseRenew.countDown()
                assertNull(inFlightRenew.await())
                runCurrent()
                assertEquals(ArtifactProblem.Missing, model.previewProblem("art-video"))
                assertNull(model.observePreview("art-video").value?.content)
                model.setActive(false)
            } finally {
                releaseRenew.countDown()
            }
        }
    }

    private fun singleCatalog(id: String): String =
        """{"artifacts":[{"id":"$id","title":"Artifact $id","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}],"nextCursor":null}"""

    private fun websiteDetail(
        id: String,
        title: String,
        sourceChatId: String?,
        slug: String,
    ): String {
        val source = sourceChatId?.let { """"$it"""" } ?: "null"
        return """{"id":"$id","title":"$title","kind":"hosted-site","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":$source,"site":{"id":"$id","slug":"$slug","publicSlug":"$slug","url":"https://$slug.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}"""
    }

    private fun fileDetail(
        id: String,
        title: String,
        sourceChatId: String?,
        fileUrl: String,
        filename: String = "$id.md",
        contentType: String = "text/markdown",
    ): String {
        val source = sourceChatId?.let { """"$it"""" } ?: "null"
        return """{"id":"$id","title":"$title","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":$source,"file":{"id":"$id","filename":"$filename","contentType":"$contentType","size":40,"url":"$fileUrl","previewImageUrl":null}}"""
    }
}
