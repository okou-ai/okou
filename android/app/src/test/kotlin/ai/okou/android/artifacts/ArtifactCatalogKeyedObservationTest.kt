package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatChanges
import ai.okou.android.jsonResponse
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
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

                        assertNull(previewA.last())
                        assertNull(previewUnknown.last())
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
                            (previewB.last()?.content as? ArtifactContent.Text)?.text,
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
                            (loaded?.content as? ArtifactContent.Text)?.text,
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
                        assertNull(model.observePreview("art-after-denial-2").value)
                        assertNull(model.saveResult.value)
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

                        val saved = ByteArrayOutputStream()
                        model.select(fixture.checklist.id)
                        model.observePreview(fixture.checklist.id).first {
                            it?.content is ArtifactContent.Text
                        }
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
                    model.previewStore.prepareNeighbors(visit, 0, ready = true)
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
                        assertNull(seq2States.last())

                        val detailsBefore = detailRequests.size
                        val catalogsBefore = catalogRequests.size
                        model.previewStore.prepareNeighbors(visit, 0, ready = true)
                        model.previewStore.loadPreviewEdge(visit)
                        model.select("seq-2", secondItem, sourceChatId = CHAT_PERSONAL)
                        runCurrent()

                        assertEquals(detailsBefore, detailRequests.size)
                        assertEquals(catalogsBefore, catalogRequests.size)
                        assertEquals(ArtifactProblem.Missing, seq2States.last()?.problem)
                    } finally {
                        seq2Collector.cancel()
                    }

                    // 2. Inactive cached preview is evicted to null by chat loss and fails closed
                    // on re-selection while unavailable; an active preview with a non-revoked error
                    // transitions to fail-closed Missing with item cleared.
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
                        assertEquals(ArtifactProblem.Unavailable, failedStates.last()?.problem)

                        unavailable.value = setOf(CHAT_PERSONAL)
                        runCurrent()

                        assertNull(model.observePreview("art-unsub").value)
                        assertEquals(ArtifactProblem.Missing, failedStates.last()?.problem)
                        assertNull(failedStates.last()?.item)

                        val unsubRequestsBefore = detailRequests.count { it == "art-unsub" }
                        model.select("art-unsub", sourceChatId = CHAT_PERSONAL)
                        runCurrent()
                        assertEquals(
                            ArtifactProblem.Missing,
                            model.observePreview("art-unsub").value?.problem,
                        )
                        assertEquals(
                            unsubRequestsBefore,
                            detailRequests.count { it == "art-unsub" },
                        )

                        unavailable.value = emptySet()
                        runCurrent()
                        model.select("art-unsub", sourceChatId = CHAT_PERSONAL)
                        model.observePreview("art-unsub").first {
                            it?.content is ArtifactContent.Text && it.problem == null
                        }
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

                    // 1. A 404 chat catalog read evicts inactive cached previews for that chat to
                    // null, and a subsequent 200 catalog read restores catalog access.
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
                        assertNull(previewAStates.last())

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

    @Test
    fun keyedPreviewLinkEditorsEvictOnUnavailableChatAndPreserveSharedCacheOnChildClear() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            val childOwners = ViewModelStore()
            val siblingOwners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val cachedId = "10000000-1000-4000-8000-000000000202"
                    val healthyId = "10000000-1000-4000-8000-000000000203"
                    val directId = "10000000-1000-4000-8000-000000000205"
                    val sitePreviewRequests = CopyOnWriteArrayList<String>()
                    val sitesBySlug =
                        mapOf(
                            "cached-a" to cachedId,
                            "healthy-b" to healthyId,
                            "direct-unavail" to directId,
                        )
                    val slugsById = sitesBySlug.entries.associate { (slug, id) -> id to slug }
                    api.commandResponse = { request ->
                        val path = checkNotNull(request.requestUrl).encodedPath
                        when {
                            path == "/api/artifacts/catalog/$cachedId" ->
                                jsonResponse(
                                    websiteDetail(
                                        id = cachedId,
                                        title = "Cached Site A",
                                        sourceChatId = CHAT_PERSONAL,
                                        slug = "cached-a",
                                    ),
                                )
                            path == "/api/artifacts/catalog/$healthyId" ->
                                jsonResponse(
                                    websiteDetail(
                                        id = healthyId,
                                        title = "Healthy Site B",
                                        sourceChatId = CHAT_IN_PROJECT,
                                        slug = "healthy-b",
                                    ),
                                )
                            path.startsWith("/api/host/sites/") && path.endsWith("/url") -> {
                                val slug =
                                    path.removePrefix("/api/host/sites/").removeSuffix("/url")
                                val siteId = checkNotNull(sitesBySlug[slug])
                                jsonResponse(
                                    """{"siteId":"$siteId","artifactId":"$siteId","publicSlug":"$slug","url":"https://$slug.okou.app/","isActive":true,"effectiveUrl":"https://$slug.okou.app/"}""",
                                )
                            }
                            path.startsWith("/api/host/sites/") && path.endsWith("/preview") -> {
                                sitePreviewRequests += path
                                MockResponse().setResponseCode(500)
                            }
                            path.startsWith("/api/artifacts/") && path.endsWith("/visibility") -> {
                                val id =
                                    path.removePrefix("/api/artifacts/").removeSuffix("/visibility")
                                val slug = checkNotNull(slugsById[id])
                                val address = "https://$slug.okou.app/"
                                jsonResponse(
                                    """{"artifactId":"$id","kind":"hosted-site","visibility":"public","audienceRole":"viewer","ownerUrl":"$address","shareUrl":"$address","shortUrl":"$address","organization":{"id":"org","name":"Launch team"}}""",
                                )
                            }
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

                    // 1. Load cached-a (stays in `previews` LRU) and healthy-b (active).
                    model.select(cachedId, sourceChatId = CHAT_PERSONAL)
                    val cachedPreview =
                        model.observePreview(cachedId).first {
                            it?.content is ArtifactContent.WebsiteCover
                        }
                    val cachedSource = checkNotNull(cachedPreview?.linkSource)

                    model.select(healthyId, sourceChatId = CHAT_IN_PROJECT)
                    val healthyPreview =
                        model.observePreview(healthyId).first {
                            it?.content is ArtifactContent.WebsiteCover
                        }
                    val healthySource = checkNotNull(healthyPreview?.linkSource)

                    val cachedEditor = model.linkEditor(cachedSource)
                    val healthyEditor = model.linkEditor(healthySource)
                    cachedEditor.refresh()
                    healthyEditor.refresh()
                    cachedEditor.state.first { it.phase == ArtifactLinkPhase.Ready }
                    healthyEditor.state.first { it.phase == ArtifactLinkPhase.Ready }

                    // Evicting inactive Chat A invalidates cached Chat A's link editor while
                    // leaving healthy Chat B's link editor intact.
                    unavailable.value = setOf(CHAT_PERSONAL)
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
                        ArtifactLinkSource.Website(
                            "https://direct-unavail.okou.app/".toHttpUrl(),
                        )
                    val directEditor = model.linkEditor(directSource)
                    directEditor.refresh()
                    directEditor.state.first { it.phase == ArtifactLinkPhase.Ready }

                    val directUrl = "https://direct-unavail.okou.app/report"
                    model.select(directUrl, sourceChatId = CHAT_PERSONAL)
                    runCurrent()

                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview(directUrl).value?.problem,
                    )
                    assertTrue(sitePreviewRequests.isEmpty())
                    assertEquals(ArtifactLinkPhase.Idle, directEditor.state.value.phase)
                    assertNull(directEditor.state.value.usable)
                    assertNotSame(directEditor, model.linkEditor(directSource))

                    // 3. Clearing a borrowing child model does not clear the shared link cache,
                    // while clearing the owning model clears it.
                    val child =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            sharedInlineImages = model.inlineImages,
                            sharedLinkEditors = model.linkEditors,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    val sibling =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            sharedInlineImages = model.inlineImages,
                            sharedLinkEditors = model.linkEditors,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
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
                }
            } finally {
                childOwners.clear()
                siblingOwners.clear()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun activeAndFailClosedEvictedPreviewsRecoverAcrossForegroundPausedAndInactiveStates() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val detailRequests = CopyOnWriteArrayList<String>()
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when {
                            url.encodedPath == "/api/artifacts/catalog" -> {
                                val threadId = url.queryParameter("chatThreadId")
                                jsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                            }
                            url.encodedPath.startsWith("/api/artifacts/catalog/") -> {
                                val id = url.encodedPath.removePrefix("/api/artifacts/catalog/")
                                detailRequests += id
                                val sourceChatId = if (id == "art-shared") null else CHAT_PERSONAL
                                jsonResponse(
                                    fileDetail(
                                        id = id,
                                        title = "File $id",
                                        sourceChatId = sourceChatId,
                                        fileUrl =
                                            api.server.url("/artifact-bytes/$id.md").toString(),
                                    ),
                                )
                            }
                            url.encodedPath.startsWith("/artifact-bytes/") ->
                                MockResponse().setBody("# Recovered")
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
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }

                    // 1. Active foreground preview reloads on explicit resume/reselect once its
                    // chat recovers.
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )

                    unavailable.value = emptySet()
                    runCurrent()
                    model.pause()
                    model.resume()
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }

                    // 2. Active paused preview does not hit the network while paused and reloads
                    // once resumed.
                    model.pause()
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    val requestsWhilePaused = detailRequests.count { it == "art-personal" }
                    unavailable.value = emptySet()
                    runCurrent()
                    assertEquals(
                        requestsWhilePaused,
                        detailRequests.count { it == "art-personal" },
                    )

                    model.resume()
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }
                    assertTrue(detailRequests.count { it == "art-personal" } > requestsWhilePaused)

                    // 3. Inactive preview evicted without select(null) allows re-selecting the same
                    // artifact ID once its chat recovers and the model becomes active again.
                    val inactiveStates = mutableListOf<ArtifactPreviewState?>()
                    val inactiveCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview("art-personal").collect { inactiveStates += it }
                        }
                    try {
                        unavailable.value = setOf(CHAT_PERSONAL)
                        runCurrent()
                        assertEquals(ArtifactProblem.Missing, inactiveStates.last()?.problem)
                        model.setActive(false)
                        unavailable.value = emptySet()
                        runCurrent()

                        model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                        model.setActive(true, showCatalog = false)
                        model.observePreview("art-personal").first {
                            it?.content is ArtifactContent.Text && it.problem == null
                        }
                    } finally {
                        inactiveCollector.cancel()
                    }

                    // 4. Fail-closed readPreview clears on select(null) and reloads on explicit
                    // re-selection once the chat becomes available again.
                    model.select(null)
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()

                    model.select("art-uncached-1", sourceChatId = CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-uncached-1").value?.problem,
                    )
                    assertEquals(0, detailRequests.count { it == "art-uncached-1" })

                    val failClosedInactiveStates = mutableListOf<ArtifactPreviewState?>()
                    val failClosedCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview("art-uncached-1").collect {
                                failClosedInactiveStates += it
                            }
                        }
                    try {
                        model.select(null)
                        runCurrent()
                        assertNull(failClosedInactiveStates.last())

                        model.select("art-uncached-2", sourceChatId = CHAT_PERSONAL)
                        runCurrent()
                        assertEquals(
                            ArtifactProblem.Missing,
                            model.observePreview("art-uncached-2").value?.problem,
                        )
                        assertEquals(0, detailRequests.count { it == "art-uncached-2" })

                        unavailable.value = emptySet()
                        runCurrent()
                        model.select("art-uncached-2", sourceChatId = CHAT_PERSONAL)
                        model.observePreview("art-uncached-2").first {
                            it?.content is ArtifactContent.Text && it.problem == null
                        }
                        assertEquals(1, detailRequests.count { it == "art-uncached-2" })
                    } finally {
                        failClosedCollector.cancel()
                    }

                    // 5. Re-selecting the same artifact ID from a healthy chat reloads even when
                    // the earlier selection inherited chat context from the active catalog query.
                    model.select(null)
                    model.setActive(false)
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }
                    model.select("art-shared")
                    model.observePreview("art-shared").first {
                        it?.content is ArtifactContent.Text
                    }
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-shared").value?.problem,
                    )
                    model.select("art-shared", sourceChatId = CHAT_IN_PROJECT)
                    model.observePreview("art-shared").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun workspaceDenialRecoveryReloadsActivePreviewAndDemotesUnavailableChatPreviewsToMissing() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val detailRequests = CopyOnWriteArrayList<String>()
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when {
                            url.encodedPath == "/api/artifacts/catalog" -> {
                                val threadId = url.queryParameter("chatThreadId")
                                jsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                            }
                            url.encodedPath == "/api/artifacts/catalog/art-personal" -> {
                                detailRequests += "art-personal"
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
                            }
                            url.encodedPath == "/api/artifacts/catalog/art-project" -> {
                                detailRequests += "art-project"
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
                            }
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

                    // 1. Healthy active preview reloads on explicit resume after workspace denial
                    // recovery while an inactive preview from an unavailable chat evicts to null,
                    // shows Denied during workspace denial, and clears back to null on recovery.
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }
                    model.select(null)
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()

                    model.query(queryB, debounce = false)
                    model.observeCatalog(queryB).first { it.page != null && it.reading == null }
                    model.select("art-project", sourceChatId = CHAT_IN_PROJECT)
                    model.observePreview("art-project").first {
                        it?.content is ArtifactContent.Text
                    }

                    val personalStates = mutableListOf<ArtifactPreviewState?>()
                    val personalCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview("art-personal").collect { personalStates += it }
                        }
                    try {
                        runCurrent()
                        assertNull(personalStates.last())

                        model.evictDeniedCatalogs()
                        runCurrent()
                        assertEquals(ArtifactProblem.Denied, personalStates.last()?.problem)
                        assertEquals(
                            ArtifactProblem.Denied,
                            model.observePreview("art-project").value?.problem,
                        )

                        val personalRequestsBeforeRecovery = detailRequests.count {
                            it == "art-personal"
                        }
                        model.query(queryAll, debounce = false)
                        model.observeCatalog(queryAll).first {
                            it.page != null && it.reading == null && it.failedRead == null
                        }
                        runCurrent()
                        assertNull(personalStates.last())
                        assertEquals(
                            personalRequestsBeforeRecovery,
                            detailRequests.count { it == "art-personal" },
                        )

                        model.pause()
                        model.resume()
                        model.observePreview("art-project").first {
                            it?.content is ArtifactContent.Text && it.problem == null
                        }

                        unavailable.value = emptySet()
                        runCurrent()
                        assertNull(personalStates.last())
                    } finally {
                        personalCollector.cancel()
                    }

                    // 2. Active preview belonging to a still-unavailable chat transitions Denied ->
                    // Missing without hitting the network when workspace denial clears, and reloads
                    // on explicit resume once its chat recovers.
                    model.select(null)
                    model.query(queryA, debounce = false)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }

                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )

                    model.evictDeniedCatalogs()
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-personal").value?.problem,
                    )

                    val requestsBeforeWorkspaceRecovery = detailRequests.count {
                        it == "art-personal"
                    }
                    model.query(queryB, debounce = false)
                    model.observeCatalog(queryB).first {
                        it.page != null && it.reading == null && it.failedRead == null
                    }
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    assertEquals(
                        requestsBeforeWorkspaceRecovery,
                        detailRequests.count { it == "art-personal" },
                    )

                    unavailable.value = emptySet()
                    runCurrent()
                    model.pause()
                    model.resume()
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }
                    assertEquals(
                        requestsBeforeWorkspaceRecovery + 1,
                        detailRequests.count { it == "art-personal" },
                    )
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun sameIdReselectToUnavailableChatFailsClosedAndCatalogMissingDoesNotMaskDirectPreview() =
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
                            url.encodedPath == "/api/artifacts/catalog/art-shared" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-shared",
                                        title = "Shared File",
                                        sourceChatId = null,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-shared.md")
                                                .toString(),
                                    ),
                                )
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
                            url.encodedPath.startsWith("/artifact-bytes/") ->
                                MockResponse().setBody("# Content")
                            else -> null
                        }
                    }
                    val unavailable = MutableStateFlow(setOf(CHAT_PERSONAL))
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailable,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    // 1. Re-selecting an already-active preview ID under an unavailable chat
                    // fails closed immediately, then recovers once that chat returns.
                    model.setActive(true, showCatalog = false)
                    model.select("art-shared", sourceChatId = CHAT_IN_PROJECT)
                    model.observePreview("art-shared").first {
                        it?.content is ArtifactContent.Text
                    }

                    model.select("art-shared", sourceChatId = CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-shared").value?.problem,
                    )
                    assertNull(model.observePreview("art-shared").value?.content)

                    unavailable.value = emptySet()
                    runCurrent()
                    model.select("art-shared", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-shared").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }

                    // 2. A point-in-time 404 catalog eviction evicts inactive previews to null and
                    // does not mask a subsequent direct preview selection in that chat.
                    val queryA = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    model.select(null)
                    model.setActive(false)
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }
                    model.select(null)

                    chatPersonalStatus = 404
                    model.setActive(false)
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first {
                        it.failedRead == ArtifactCatalogFailure.Missing
                    }
                    assertNull(model.observePreview("art-personal").value)

                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    val directLoaded =
                        model.observePreview("art-personal").first {
                            it?.content is ArtifactContent.Text && it.problem == null
                        }
                    assertEquals("Personal File", directLoaded?.info?.item?.title)
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun outlivingSaveRevocationUpdatesInactiveMountedImageWithoutResurrectingBitmap() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            val releaseMountedSave = CountDownLatch(1)
            val releaseCachedSave = CountDownLatch(1)
            try {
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
                val cachedSaveStarted = CountDownLatch(1)
                var revokeMountedSave = false
                var revokeCachedSave = false
                ChatListApiFixture().use { api ->
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when {
                            url.encodedPath == "/api/web/file-url" &&
                                url.queryParameter("file_id") == "upload-mounted" ->
                                if (revokeMountedSave) {
                                    mountedSaveStarted.countDown()
                                    check(releaseMountedSave.await(8, TimeUnit.SECONDS))
                                    MockResponse().setResponseCode(403)
                                } else {
                                    val download =
                                        api.server.url("/downloads/upload-mounted.png").toString()
                                    jsonResponse(
                                        """{"url":"$download","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$download","publicUrl":null,"previewImageUrl":null}""",
                                    )
                                }
                            url.encodedPath == "/api/web/file-url" &&
                                url.queryParameter("file_id") == "upload-cached" ->
                                if (revokeCachedSave) {
                                    cachedSaveStarted.countDown()
                                    check(releaseCachedSave.await(8, TimeUnit.SECONDS))
                                    MockResponse().setResponseCode(404)
                                } else {
                                    val download =
                                        api.server.url("/downloads/upload-cached.png").toString()
                                    jsonResponse(
                                        """{"url":"$download","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$download","publicUrl":null,"previewImageUrl":null}""",
                                    )
                                }
                            url.encodedPath.startsWith("/downloads/") ->
                                MockResponse()
                                    .setHeader("Content-Type", "image/png")
                                    .setBody(Buffer().write(pngBytes))
                            else -> null
                        }
                    }

                    val model =
                        ArtifactCatalogModel(api.service.artifacts) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)
                    model.setActive(true, showCatalog = false)

                    // 1. Active preview whose save hits ChatAttachmentAccessLost transitions to
                    // Denied with content == null (never resurrecting its Coil-cached bitmap).
                    val mountedId =
                        ChatAttachmentReference("upload-mounted", "mounted.png", "image/png")
                            .attachmentPreviewId()
                    model.select(mountedId, sourceChatId = CHAT_PERSONAL)
                    val loadedMounted =
                        model.observePreview(mountedId).first {
                            it?.content is ArtifactContent.OriginalImage && it.access?.save != null
                        }
                    val mountedKey = MemoryCache.Key("test-revoked-mounted")
                    memoryCache?.set(mountedKey, MemoryCache.Value(decoded.asImage()))
                    model.previewStore.retainDecodedImage(
                        mountedId,
                        loadedMounted?.content as ArtifactContent.OriginalImage,
                        decoded,
                        mountedKey,
                    )

                    val mountedStates = mutableListOf<ArtifactPreviewState?>()
                    val mountedCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview(mountedId).collect { mountedStates += it }
                        }
                    try {
                        revokeMountedSave = true
                        model.save(mountedId) { ByteArrayOutputStream() }
                        runCurrent()
                        check(mountedSaveStarted.await(8, TimeUnit.SECONDS))

                        releaseMountedSave.countDown()
                        model.saveResult.first {
                            it == (mountedId to ArtifactSaveResult.Denied)
                        }
                        runCurrent()

                        val revokedMounted = mountedStates.last()
                        assertNotNull(revokedMounted)
                        assertEquals(ArtifactProblem.Denied, revokedMounted?.problem)
                        assertNull(revokedMounted?.content)
                        assertNull(revokedMounted?.access)
                    } finally {
                        mountedCollector.cancel()
                    }

                    // 2. Inactive preview backed only by `previews` whose outliving save hits 404
                    // ChatAttachmentAccessLost is evicted cleanly to null without resurrecting its
                    // Coil-cached bitmap.
                    val cachedId =
                        ChatAttachmentReference("upload-cached", "cached.png", "image/png")
                            .attachmentPreviewId()
                    model.select(cachedId, sourceChatId = CHAT_PERSONAL)
                    val loadedCached =
                        model.observePreview(cachedId).first {
                            it?.content is ArtifactContent.OriginalImage && it.access?.save != null
                        }
                    val cachedKey = MemoryCache.Key("test-revoked-cached")
                    memoryCache?.set(cachedKey, MemoryCache.Value(decoded.asImage()))
                    model.previewStore.retainDecodedImage(
                        cachedId,
                        loadedCached?.content as ArtifactContent.OriginalImage,
                        decoded,
                        cachedKey,
                    )

                    revokeCachedSave = true
                    model.save(cachedId) { ByteArrayOutputStream() }
                    runCurrent()
                    check(cachedSaveStarted.await(8, TimeUnit.SECONDS))

                    // Deactivate while unmounted so only `previews[cachedId]` holds the record.
                    model.select(null)
                    runCurrent()

                    val cachedStates = mutableListOf<ArtifactPreviewState?>()
                    val cachedCollector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview(cachedId).collect { cachedStates += it }
                        }
                    try {
                        runCurrent()
                        assertTrue(cachedStates.last()?.content is ArtifactContent.Image)

                        releaseCachedSave.countDown()
                        model.saveResult.first {
                            it == (cachedId to ArtifactSaveResult.Denied)
                        }
                        runCurrent()

                        assertNull(cachedStates.last())
                    } finally {
                        cachedCollector.cancel()
                    }

                    model.setActive(false)
                }
            } finally {
                releaseMountedSave.countDown()
                releaseCachedSave.countDown()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun postInfoUnavailableChatFailsClosedBeforeContentAndEvictsLinkEditor() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                val bytesRequests = CopyOnWriteArrayList<String>()
                val coverRequests = CopyOnWriteArrayList<String>()
                ChatListApiFixture().use { api ->
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when {
                            url.encodedPath == "/api/artifacts/catalog" ->
                                jsonResponse(singleCatalog("art-hidden-file"))
                            url.encodedPath == "/api/artifacts/catalog/art-hidden-file" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-hidden-file",
                                        title = "Hidden File",
                                        sourceChatId = CHAT_PERSONAL,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-hidden-file")
                                                .toString(),
                                    ),
                                )
                            url.encodedPath == "/api/artifacts/catalog/art-hidden-site" ->
                                jsonResponse(
                                    """{"id":"art-hidden-site","title":"Hidden Site","kind":"hosted-site","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":{"url":"${api.server.url("/site-cover/secret.png")}"},"sourceChatThreadId":"$CHAT_PERSONAL","site":{"id":"art-hidden-site","slug":"secret-site","publicSlug":"secret-site","url":"https://secret-site.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                                )
                            url.encodedPath == "/api/host/sites/secret-site/url" ->
                                jsonResponse(
                                    """{"siteId":"art-hidden-site","artifactId":"art-hidden-site","publicSlug":"secret-site","url":"https://secret-site.okou.app/","isActive":true,"effectiveUrl":"https://secret-site.okou.app/"}""",
                                )
                            url.encodedPath == "/api/artifacts/art-hidden-site/visibility" ->
                                jsonResponse(
                                    """{"artifactId":"art-hidden-site","kind":"hosted-site","visibility":"public","audienceRole":"viewer","ownerUrl":"https://secret-site.okou.app/","shareUrl":"https://secret-site.okou.app/","shortUrl":"https://secret-site.okou.app/","organization":{"id":"org","name":"Launch team"}}""",
                                )
                            url.encodedPath.startsWith("/artifact-bytes/") -> {
                                bytesRequests += url.encodedPath
                                MockResponse().setBody("Sensitive body")
                            }
                            url.encodedPath.startsWith("/site-cover/") -> {
                                coverRequests += url.encodedPath
                                MockResponse().setResponseCode(404)
                            }
                            else -> null
                        }
                    }

                    val unavailable = MutableStateFlow(setOf(CHAT_PERSONAL))
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailable,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)

                    // Open from Workspace Hub (`sourceChatId == null`) while CHAT_PERSONAL is
                    // already unavailable.
                    model.setActive(true, ArtifactQuery(ArtifactFilter.All))
                    model.observeCatalog(ArtifactQuery(ArtifactFilter.All)).first {
                        it.page != null && it.reading == null
                    }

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

                    model.select("art-hidden-file")
                    val recoveredFile =
                        model.observePreview("art-hidden-file").first {
                            it?.content is ArtifactContent.Text && it.problem == null
                        }
                    assertEquals(
                        "Sensitive body",
                        (recoveredFile?.content as? ArtifactContent.Text)?.text,
                    )
                    assertEquals(listOf("/artifact-bytes/art-hidden-file"), bytesRequests)
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun offMainPdfReleaseDispatchesToMainAndClearedModelIgnoresLateRelease() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val pdfId = "10000000-1000-4000-8000-000000000109"
                    api.commandResponse = { request ->
                        when (request.requestUrl?.encodedPath) {
                            "/api/artifacts/catalog/$pdfId" ->
                                jsonResponse(
                                    """{"id":"$pdfId","title":"Off-main PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-off-main-1","filename":"off-main.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/off-main.pdf")}","previewImageUrl":null}}""",
                                )
                            "/artifact-bytes/off-main.pdf" ->
                                MockResponse().setBody("%PDF-1.7 off-main")
                            else -> null
                        }
                    }

                    val model =
                        ArtifactCatalogModel(api.service.artifacts) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)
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
                                } else if (
                                    sawPdf && state?.content == null && clearThread == null
                                ) {
                                    clearThread = Thread.currentThread()
                                }
                            }
                        }
                    model.select(
                        pdfId,
                        ArtifactItem(pdfId, "Off-main PDF", ArtifactKind.Pdf, null),
                    )
                    val loaded = previewFlow.first { it?.content is ArtifactContent.Pdf }
                    val firstSource = (loaded?.content as ArtifactContent.Pdf).source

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
                    val reopened = previewFlow.first { it?.content is ArtifactContent.Pdf }
                    val secondSource = (reopened?.content as ArtifactContent.Pdf).source
                    val latePin = checkNotNull(secondSource.pin())
                    owners.clear()
                    withContext(Dispatchers.IO) { latePin.close() }
                    runCurrent()
                    assertNull(previewFlow.value)
                    previewObserver.cancel()
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun showArtifactVisitClearsRevokedPreviewOutsideActiveWindow() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when (val path = url.encodedPath) {
                            "/api/artifacts/catalog/art-revoked-0" ->
                                MockResponse().setResponseCode(403)
                            "/api/artifacts/catalog/art-revoked-1",
                            "/api/artifacts/catalog/art-revoked-2" -> {
                                val id = path.removePrefix("/api/artifacts/catalog/")
                                jsonResponse(
                                    fileDetail(
                                        id = id,
                                        title = "Doc $id",
                                        sourceChatId = CHAT_PERSONAL,
                                        fileUrl = api.server.url("/artifact-bytes/$id").toString(),
                                    ),
                                )
                            }
                            "/artifact-bytes/art-revoked-1",
                            "/artifact-bytes/art-revoked-2" -> MockResponse().setBody("Body")
                            else -> null
                        }
                    }

                    val model =
                        ArtifactCatalogModel(api.service.artifacts) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)
                    model.setActive(true, showCatalog = false)

                    val items =
                        listOf("art-revoked-0", "art-revoked-1", "art-revoked-2").map { id ->
                            ArtifactItem(id, "Doc $id", ArtifactKind.File, null)
                        }
                    val visit =
                        ArtifactPreviewVisit(
                            threadId = CHAT_PERSONAL,
                            entries =
                                items.map { item ->
                                    ArtifactPreviewEntry(
                                        source = item.id,
                                        description = item.title,
                                        item = item,
                                    )
                                },
                            start = 0,
                        )
                    model.showArtifactVisit(visit)

                    // Select entry 0 and let its 403 populate Denied directly on activePreviews.
                    val observed = model.observePreview(items[0].id)
                    val collector = launch { observed.collect {} }
                    model.select(items[0].id, items[0], CHAT_PERSONAL)
                    val denied = observed.first { it?.problem == ArtifactProblem.Denied }
                    assertEquals(ArtifactProblem.Denied, denied?.problem)

                    // Advance to entry 2 so entry 0 leaves the active neighbor window and clears
                    // to null without leaving a shadow revocation entry behind.
                    model.select(items[1].id, items[1], CHAT_PERSONAL)
                    model.previewStore.prepareNeighbors(visit, index = 1, ready = true)
                    model.observePreview(items[1].id).first { it?.content is ArtifactContent.Text }

                    model.select(items[2].id, items[2], CHAT_PERSONAL)
                    model.previewStore.prepareNeighbors(visit, index = 2, ready = true)
                    model.observePreview(items[2].id).first { it?.content is ArtifactContent.Text }
                    runCurrent()
                    assertNull(observed.value)

                    // Re-selecting entry 0 reports Denied again, and ending the visit clears it.
                    model.select(items[0].id, items[0], CHAT_PERSONAL)
                    observed.first { it?.problem == ArtifactProblem.Denied }
                    model.showArtifactVisit(null)
                    runCurrent()
                    assertNull(observed.value)
                    collector.cancel()
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun evictedSelectedPreviewRecoversOnResumeAndSameIdReselectWhileUnavailableChatStaysFailClosed() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    var chatPersonalCatalogStatus = 200
                    val detailRequests = CopyOnWriteArrayList<String>()
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when (val path = url.encodedPath) {
                            "/api/artifacts/catalog" -> {
                                val threadId = url.queryParameter("chatThreadId")
                                if (threadId == CHAT_PERSONAL && chatPersonalCatalogStatus != 200) {
                                    MockResponse().setResponseCode(chatPersonalCatalogStatus)
                                } else {
                                    jsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                                }
                            }
                            "/api/artifacts/catalog/art-project" -> {
                                detailRequests += "art-project"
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
                            }
                            "/api/artifacts/catalog/art-personal" -> {
                                detailRequests += "art-personal"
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
                            }
                            else ->
                                if (path.startsWith("/artifact-bytes/")) {
                                    MockResponse().setBody("# Body")
                                } else null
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

                    // 1. After workspace denial, resume() and reopening the same link with the same
                    // sourceChatId both re-check and reload a healthy preview.
                    model.select("art-project", sourceChatId = CHAT_IN_PROJECT)
                    model.setActive(true, showCatalog = false)
                    model.observePreview("art-project").first {
                        it?.content is ArtifactContent.Text
                    }

                    model.evictDeniedCatalogs()
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-project").value?.problem,
                    )

                    model.pause()
                    model.resume()
                    model.observePreview("art-project").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }

                    model.evictDeniedCatalogs()
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-project").value?.problem,
                    )

                    model.setActive(false)
                    model.select("art-project", sourceChatId = CHAT_IN_PROJECT)
                    model.setActive(true, showCatalog = false)
                    model.observePreview("art-project").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }

                    // 2. An unavailable chat stays fail-closed across pause/resume and same-ID
                    // re-selection while workspace denial remains active, and catalog read keeps
                    // reporting Denied instead of downgrading to ChatUnavailable.
                    val queryA = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    val queryB = ArtifactQuery(chatThreadId = CHAT_IN_PROJECT)
                    model.setActive(false)
                    model.select(null)
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }

                    unavailable.value = setOf(CHAT_PERSONAL)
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
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-personal").value?.problem,
                    )
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        personalRequestsBefore,
                        detailRequests.count { it == "art-personal" },
                    )
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-personal").value?.problem,
                    )

                    // 3. A point-in-time 404 chat catalog eviction while a preview is still
                    // selected does not trap resume() or reopening the same link on Missing.
                    unavailable.value = emptySet()
                    model.query(queryB, debounce = false)
                    model.observeCatalog(queryB).first {
                        it.page != null && it.reading == null && it.failedRead == null
                    }
                    model.query(queryA, debounce = false)
                    model.observeCatalog(queryA).first { it.page != null && it.reading == null }
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }

                    chatPersonalCatalogStatus = 404
                    model.setActive(false)
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first {
                        it.failedRead == ArtifactCatalogFailure.Missing
                    }
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )

                    model.setActive(false)
                    model.select("art-personal", sourceChatId = CHAT_PERSONAL)
                    model.setActive(true, showCatalog = false)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }

                    // Re-evict via 404 catalog, then verify pause()/resume() reloads once catalog
                    // is hidden or recovered.
                    model.setActive(false)
                    model.setActive(true, queryA)
                    model.observeCatalog(queryA).first {
                        it.failedRead == ArtifactCatalogFailure.Missing
                    }
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    chatPersonalCatalogStatus = 200
                    model.pause()
                    model.resume()
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun deactivatingUnconfirmedPreviewDoesNotMaskWorkspaceDenialForMountedObserver() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            val slowStarted = CountDownLatch(1)
            val releaseSlow = CountDownLatch(1)
            try {
                ChatListApiFixture().use { api ->
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when (val path = url.encodedPath) {
                            "/api/artifacts/catalog/art-slow" -> {
                                slowStarted.countDown()
                                check(releaseSlow.await(8, TimeUnit.SECONDS))
                                jsonResponse(
                                    fileDetail(
                                        id = "art-slow",
                                        title = "Slow File",
                                        sourceChatId = CHAT_IN_PROJECT,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-slow.md")
                                                .toString(),
                                    ),
                                )
                            }
                            "/api/artifacts/catalog/art-fast" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-fast",
                                        title = "Fast File",
                                        sourceChatId = CHAT_IN_PROJECT,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-fast.md")
                                                .toString(),
                                    ),
                                )
                            else ->
                                if (path.startsWith("/artifact-bytes/")) {
                                    MockResponse().setBody("# Body")
                                } else null
                        }
                    }

                    val model =
                        ArtifactCatalogModel(api.service.artifacts) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)
                    model.setActive(true, showCatalog = false)
                    model.evictDeniedCatalogs()

                    val slowStates = mutableListOf<ArtifactPreviewState?>()
                    val collector =
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            model.observePreview("art-slow").collect { slowStates += it }
                        }
                    try {
                        runCurrent()
                        assertEquals(ArtifactProblem.Denied, slowStates.last()?.problem)

                        model.select("art-slow", sourceChatId = CHAT_IN_PROJECT)
                        runCurrent()
                        check(slowStarted.await(8, TimeUnit.SECONDS))

                        // Switch away before art-slow receives any server response; its mounted
                        // observer must fall back to Denied instead of retaining an unconfirmed
                        // blank placeholder.
                        model.select("art-fast", sourceChatId = CHAT_IN_PROJECT)
                        model.observePreview("art-fast").first {
                            it?.content is ArtifactContent.Text && it.problem == null
                        }
                        runCurrent()
                        assertEquals(ArtifactProblem.Denied, slowStates.last()?.problem)
                        assertNull(slowStates.last()?.content)
                    } finally {
                        releaseSlow.countDown()
                        collector.cancel()
                    }
                    model.setActive(false)
                }
            } finally {
                releaseSlow.countDown()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun selectSameInSlotRevivesEvictedPreviewAndPreservesDirectReadFailures() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val deniedDetails = AtomicInteger()
                    val missingDetails = AtomicInteger()
                    val oversizedDetails = AtomicInteger()
                    val personalDetails = AtomicInteger()
                    val neighborDetails = AtomicInteger()
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when (url.encodedPath) {
                            "/api/artifacts/catalog" -> {
                                val threadId = url.queryParameter("chatThreadId")
                                jsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                            }
                            "/api/artifacts/catalog/art-personal" -> {
                                personalDetails.incrementAndGet()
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
                            }
                            "/api/artifacts/catalog/art-neighbor" -> {
                                neighborDetails.incrementAndGet()
                                jsonResponse(
                                    fileDetail(
                                        id = "art-neighbor",
                                        title = "Neighbor File",
                                        sourceChatId = CHAT_PERSONAL,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-neighbor.md")
                                                .toString(),
                                    ),
                                )
                            }
                            "/api/artifacts/catalog/art-project" ->
                                MockResponse().setResponseCode(400)
                            "/api/artifacts/catalog/art-denied" -> {
                                deniedDetails.incrementAndGet()
                                MockResponse().setResponseCode(403)
                            }
                            "/api/artifacts/catalog/art-missing" -> {
                                missingDetails.incrementAndGet()
                                MockResponse().setResponseCode(404)
                            }
                            "/api/artifacts/catalog/art-oversized" -> {
                                oversizedDetails.incrementAndGet()
                                jsonResponse(
                                    fileDetail(
                                        id = "art-oversized",
                                        title = "Oversized File",
                                        sourceChatId = CHAT_PERSONAL,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-oversized.md")
                                                .toString(),
                                    ),
                                )
                            }
                            "/artifact-bytes/art-personal.md" -> MockResponse().setBody("# Body")
                            "/artifact-bytes/art-neighbor.md" ->
                                MockResponse().setBody("# Neighbor")
                            "/artifact-bytes/art-oversized.md" ->
                                MockResponse().setBody("a".repeat(MAX_TEXT_BYTES.toInt() + 1))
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

                    // 1. An evicted preview stays fail-closed across catalog switches while its
                    // chat remains unavailable, then hydrates item synchronously on inactive
                    // same-slot re-selection and reloads once active.
                    val queryPersonal = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    val queryProject = ArtifactQuery(chatThreadId = CHAT_IN_PROJECT)
                    model.setActive(true, queryPersonal)
                    model.observeCatalog(queryPersonal).first {
                        it.page != null && it.reading == null
                    }
                    model.select("art-personal")
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }

                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    val callsWhileEvicted = personalDetails.get()

                    model.query(queryProject, debounce = false)
                    model.observeCatalog(queryProject).first {
                        it.page != null && it.reading == null
                    }
                    model.select("art-personal")
                    model.pause()
                    model.resume()
                    runCurrent()
                    assertEquals(callsWhileEvicted, personalDetails.get())
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )

                    unavailable.value = emptySet()
                    runCurrent()
                    model.setActive(false)
                    val hydratedItem =
                        ArtifactItem("art-personal", "Personal File", ArtifactKind.File, null)
                    model.select("art-personal", item = hydratedItem)
                    assertEquals(hydratedItem, model.observePreview("art-personal").value?.item)
                    assertNull(model.observePreview("art-personal").value?.problem)

                    model.setActive(true, showCatalog = false)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }

                    // 2. Direct preview read failures (Denied, Missing, Unsupported) are preserved
                    // on same-slot re-selection without wiping problem or starting redundant reads.
                    val deniedItem =
                        ArtifactItem("art-denied", "Denied Doc", ArtifactKind.File, null)
                    model.select("art-denied", item = deniedItem, sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-denied").first {
                        it?.problem == ArtifactProblem.Denied
                    }
                    val callsAfterDenied = deniedDetails.get()
                    model.select("art-denied", item = deniedItem, sourceChatId = CHAT_PERSONAL)
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    runCurrent()
                    assertEquals(callsAfterDenied, deniedDetails.get())

                    // Same-slot re-selection while its chat is unavailable must not downgrade a
                    // direct terminal Denied state to Missing or mark it evicted.
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    model.select("art-denied", item = deniedItem, sourceChatId = CHAT_PERSONAL)
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    unavailable.value = emptySet()
                    runCurrent()
                    model.select("art-denied", item = deniedItem, sourceChatId = CHAT_PERSONAL)
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    runCurrent()
                    assertEquals(callsAfterDenied, deniedDetails.get())

                    model.select("art-missing", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-missing").first {
                        it?.problem == ArtifactProblem.Missing
                    }
                    val callsAfterMissing = missingDetails.get()
                    model.select("art-missing", sourceChatId = CHAT_PERSONAL)
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-missing").value?.problem,
                    )
                    runCurrent()
                    assertEquals(callsAfterMissing, missingDetails.get())

                    model.select("art-oversized", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-oversized").first {
                        it?.problem == ArtifactProblem.Unsupported
                    }
                    val callsAfterUnsupported = oversizedDetails.get()
                    model.select("art-oversized", sourceChatId = CHAT_PERSONAL)
                    assertEquals(
                        ArtifactProblem.Unsupported,
                        model.observePreview("art-oversized").value?.problem,
                    )
                    runCurrent()
                    assertEquals(callsAfterUnsupported, oversizedDetails.get())

                    // 3. Resuming after chat recovery resets evicted slot records synchronously so
                    // neighbors do not preload on the stale Missing state and evicted sourceChatId
                    // does not stay poisoned on subsequent unrelated evictions.
                    val neighborItem =
                        ArtifactItem("art-neighbor", "Neighbor File", ArtifactKind.File, null)
                    val sequenceVisit =
                        ArtifactPreviewVisit(
                            CHAT_PERSONAL,
                            listOf(hydratedItem.previewEntry(), neighborItem.previewEntry()),
                            start = 0,
                        )
                    model.showArtifactVisit(sequenceVisit)
                    model.select("art-personal", item = hydratedItem, sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    val neighborCallsBeforeResume = neighborDetails.get()
                    unavailable.value = emptySet()
                    runCurrent()
                    model.pause()
                    model.resume()
                    assertEquals(hydratedItem, model.observePreview("art-personal").value?.item)
                    assertNull(model.observePreview("art-personal").value?.problem)
                    assertNull(model.observePreview("art-neighbor").value)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }
                    assertEquals(neighborCallsBeforeResume, neighborDetails.get())
                    model.showArtifactVisit(null)

                    model.setActive(true, queryPersonal)
                    model.observeCatalog(queryPersonal).first {
                        it.page != null && it.reading == null
                    }
                    model.select("art-project", sourceChatId = CHAT_IN_PROJECT)
                    model.observePreview("art-project").first {
                        it?.problem == ArtifactProblem.Unavailable
                    }
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-project").value?.problem,
                    )
                    model.query(queryProject, debounce = false)
                    model.observeCatalog(queryProject).first {
                        it.page != null && it.reading == null
                    }
                    unavailable.value = emptySet()
                    runCurrent()
                    model.pause()
                    model.resume()
                    model.observePreview("art-project").first {
                        it?.problem == ArtifactProblem.Unavailable
                    }
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Unavailable,
                        model.observePreview("art-project").value?.problem,
                    )
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun unavailableChatNavigationAndCatalogRefreshPreserveFailClosedAndDeniedState() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            val renewStarted = CountDownLatch(1)
            val releaseRenew = CountDownLatch(1)
            try {
                ChatListApiFixture().use { api ->
                    val personalDetails = AtomicInteger()
                    val deniedDetails = AtomicInteger()
                    val videoDetails = AtomicInteger()
                    val gateVideoRenew = AtomicBoolean(false)
                    var allCatalogStatus = 200
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when (url.encodedPath) {
                            "/api/artifacts/catalog" -> {
                                val threadId = url.queryParameter("chatThreadId")
                                if (threadId == null && allCatalogStatus != 200) {
                                    MockResponse().setResponseCode(allCatalogStatus)
                                } else {
                                    jsonResponse(singleCatalog("art-${threadId ?: "all"}"))
                                }
                            }
                            "/api/artifacts/catalog/art-personal" -> {
                                personalDetails.incrementAndGet()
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
                            }
                            "/api/artifacts/catalog/art-healthy" ->
                                jsonResponse(
                                    fileDetail(
                                        id = "art-healthy",
                                        title = "Healthy File",
                                        sourceChatId = CHAT_IN_PROJECT,
                                        fileUrl =
                                            api.server
                                                .url("/artifact-bytes/art-healthy.md")
                                                .toString(),
                                    ),
                                )
                            "/api/artifacts/catalog/art-project-err" ->
                                MockResponse().setResponseCode(400)
                            "/api/artifacts/catalog/art-denied" -> {
                                deniedDetails.incrementAndGet()
                                MockResponse().setResponseCode(403)
                            }
                            "/api/artifacts/catalog/art-video" -> {
                                videoDetails.incrementAndGet()
                                if (gateVideoRenew.get()) {
                                    renewStarted.countDown()
                                    check(releaseRenew.await(8, TimeUnit.SECONDS))
                                }
                                jsonResponse(
                                    fileDetail(
                                        id = "art-video",
                                        title = "Clip",
                                        sourceChatId = null,
                                        fileUrl =
                                            api.server.url("/artifact-bytes/clip.mp4").toString(),
                                        filename = "clip.mp4",
                                        contentType = "video/mp4",
                                    ),
                                )
                            }
                            "/artifact-bytes/art-personal.md" -> MockResponse().setBody("# Mine")
                            "/artifact-bytes/art-healthy.md" -> MockResponse().setBody("# Healthy")
                            else -> null
                        }
                    }

                    val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
                    val unavailable = MutableStateFlow<Set<String>>(emptySet())
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            catalogChanges = changes,
                            unavailableThreads = unavailable,
                        ) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("catalog", model)
                    model.setActive(true, showCatalog = false)

                    // 1. In a workspace visit, swiping away from an evicted preview and back while
                    // its chat remains unavailable keeps it fail-closed without leaking item
                    // metadata or issuing network reads, then reloads once recovered.
                    val personalItem =
                        ArtifactItem("art-personal", "Personal File", ArtifactKind.File, null)
                    val healthyItem =
                        ArtifactItem("art-healthy", "Healthy File", ArtifactKind.File, null)
                    val workspaceVisit =
                        ArtifactPreviewVisit(
                            threadId = null,
                            entries =
                                listOf(personalItem.previewEntry(), healthyItem.previewEntry()),
                            start = 0,
                        )
                    model.showArtifactVisit(workspaceVisit)
                    model.select("art-personal", item = personalItem)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }
                    model.previewStore.prepareNeighbors(workspaceVisit, index = 0, ready = true)
                    model.observePreview("art-healthy").first {
                        it?.content is ArtifactContent.Text
                    }

                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    assertNull(model.observePreview("art-personal").value?.item)
                    val callsWhileUnavailable = personalDetails.get()

                    model.select("art-healthy", item = healthyItem)
                    model.previewStore.prepareNeighbors(workspaceVisit, index = 1, ready = true)
                    runCurrent()
                    assertEquals(callsWhileUnavailable, personalDetails.get())
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    assertNull(model.observePreview("art-personal").value?.item)

                    model.select("art-personal", item = personalItem)
                    runCurrent()
                    assertEquals(callsWhileUnavailable, personalDetails.get())
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    assertNull(model.observePreview("art-personal").value?.item)

                    unavailable.value = emptySet()
                    runCurrent()
                    model.select("art-healthy", item = healthyItem)
                    model.previewStore.prepareNeighbors(workspaceVisit, index = 1, ready = true)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }
                    model.showArtifactVisit(null)

                    // 2. Direct terminal Denied survives switching back in a visit and
                    // catalogChanges resync while its chat is unavailable.
                    val deniedItem =
                        ArtifactItem("art-denied", "Denied File", ArtifactKind.File, null)
                    val chatVisit =
                        ArtifactPreviewVisit(
                            threadId = CHAT_PERSONAL,
                            entries =
                                listOf(deniedItem.previewEntry(), personalItem.previewEntry()),
                            start = 0,
                        )
                    val queryPersonal = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    model.setActive(true, queryPersonal)
                    model.observeCatalog(queryPersonal).first {
                        it.page != null && it.reading == null
                    }
                    model.showArtifactVisit(chatVisit)
                    model.select("art-denied", item = deniedItem, sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-denied").first {
                        it?.problem == ArtifactProblem.Denied
                    }
                    model.select("art-personal", item = personalItem, sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text
                    }
                    val deniedCalls = deniedDetails.get()

                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    assertNull(model.observePreview("art-denied").value?.item)

                    changes.tryEmit(ChatChanges(resync = true))
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    assertNull(model.observePreview("art-denied").value?.item)
                    assertEquals(deniedCalls, deniedDetails.get())

                    model.select("art-denied", item = deniedItem, sourceChatId = CHAT_PERSONAL)
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    assertNull(model.observePreview("art-denied").value?.item)

                    changes.tryEmit(ChatChanges(resync = true))
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    assertEquals(deniedCalls, deniedDetails.get())

                    unavailable.value = emptySet()
                    runCurrent()
                    model.select("art-denied", item = deniedItem, sourceChatId = CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-denied").value?.problem,
                    )
                    assertEquals(deniedCalls, deniedDetails.get())
                    model.showArtifactVisit(null)

                    // 3. catalogChanges refresh after recovery resets an evicted slot's poisoned
                    // sourceChatId back to slot.sourceChatId.
                    model.select("art-project-err", sourceChatId = CHAT_IN_PROJECT)
                    model.observePreview("art-project-err").first {
                        it?.problem == ArtifactProblem.Unavailable
                    }
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-project-err").value?.problem,
                    )
                    unavailable.value = emptySet()
                    runCurrent()
                    changes.tryEmit(ChatChanges(resync = true))
                    model.observePreview("art-project-err").first {
                        it?.problem == ArtifactProblem.Unavailable
                    }
                    model.query(ArtifactQuery(chatThreadId = CHAT_IN_PROJECT), debounce = false)
                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Unavailable,
                        model.observePreview("art-project-err").value?.problem,
                    )

                    // 4. Workspace-hub selection (sourceChatId = null) preserves unavailable-chat
                    // context across workspace denial, stays fail-closed across pause/resume and
                    // same-ID re-selection during denial, transitions Denied -> Missing on
                    // workspace recovery without flipping back, and reloads once the chat returns.
                    val queryAll = ArtifactQuery(ArtifactFilter.All)
                    unavailable.value = emptySet()
                    runCurrent()
                    model.select(null)
                    model.query(queryAll, debounce = false)
                    model.observeCatalog(queryAll).first { it.page != null && it.reading == null }
                    model.select("art-personal")
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }

                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    allCatalogStatus = 403
                    model.evictDeniedCatalogs()
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-personal").value?.problem,
                    )
                    val callsDuringDenial = personalDetails.get()

                    model.pause()
                    model.resume()
                    model.observeCatalog(queryAll).first {
                        it.failedRead == ArtifactCatalogFailure.Denied && it.reading == null
                    }
                    model.select("art-personal")
                    runCurrent()
                    assertEquals(callsDuringDenial, personalDetails.get())
                    assertEquals(
                        ArtifactProblem.Denied,
                        model.observePreview("art-personal").value?.problem,
                    )

                    allCatalogStatus = 200
                    model.pause()
                    model.resume()
                    model.observeCatalog(queryAll).first {
                        it.page != null && it.reading == null && it.failedRead == null
                    }
                    runCurrent()
                    assertEquals(callsDuringDenial, personalDetails.get())
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    model.select("art-personal")
                    runCurrent()
                    assertEquals(callsDuringDenial, personalDetails.get())
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )

                    unavailable.value = emptySet()
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-personal").value?.problem,
                    )
                    model.pause()
                    model.resume()
                    model.observePreview("art-personal").first {
                        it?.content is ArtifactContent.Text && it.problem == null
                    }
                    assertEquals(callsDuringDenial + 1, personalDetails.get())

                    // 5. Media access renewal refuses already-evicted previews without hitting the
                    // network and discards in-flight renewals that race with chat eviction instead
                    // of resurrecting evicted content.
                    model.select(null)
                    model.query(queryPersonal, debounce = false)
                    model.observeCatalog(queryPersonal).first {
                        it.page != null && it.reading == null
                    }
                    model.select("art-video", sourceChatId = CHAT_PERSONAL)
                    model.observePreview("art-video").first {
                        it?.content is ArtifactContent.Media && it.problem == null
                    }

                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-video").value?.problem,
                    )
                    val videoCallsBeforeEvictedRenew = videoDetails.get()
                    assertNull(model.previewStore.renewMediaAccess("art-video"))
                    assertEquals(videoCallsBeforeEvictedRenew, videoDetails.get())
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-video").value?.problem,
                    )
                    assertNull(model.observePreview("art-video").value?.content)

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

                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-video").value?.problem,
                    )
                    releaseRenew.countDown()
                    assertNull(inFlightRenew.await())
                    runCurrent()
                    assertEquals(
                        ArtifactProblem.Missing,
                        model.observePreview("art-video").value?.problem,
                    )
                    assertNull(model.observePreview("art-video").value?.content)
                    model.setActive(false)
                }
            } finally {
                releaseRenew.countDown()
                owners.clear()
                Dispatchers.resetMain()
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
