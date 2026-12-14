package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactCatalogKeyedObservationTest {
    @Test
    fun concurrentObserversRetainInactiveResourcesAndDoNotMutateLruOrder() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val catalogRequests = CopyOnWriteArrayList<String>()
                    val detailRequests = CopyOnWriteArrayList<String>()
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        val path = url.encodedPath
                        when {
                            path == "/api/artifacts/catalog" -> {
                                val threadId = url.queryParameter("chatThreadId") ?: "workspace"
                                catalogRequests += threadId
                                jsonResponse(singleCatalog("art-$threadId"))
                            }
                            path.startsWith("/api/artifacts/catalog/") -> {
                                val id = path.removePrefix("/api/artifacts/catalog/")
                                detailRequests += id
                                val bodyUrl = api.server.url("/artifact-bytes/$id").toString()
                                jsonResponse(
                                    fileDetail(
                                        id = id,
                                        title = "Doc $id",
                                        sourceChatId = CHAT_PERSONAL,
                                        fileUrl = bodyUrl,
                                    ),
                                )
                            }
                            path.startsWith("/artifact-bytes/") -> {
                                val id = path.removePrefix("/artifact-bytes/")
                                MockResponse().setBody("Body for $id")
                            }
                            path.endsWith("/relations/children") -> jsonResponse("""{"items":[]}""")
                            path.endsWith("/relations/communications") ->
                                jsonResponse(
                                    """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Related to $path","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                                )
                            else -> null
                        }
                    }

                    val model =
                        ArtifactCatalogModel(api.service.artifacts) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    // 1. Load 8 chat catalogs (fills the 8-entry LRU), then passively observe
                    // chat 1 without mutating LRU order, then load chat 9 so chat 1 is evicted.
                    val threadIds =
                        (1..9).map { "10000000-1000-4000-8000-" + it.toString().padStart(12, '0') }
                    val queries = threadIds.map { ArtifactQuery(chatThreadId = it) }
                    model.setActive(true, queries.first())
                    model.observeCatalog(queries.first()).first {
                        it.page != null && it.reading == null
                    }
                    for (index in 1..7) {
                        model.query(queries[index], debounce = false)
                        model.observeCatalog(queries[index]).first {
                            it.page != null && it.reading == null
                        }
                    }
                    val requestsBeforePassiveCatalog = catalogRequests.size
                    assertEquals(
                        listOf("art-${threadIds.first()}"),
                        model.observeCatalog(queries[0]).value.page?.items?.map { it.id },
                    )
                    val passiveCatalogCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observeCatalog(queries[0]).collect {}
                        }
                    runCurrent()
                    passiveCatalogCollector.cancel()
                    assertEquals(requestsBeforePassiveCatalog, catalogRequests.size)

                    model.query(queries[8], debounce = false)
                    model.observeCatalog(queries[8]).first {
                        it.page != null && it.reading == null
                    }
                    assertNull(model.observeCatalog(queries[0]).value.catalog)
                    assertNotNull(model.observeCatalog(queries[1]).value.catalog)

                    // 2. Load 3 document previews (fills the 3-document LRU), passively observe
                    // doc-1 without refreshing LRU order, then load doc-4 so doc-1 is evicted.
                    for (id in listOf("doc-1", "doc-2", "doc-3")) {
                        model.select(id)
                        model.observePreview(id).first { it?.content is ArtifactContent.Text }
                    }
                    val requestsBeforePassivePreview = detailRequests.size
                    assertNotNull(model.observePreview("doc-1").value?.content)
                    val passivePreviewCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview("doc-1").collect {}
                        }
                    runCurrent()
                    passivePreviewCollector.cancel()
                    assertEquals(requestsBeforePassivePreview, detailRequests.size)

                    model.select("doc-4")
                    model.observePreview("doc-4").first { it?.content is ArtifactContent.Text }
                    assertNull(model.observePreview("doc-1").value)
                    assertNotNull(model.observePreview("doc-2").value?.content)
                    assertNotNull(model.observePreview("doc-3").value?.content)
                    assertNotNull(model.observePreview("doc-4").value?.content)

                    // 3. Concurrent active + inactive catalog observers keep confirmed artifacts,
                    // related chats, and workflows for inactive Chat A while Chat B is active.
                    val queryA = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    val queryB = ArtifactQuery(chatThreadId = CHAT_IN_PROJECT)
                    model.relatedWorkflowIds(CHAT_PERSONAL, setOf("referenced-workflow"))
                    model.query(queryA, debounce = false)
                    model.observeCatalog(queryA).first {
                        it.page != null &&
                            it.reading == null &&
                            it.relatedChats.confirmed != null &&
                            !it.relatedChats.checking &&
                            it.workflows.confirmed != null &&
                            !it.workflows.checking
                    }

                    val observedA = mutableListOf<ArtifactCatalogState>()
                    val collectorA =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observeCatalog(queryA).collect { observedA += it }
                        }
                    try {
                        val requestsBeforeSwitch = catalogRequests.size
                        model.query(queryB, debounce = false)
                        model.observeCatalog(queryB).first {
                            it.page != null && it.reading == null
                        }
                        runCurrent()

                        val inactiveA = observedA.last()
                        assertEquals(queryA, inactiveA.query)
                        assertEquals(
                            listOf("art-$CHAT_PERSONAL"),
                            inactiveA.page?.items?.map { it.id },
                        )
                        assertNotNull(inactiveA.relatedChats.confirmed)
                        assertNotNull(inactiveA.workflows.confirmed)
                        assertNull(inactiveA.reading)
                        assertEquals(
                            requestsBeforeSwitch + 1,
                            catalogRequests.size,
                        )

                        // Clearing workflow references for inactive Chat A drops cached workflows.
                        model.relatedWorkflowIds(CHAT_PERSONAL, emptySet())
                        runCurrent()
                        assertNull(observedA.last().workflows.confirmed)
                        assertNull(model.observeCatalog(queryA).value.workflows.confirmed)
                    } finally {
                        collectorA.cancel()
                    }
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun inactiveChatRevocationEvictsAffectedCatalogAndPreviewsWhileRetainingOtherChats() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            val loadingStarted = CountDownLatch(1)
            val releaseLoading = CountDownLatch(1)
            try {
                ChatListApiFixture().use { api ->
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        val path = url.encodedPath
                        when {
                            path == "/api/artifacts/catalog" -> {
                                val threadId = checkNotNull(url.queryParameter("chatThreadId"))
                                jsonResponse(singleCatalog("art-$threadId"))
                            }
                            path == "/api/artifacts/catalog/art-a" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-a",
                                        title = "Chat A note",
                                        sourceChatId = CHAT_PERSONAL,
                                        fileUrl =
                                            api.server.url("/artifact-bytes/art-a").toString(),
                                    ),
                                )
                            path == "/api/artifacts/catalog/art-unknown" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-unknown",
                                        title = "Unknown source note",
                                        sourceChatId = null,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-unknown")
                                                .toString(),
                                    ),
                                )
                            path == "/api/artifacts/catalog/art-b" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-b",
                                        title = "Chat B note",
                                        sourceChatId = CHAT_IN_PROJECT,
                                        fileUrl =
                                            api.server.url("/artifact-bytes/art-b").toString(),
                                    ),
                                )
                            path == "/api/artifacts/catalog/art-b-unknown" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-b-unknown",
                                        title = "Chat B unknown source note",
                                        sourceChatId = null,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-b-unknown")
                                                .toString(),
                                    ),
                                )
                            path == "/api/artifacts/catalog/art-b-loading" -> {
                                loadingStarted.countDown()
                                check(releaseLoading.await(8, TimeUnit.SECONDS))
                                jsonResponse(
                                    fileDetail(
                                        id = "art-b-loading",
                                        title = "Chat B loading note",
                                        sourceChatId = CHAT_IN_PROJECT,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-b-loading")
                                                .toString(),
                                    ),
                                )
                            }
                            path.startsWith("/artifact-bytes/") -> {
                                val id = path.removePrefix("/artifact-bytes/")
                                MockResponse().setBody("Body $id")
                            }
                            path.endsWith("/relations/children") -> jsonResponse("""{"items":[]}""")
                            path.endsWith("/relations/communications") ->
                                jsonResponse("""{"items":[]}""")
                            else -> null
                        }
                    }

                    val unavailable = MutableStateFlow<Set<String>>(emptySet())
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailable,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    val queryA = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    val queryB = ArtifactQuery(chatThreadId = CHAT_IN_PROJECT)

                    // Populate Chat A catalog, art-a, and unknown-source preview, then switch to
                    // Chat B and art-b.
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }
                    model.select("art-a", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-a").first { it?.content is ArtifactContent.Text }
                    model.select("art-unknown")
                    model.observePreview("art-unknown").first {
                        it?.content is ArtifactContent.Text
                    }

                    model.query(queryB, debounce = false)
                    model.observeCatalog(queryB).first { it.page != null && it.reading == null }
                    model.select("art-b", sourceChatId = CHAT_IN_PROJECT)
                    model.observePreview("art-b").first { it?.content is ArtifactContent.Text }

                    val catalogA = mutableListOf<ArtifactCatalogState>()
                    val catalogB = mutableListOf<ArtifactCatalogState>()
                    val previewA = mutableListOf<ArtifactPreviewState?>()
                    val previewUnknown = mutableListOf<ArtifactPreviewState?>()
                    val previewB = mutableListOf<ArtifactPreviewState?>()
                    val previewUnloaded = mutableListOf<ArtifactPreviewState?>()
                    val jobs =
                        listOf(
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observeCatalog(queryA).collect { catalogA += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observeCatalog(queryB).collect { catalogB += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observePreview("art-a").collect { previewA += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observePreview("art-unknown").collect { previewUnknown += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observePreview("art-b").collect { previewB += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observePreview("unloaded-other").collect {
                                    previewUnloaded += it
                                }
                            },
                        )
                    try {
                        // Revoke inactive Chat A while Chat B catalog & preview are active.
                        unavailable.value = setOf(CHAT_PERSONAL)
                        runCurrent()

                        assertEquals(
                            ArtifactCatalogFailure.ChatUnavailable,
                            catalogA.last().failedRead,
                        )
                        assertNull(catalogA.last().catalog)
                        assertNull(catalogA.last().relatedChats.confirmed)
                        assertNull(catalogA.last().workflows.confirmed)

                        assertEquals(ArtifactProblem.Missing, previewA.last()?.problem)
                        assertNull(previewA.last()?.content)
                        assertEquals(ArtifactProblem.Missing, previewUnknown.last()?.problem)
                        assertNull(previewUnknown.last()?.content)
                        assertNull(previewUnloaded.last())

                        // Chat B catalog and confirmed Chat B preview remain completely intact.
                        assertNull(catalogB.last().failedRead)
                        assertEquals(
                            listOf("art-$CHAT_IN_PROJECT"),
                            catalogB.last().page?.items?.map { it.id },
                        )
                        assertNull(previewB.last()?.problem)
                        assertEquals(
                            "Body art-b",
                            (previewB.last()?.content as? ArtifactContent.Text)?.rendered?.text,
                        )

                        // An active loading preview in Chat B (info == null) must NOT be killed
                        // when an unrelated Chat C becomes unavailable.
                        model.select("art-b-loading", sourceChatId = CHAT_IN_PROJECT)
                        runCurrent()
                        check(loadingStarted.await(8, TimeUnit.SECONDS))
                        unavailable.value = setOf(CHAT_PERSONAL, "chat-c")
                        runCurrent()
                        assertNull(model.observePreview("art-b-loading").value?.problem)
                        releaseLoading.countDown()
                        val loaded =
                            model.observePreview("art-b-loading").first {
                                it?.content is ArtifactContent.Text
                            }
                        assertEquals(
                            "Body art-b-loading",
                            (loaded?.content as? ArtifactContent.Text)?.rendered?.text,
                        )

                        // An active loaded preview in Chat B with unknown sourceChatId must stay
                        // cached in `previews` when an unrelated chat becomes unavailable.
                        model.select("art-b-unknown", sourceChatId = CHAT_IN_PROJECT)
                        model.observePreview("art-b-unknown").first {
                            it?.content is ArtifactContent.Text
                        }
                        unavailable.value = setOf(CHAT_PERSONAL, "chat-c", "chat-d")
                        runCurrent()
                        assertNull(model.observePreview("art-b-unknown").value?.problem)
                        model.select("art-b", sourceChatId = CHAT_IN_PROJECT)
                        assertEquals(
                            "Body art-b-unknown",
                            (model.observePreview("art-b-unknown").value?.content
                                    as? ArtifactContent.Text)
                                ?.rendered
                                ?.text,
                        )

                        // Recovery removes Chat A from unavailableThreads and allows reopening.
                        unavailable.value = emptySet()
                        runCurrent()
                        assertNull(catalogA.last().failedRead)
                        model.query(queryA, debounce = false)
                        val reopened =
                            model.observeCatalog(queryA).first {
                                it.page != null && it.reading == null
                            }
                        assertEquals(
                            listOf("art-$CHAT_PERSONAL"),
                            reopened.page?.items?.map { it.id },
                        )

                        // Active Chat A catalog also automatically reloads when recovering from
                        // ChatUnavailable while visible in foreground.
                        unavailable.value = setOf(CHAT_PERSONAL)
                        runCurrent()
                        assertEquals(
                            ArtifactCatalogFailure.ChatUnavailable,
                            catalogA.last().failedRead,
                        )
                        unavailable.value = emptySet()
                        val reloadedActive =
                            model.observeCatalog(queryA).first {
                                it.page != null && it.reading == null
                            }
                        assertEquals(
                            listOf("art-$CHAT_PERSONAL"),
                            reloadedActive.page?.items?.map { it.id },
                        )
                    } finally {
                        jobs.forEach { it.cancel() }
                    }
                    model.setActive(false)
                }
            } finally {
                releaseLoading.countDown()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun workspaceDenialNotifiesAllMountedAndResubscribedObserversAndClearResets() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        val path = url.encodedPath
                        when {
                            path == "/api/artifacts/catalog" -> {
                                val kind = url.queryParameter("kind") ?: "all"
                                jsonResponse(singleCatalog("art-$kind"))
                            }
                            path.startsWith("/api/artifacts/catalog/") -> {
                                val id = path.removePrefix("/api/artifacts/catalog/")
                                jsonResponse(
                                    fileDetail(
                                        id = id,
                                        title = "Title $id",
                                        sourceChatId = null,
                                        fileUrl = api.server.url("/artifact-bytes/$id").toString(),
                                    ),
                                )
                            }
                            path.startsWith("/artifact-bytes/") -> MockResponse().setBody("content")
                            else -> null
                        }
                    }
                    val model =
                        ArtifactCatalogModel(api.service.artifacts) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    val all = ArtifactQuery(ArtifactFilter.All)
                    val files = ArtifactQuery(ArtifactFilter.Files)
                    val images = ArtifactQuery(ArtifactFilter.Images)
                    model.setActive(true, all)
                    model.observeCatalog(all).first { it.page != null && it.reading == null }
                    model.select("art-all")
                    model.observePreview("art-all").first { it?.content is ArtifactContent.Text }
                    model.query(files, debounce = false)
                    model.observeCatalog(files).first { it.page != null && it.reading == null }
                    model.select("art-file")
                    model.observePreview("art-file").first { it?.content is ArtifactContent.Text }

                    val allCatalog = mutableListOf<ArtifactCatalogState>()
                    val filesCatalog = mutableListOf<ArtifactCatalogState>()
                    val allPreview = mutableListOf<ArtifactPreviewState?>()
                    val filePreview = mutableListOf<ArtifactPreviewState?>()
                    val jobs =
                        listOf(
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observeCatalog(all).collect { allCatalog += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observeCatalog(files).collect { filesCatalog += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observePreview("art-all").collect { allPreview += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observePreview("art-file").collect { filePreview += it }
                            },
                        )
                    try {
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

                        // Unmounted queries subscribed after denial also observe Denied
                        // immediately.
                        assertEquals(
                            ArtifactCatalogFailure.Denied,
                            model.observeCatalog(images).value.failedRead,
                        )
                        assertEquals(
                            ArtifactProblem.Denied,
                            model.observePreview("unmounted-art").value?.problem,
                        )

                        // A preview loaded after workspace denial is not poisoned back to Denied
                        // once it leaves the active preview slot.
                        model.select("art-after-denial")
                        model.observePreview("art-after-denial").first {
                            it?.content is ArtifactContent.Text
                        }
                        model.select("art-after-denial-2")
                        model.observePreview("art-after-denial-2").first {
                            it?.content is ArtifactContent.Text
                        }
                        assertNotNull(model.observePreview("art-after-denial").value?.content)
                        assertNull(model.observePreview("art-after-denial").value?.problem)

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
                        assertNull(model.state.value.catalog)
                        assertNull(model.state.value.preview)
                        assertNull(model.state.value.failedRead)
                    } finally {
                        jobs.forEach { it.cancel() }
                    }
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun catalogObserverIgnoresPreviewAndSaveMutations() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = ArtifactApiFixture(api).apply { install() }
                    val model =
                        ArtifactCatalogModel(api.service.artifacts) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    val all = ArtifactQuery(ArtifactFilter.All)
                    model.setActive(true, all)
                    model.observeCatalog(all).first { it.page != null && it.reading == null }

                    val emissions = mutableListOf<ArtifactCatalogState>()
                    val collector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observeCatalog(all).collect { emissions += it }
                        }
                    try {
                        runCurrent()
                        val baseline = emissions.size
                        assertNull(emissions.last().preview)
                        assertTrue(emissions.last().adjacentPreviews.isEmpty())
                        assertNull(emissions.last().saveResult)

                        val saved = ByteArrayOutputStream()
                        model.select(fixture.checklist.id)
                        model.observePreview(fixture.checklist.id).first {
                            it?.content is ArtifactContent.Text
                        }
                        model.expectSaveConfirmation(fixture.checklist.id)
                        model.save(fixture.checklist.id) { saved }
                        model.saveResult.first {
                            it == (fixture.checklist.id to ArtifactSaveResult.Saved)
                        }
                        assertEquals(fixture.checklistBody, saved.toString(Charsets.UTF_8.name()))
                        model.select(fixture.summary.id)
                        model.observePreview(fixture.summary.id).first {
                            it?.content is ArtifactContent.Text
                        }
                        runCurrent()

                        assertEquals(baseline, emissions.size)
                        assertNull(model.observeCatalog(all).value.preview)
                        assertNull(model.observeCatalog(all).value.saveResult)
                    } finally {
                        collector.cancel()
                    }
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun reselectingSamePreviewInAnotherChatUpdatesSourceContextAndReloadsAfterEviction() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    api.commandResponse = { request ->
                        val path = checkNotNull(request.requestUrl).encodedPath
                        when {
                            path == "/api/artifacts/catalog/art-shared" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-shared",
                                        title = "Shared note",
                                        sourceChatId = null,
                                        fileUrl =
                                            api.server.url("/artifact-bytes/art-shared").toString(),
                                    ),
                                )
                            path == "/artifact-bytes/art-shared" ->
                                MockResponse().setBody("Shared body")
                            else -> null
                        }
                    }
                    val unavailable = MutableStateFlow<Set<String>>(emptySet())
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailable,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    model.setActive(true, showCatalog = false)
                    model.select("art-shared", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-shared").first { it?.content is ArtifactContent.Text }

                    // Re-open the same preview ID from Chat B without an intermediate select(null).
                    model.select("art-shared", sourceChatId = CHAT_IN_PROJECT)
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertNull(model.observePreview("art-shared").value?.problem)
                    assertNotNull(model.observePreview("art-shared").value?.content)

                    // Evicting Chat B now evicts Chat B's active preview.
                    unavailable.value = setOf(CHAT_PERSONAL, CHAT_IN_PROJECT)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-shared").value?.problem,
                    )
                    assertNull(model.observePreview("art-shared").value?.content)

                    // Re-selecting the same preview ID from a healthy chat reloads it.
                    model.select("art-shared", sourceChatId = "chat-c")
                    val reloaded =
                        model.observePreview("art-shared").first {
                            it?.content is ArtifactContent.Text
                        }
                    assertNull(reloaded?.problem)
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun evictedChatSequenceBlocksNeighborReadsAndPreservesMissingAcrossResubscription() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val detailRequests = CopyOnWriteArrayList<String>()
                    val catalogRequests = CopyOnWriteArrayList<String>()
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        val path = url.encodedPath
                        when {
                            path == "/api/artifacts/catalog" -> {
                                catalogRequests += url.queryParameter("cursor").orEmpty()
                                jsonResponse(singleCatalog("seq-3"))
                            }
                            path == "/api/artifacts/catalog/art-fail" ->
                                MockResponse().setResponseCode(400)
                            path.startsWith("/api/artifacts/catalog/") -> {
                                val id = path.removePrefix("/api/artifacts/catalog/")
                                detailRequests += id
                                val sourceChat =
                                    if (id == "art-b") CHAT_IN_PROJECT else CHAT_PERSONAL
                                jsonResponse(
                                    fileDetail(
                                        id = id,
                                        title = "Doc $id",
                                        sourceChatId = sourceChat,
                                        fileUrl = api.server.url("/artifact-bytes/$id").toString(),
                                    ),
                                )
                            }
                            path.startsWith("/artifact-bytes/") -> MockResponse().setBody("content")
                            else -> null
                        }
                    }
                    val unavailable = MutableStateFlow<Set<String>>(emptySet())
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailable,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    // 1. Sequence preview with catalogVisible = false: evicting Chat A prevents
                    // prepareNeighbors, loadPreviewEdge, and readPreview from refetching or
                    // overwriting Missing.
                    val firstItem = ArtifactItem("seq-1", "Seq 1", ArtifactKind.File, null)
                    val secondItem = ArtifactItem("seq-2", "Seq 2", ArtifactKind.File, null)
                    val visit =
                        ArtifactPreviewVisit(
                            threadId = CHAT_PERSONAL,
                            entries =
                                listOf(
                                    ArtifactPreviewEntry("seq-1", "Seq 1", item = firstItem),
                                    ArtifactPreviewEntry("seq-2", "Seq 2", item = secondItem),
                                ),
                            start = 0,
                            query = ArtifactQuery(chatThreadId = CHAT_PERSONAL),
                            cursor = "page-2",
                        )
                    model.setActive(true, showCatalog = false)
                    model.showArtifactVisit(visit)
                    model.select("seq-1", firstItem, sourceChatId = CHAT_PERSONAL)
                    model.observePreview("seq-1").first { it?.content is ArtifactContent.Text }
                    model.prepareNeighbors(visit, 0, ready = true)
                    model.observePreview("seq-2").first { it?.content is ArtifactContent.Text }

                    val seq2States = mutableListOf<ArtifactPreviewState?>()
                    val seq2Collector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview("seq-2").collect { seq2States += it }
                        }
                    try {
                        unavailable.value = setOf(CHAT_PERSONAL)
                        runCurrent()
                        assertEquals(
                            ArtifactProblem.Missing,
                            model.observePreview("seq-1").value?.problem,
                        )
                        assertEquals(ArtifactProblem.Missing, seq2States.last()?.problem)

                        val detailsBefore = detailRequests.size
                        val catalogsBefore = catalogRequests.size
                        model.prepareNeighbors(visit, 0, ready = true)
                        model.loadPreviewEdge(visit)
                        model.select("seq-2", secondItem, sourceChatId = CHAT_PERSONAL)
                        runCurrent()

                        assertEquals(detailsBefore, detailRequests.size)
                        assertEquals(catalogsBefore, catalogRequests.size)
                        assertEquals(ArtifactProblem.Missing, seq2States.last()?.problem)
                    } finally {
                        seq2Collector.cancel()
                    }

                    // 2. Unsubscribed preview evicted by chat loss returns Missing upon
                    // resubscription, and a mounted preview with a transient/non-revoked error
                    // is evicted to Missing; both clear on thread recovery.
                    unavailable.value = emptySet()
                    runCurrent()
                    model.showArtifactVisit(null)
                    model.select("art-unsub", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-unsub").first { it?.content is ArtifactContent.Text }
                    model.select(
                        "art-fail",
                        ArtifactItem("art-fail", "Fail", ArtifactKind.File, null),
                        sourceChatId = CHAT_PERSONAL,
                    )
                    model.observePreview("art-fail").first {
                        it?.problem == ArtifactProblem.Unavailable
                    }

                    val failedStates = mutableListOf<ArtifactPreviewState?>()
                    val failedCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview("art-fail").collect { failedStates += it }
                        }
                    try {
                        runCurrent()
                        model.select("art-b", sourceChatId = CHAT_IN_PROJECT)
                        model.observePreview("art-b").first { it?.content is ArtifactContent.Text }
                        runCurrent()
                        assertEquals(ArtifactProblem.Unavailable, failedStates.last()?.problem)

                        unavailable.value = setOf(CHAT_PERSONAL)
                        runCurrent()

                        assertEquals(
                            ArtifactProblem.Missing,
                            model.observePreview("art-unsub").value?.problem,
                        )
                        assertEquals(ArtifactProblem.Missing, failedStates.last()?.problem)
                        assertNull(failedStates.last()?.item)

                        unavailable.value = emptySet()
                        runCurrent()
                        assertNull(model.observePreview("art-unsub").value)
                        assertNull(failedStates.last())
                    } finally {
                        failedCollector.cancel()
                    }
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun reenteringHubOnDifferentFilterClearsExpiredPreviousCatalogForMountedObserver() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        if (url.encodedPath == "/api/artifacts/catalog") {
                            val kind = url.queryParameter("kind") ?: "all"
                            jsonResponse(singleCatalog("art-$kind"))
                        } else null
                    }
                    val clock = TestTimeSource()
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            snapshotClock = clock,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    val all = ArtifactQuery(ArtifactFilter.All)
                    val files = ArtifactQuery(ArtifactFilter.Files)
                    model.setActive(true, all)
                    model.observeCatalog(all).first { it.page != null && it.reading == null }
                    model.setActive(false)
                    clock += 10.minutes

                    val allStates = mutableListOf<ArtifactCatalogState>()
                    val collector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observeCatalog(all).collect { allStates += it }
                        }
                    try {
                        model.setActive(true, files)
                        model.observeCatalog(files).first { it.page != null && it.reading == null }
                        runCurrent()
                        assertNull(allStates.last().catalog)
                    } finally {
                        collector.cancel()
                    }
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun successfulCatalogReadReconcilesMountedDeniedAndMissingObservers() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    var chatPersonalStatus = 200
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when {
                            url.encodedPath == "/api/artifacts/catalog" -> {
                                val threadId = url.queryParameter("chatThreadId")
                                if (threadId == CHAT_PERSONAL && chatPersonalStatus != 200) {
                                    MockResponse().setResponseCode(chatPersonalStatus)
                                } else {
                                    jsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                                }
                            }
                            url.encodedPath == "/api/artifacts/catalog/art-personal" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-personal",
                                        title = "Personal File",
                                        sourceChatId = CHAT_PERSONAL,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-personal.md")
                                                .toString(),
                                    ),
                                )
                            url.encodedPath == "/api/artifacts/catalog/art-project" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-project",
                                        title = "Project File",
                                        sourceChatId = CHAT_IN_PROJECT,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-project.md")
                                                .toString(),
                                    ),
                                )
                            url.encodedPath.startsWith("/artifact-bytes/") ->
                                MockResponse().setBody("# Content")
                            else -> null
                        }
                    }
                    val unavailable = MutableStateFlow<Set<String>>(emptySet())
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailable,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    val queryA = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    val queryB = ArtifactQuery(chatThreadId = CHAT_IN_PROJECT)
                    val queryAll = ArtifactQuery(ArtifactFilter.All)

                    // 1. Recovering from a 404 chat catalog read clears mounted Missing preview
                    // observers evicted by that chat catalog.
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }
                    model.select(null)

                    val previewAStates = mutableListOf<ArtifactPreviewState?>()
                    val previewACollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview("art-personal").collect { previewAStates += it }
                        }
                    try {
                        runCurrent()
                        chatPersonalStatus = 404
                        model.setActive(false)
                        model.setActive(true, queryA)
                        model.observeCatalog(queryA).first {
                            it.failedRead == ArtifactCatalogFailure.Missing
                        }
                        runCurrent()
                        assertEquals(ArtifactProblem.Missing, previewAStates.last()?.problem)

                        chatPersonalStatus = 200
                        model.setActive(false)
                        model.setActive(true, queryA)
                        model.observeCatalog(queryA).first {
                            it.page != null && it.reading == null && it.failedRead == null
                        }
                        runCurrent()
                        assertNull(previewAStates.last())
                    } finally {
                        previewACollector.cancel()
                    }

                    // 2. Recovering from workspace-wide denial clears mounted Denied catalog and
                    // preview observers while preserving unrelated unavailable-chat failures.
                    model.select("art-project", sourceChatId = CHAT_IN_PROJECT)
                    model.observePreview("art-project").first {
                        it?.content is ArtifactContent.Text
                    }
                    model.select(null)
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()

                    val queryAStates = mutableListOf<ArtifactCatalogState>()
                    val queryAllStates = mutableListOf<ArtifactCatalogState>()
                    val previewBStates = mutableListOf<ArtifactPreviewState?>()
                    val collectors =
                        listOf(
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observeCatalog(queryA).collect { queryAStates += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observeCatalog(queryAll).collect { queryAllStates += it }
                            },
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                model.observePreview("art-project").collect { previewBStates += it }
                            },
                        )
                    try {
                        runCurrent()
                        model.evictDeniedCatalogs()
                        runCurrent()
                        assertEquals(
                            ArtifactCatalogFailure.Denied,
                            queryAStates.last().failedRead,
                        )
                        assertEquals(
                            ArtifactCatalogFailure.Denied,
                            queryAllStates.last().failedRead,
                        )
                        assertEquals(ArtifactProblem.Denied, previewBStates.last()?.problem)

                        model.query(queryB, debounce = false)
                        model.observeCatalog(queryB).first {
                            it.page != null && it.reading == null && it.failedRead == null
                        }
                        runCurrent()

                        assertEquals(
                            ArtifactCatalogFailure.ChatUnavailable,
                            queryAStates.last().failedRead,
                        )
                        assertNull(queryAllStates.last().failedRead)
                        assertNull(previewBStates.last())
                    } finally {
                        collectors.forEach { it.cancel() }
                    }
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    private fun singleCatalog(id: String): String =
        """{"artifacts":[{"id":"$id","title":"Artifact $id","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}],"nextCursor":null}"""

    private fun fileDetail(
        id: String,
        title: String,
        sourceChatId: String?,
        fileUrl: String,
    ): String {
        val source = sourceChatId?.let { """"$it"""" } ?: "null"
        return """{"id":"$id","title":"$title","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":$source,"file":{"id":"$id","filename":"$id.md","contentType":"text/markdown","size":40,"url":"$fileUrl","previewImageUrl":null}}"""
    }
}
