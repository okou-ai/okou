package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.artifacts.ArtifactQuery as Query
import ai.okou.android.chat.ChatAttachmentReference
import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import coil3.*
import coil3.memory.MemoryCache
import java.io.ByteArrayOutputStream
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.time.*
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactCatalogKeyedObservationTest {
    private val chatA = TEST_CHAT_PERSONAL
    private val chatB = TEST_CHAT_IN_PROJECT
    private val qA = Query(chatThreadId = chatA)
    private val qB = Query(chatThreadId = chatB)
    private val qAll = Query(ArtifactFilter.All)
    private val qFiles = Query(ArtifactFilter.Files)
    private val qImages = Query(ArtifactFilter.Images)
    private val pDenied = ArtifactProblem.Denied
    private val pMissing = ArtifactProblem.Missing
    private val pUnavail = ArtifactProblem.Unavailable
    private val fDenied = ArtifactCatalogFailure.Denied
    private val fMissing = ArtifactCatalogFailure.Missing
    private val fUnavail = ArtifactCatalogFailure.ChatUnavailable

    private fun LatchGate.awaitEntered() =
        assertTrue("Timed out waiting for gated request", started.await(8, TimeUnit.SECONDS))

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

    private class CatalogHarness(
        val scope: TestScope,
        val api: ArtifactsTestApi,
        val model: ArtifactCatalogModel,
        val owners: ArtifactCatalogOwners,
        val unavailable: MutableStateFlow<Set<String>>,
        val catalogRequests: CopyOnWriteArrayList<String>,
        val detailRequests: CopyOnWriteArrayList<String>,
    ) {
        inline fun runStep(action: () -> Unit) {
            action()
            runCurrent()
        }

        fun runCurrent() = scope.runCurrent()

        fun setUnavailable(vararg threads: String) = runStep { unavailable.value = threads.toSet() }

        fun denyWorkspace() = runStep { model.evictDeniedCatalogs() }

        fun pauseResume() {
            model.pause()
            model.resume()
        }

        fun reenter(query: Query) {
            model.setActive(false)
            model.setActive(true, query)
        }

        fun selectAndRun(id: String?, chat: String? = null, item: Item? = null) = runStep {
            model.select(id, item, chat)
        }

        fun preview(id: String) = model.observePreview(id).value

        fun problem(id: String) = preview(id)?.problem

        fun catalog(query: Query) = model.observeCatalog(query).value

        fun detailCount(id: String) = detailRequests.count { it == id }

        suspend fun openCatalog(query: Query) {
            model.setActive(true, query)
            awaitCatalog(query)
        }

        suspend fun awaitCatalog(query: Query, clear: Boolean = false) =
            model.observeCatalog(query).first {
                it.page != null && it.reading == null && (!clear || it.failedRead == null)
            }

        suspend fun awaitFailure(
            query: Query,
            failure: ArtifactCatalogFailure,
            settled: Boolean = false,
        ) {
            val _ =
                model.observeCatalog(query).first {
                    it.failedRead == failure && (!settled || it.reading == null)
                }
        }

        suspend fun reenterFailure(query: Query, failure: ArtifactCatalogFailure) {
            reenter(query)
            awaitFailure(query, failure)
        }

        suspend fun switchCatalog(query: Query, clear: Boolean = false): ArtifactCatalogState {
            model.query(query, debounce = false)
            return awaitCatalog(query, clear)
        }

        suspend inline fun <reified T : ArtifactContent> awaitContent(
            id: String,
            clear: Boolean = false,
        ) = model.observePreview(id).first { it?.content is T && (!clear || it.problem == null) }

        suspend fun selectText(
            id: String,
            chat: String? = null,
            clear: Boolean = false,
        ): ArtifactPreviewState? {
            model.select(id, sourceChatId = chat)
            return awaitContent<ArtifactContent.Text>(id, clear)
        }

        suspend fun resumeText(id: String) {
            pauseResume()
            val _ = awaitContent<ArtifactContent.Text>(id, clear = true)
        }

        suspend fun reopenText(id: String, chat: String?) {
            model.setActive(false)
            model.select(id, sourceChatId = chat)
            model.setActive(true, showCatalog = false)
            val _ = awaitContent<ArtifactContent.Text>(id, clear = true)
        }

        suspend fun awaitProblem(id: String, expected: ArtifactProblem) =
            model.observePreview(id).first { it?.problem == expected }

        suspend fun readyEditor(source: ArtifactLinkSource): ArtifactLinkEditor {
            val editor = model.linkEditor(source)
            editor.refresh()
            val _ = editor.state.first { it.phase == ArtifactLinkPhase.Ready }
            return editor
        }

        fun assertEditorEvicted(editor: ArtifactLinkEditor, source: ArtifactLinkSource) {
            assertEquals(ArtifactLinkPhase.Idle, editor.state.value.phase)
            assertNull(editor.state.value.usable)
            assertNotSame(editor, model.linkEditor(source))
        }

        fun assertProblem(id: String, expected: ArtifactProblem?) =
            assertEquals(expected, problem(id))

        fun assertMissing(id: String) {
            assertProblem(id, ArtifactProblem.Missing)
            assertNull(preview(id)?.content)
        }

        suspend fun withCollectors(block: suspend CollectorScope.() -> Unit) {
            val jobs = mutableListOf<Job>()
            try {
                CollectorScope(scope, jobs).block()
            } finally {
                jobs.forEach { it.cancel() }
            }
        }
    }

    private fun withKeyedCatalog(
        initialUnavailable: Set<String> = emptySet(),
        catalogChanges: Flow<ArtifactCatalogChanges> = emptyFlow(),
        snapshotClock: TimeSource = MemorySnapshotClock,
        catalogParam: String = "chatThreadId",
        catalogFallback: String = "all",
        catalogStatus: (String?) -> Int = { 200 },
        fileSource: ((String) -> String?)? = null,
        defaultBytes: String? = "# Content",
        gates: List<LatchGate> = emptyList(),
        routes: (ArtifactsTestApi.(HttpUrl, String) -> MockResponse?)? = null,
        block: suspend CatalogHarness.() -> Unit,
    ) {
        val unavailable = MutableStateFlow(initialUnavailable)
        val catalogRequests = CopyOnWriteArrayList<String>()
        val detailRequests = CopyOnWriteArrayList<String>()
        withArtifactCatalogModel(
            catalogChanges = catalogChanges,
            unavailableThreads = unavailable,
            snapshotClock = snapshotClock,
            configureApi = { api ->
                api.commandResponse = { request ->
                    val url = checkNotNull(request.requestUrl)
                    val path = url.encodedPath
                    if (path == "/api/artifacts/catalog") {
                        catalogRequests += url.queryParameter(catalogParam) ?: catalogFallback
                    } else if (path.startsWith("/api/artifacts/catalog/")) {
                        detailRequests += path.removePrefix("/api/artifacts/catalog/")
                    }
                    val custom = if (routes != null) api.routes(url, path) else null
                    custom
                        ?: when {
                            path == "/api/artifacts/catalog" -> {
                                val key = url.queryParameter(catalogParam)
                                val status = catalogStatus(key)
                                if (status != 200) MockResponse().setResponseCode(status)
                                else
                                    singleArtifactCatalogJson("art-${key ?: catalogFallback}")
                                        .toJsonResponse()
                            }
                            fileSource != null && path.startsWith("/api/artifacts/catalog/") -> {
                                val id = path.removePrefix("/api/artifacts/catalog/")
                                api.fileDetailResponse(id, sourceChatId = fileSource(id))
                            }
                            defaultBytes != null && path.startsWith("/artifact-bytes/") ->
                                MockResponse().setBody(defaultBytes)
                            else -> null
                        }
                }
            },
        ) { api, model, owners ->
            try {
                CatalogHarness(
                        this,
                        api,
                        model,
                        owners,
                        unavailable,
                        catalogRequests,
                        detailRequests,
                    )
                    .block()
            } finally {
                gates.forEach { it.release.countDown() }
            }
        }
    }

    private fun ArtifactsTestApi.fileDetailResponse(
        id: String,
        title: String = "File $id",
        sourceChatId: String? = null,
        bytePath: String = "/artifact-bytes/$id",
        filename: String = "$id.md",
        contentType: String = "text/markdown",
        fileUrl: String = server.url(bytePath).toString(),
        fileId: String = id,
        size: Int = 40,
    ): MockResponse {
        val source = sourceChatId?.let { """"$it"""" } ?: "null"
        return """{"id":"$id","title":"$title","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":$source,"file":{"id":"$fileId","filename":"$filename","contentType":"$contentType","size":$size,"url":"$fileUrl","previewImageUrl":null}}"""
            .toJsonResponse()
    }

    private fun siteMetaRoute(path: String, sitesBySlug: Map<String, String>): MockResponse? =
        when {
            path.startsWith("/api/host/sites/") && path.endsWith("/preview") -> {
                val slug = path.removePrefix("/api/host/sites/").removeSuffix("/preview")
                checkNotNull(sitesBySlug[slug])
                sitePreviewResponse("https://$slug.okou.app/")
            }
            path.startsWith("/api/host/sites/") && path.endsWith("/url") -> {
                val slug = path.removePrefix("/api/host/sites/").removeSuffix("/url")
                val id = checkNotNull(sitesBySlug[slug])
                """{"siteId":"$id","artifactId":"$id","publicSlug":"$slug","url":"https://$slug.okou.app/","isActive":true,"effectiveUrl":"https://$slug.okou.app/"}"""
                    .toJsonResponse()
            }
            path.startsWith("/api/artifacts/") && path.endsWith("/visibility") -> {
                val id = path.removePrefix("/api/artifacts/").removeSuffix("/visibility")
                val slug = checkNotNull(sitesBySlug.entries.firstOrNull { it.value == id }?.key)
                sitePolicy(id, "public", "viewer", "https://$slug.okou.app/")
            }
            else -> null
        }

    private fun ArtifactCatalogState.itemIds() = page?.items?.map { it.id }

    private fun ArtifactPreviewState?.textContent() = (this?.content as? ArtifactContent.Text)?.text

    @Test
    fun concurrentObserversRetainInactiveResourcesAndDoNotMutateLruOrder(): Unit =
        withKeyedCatalog(
            catalogFallback = "workspace",
            fileSource = { chatA },
            routes = { _, path ->
                if (path.endsWith("/relations/communications")) {
                    """{"items":[{"threadId":"$chatB","title":"Related to $path","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}"""
                        .toJsonResponse()
                } else null
            },
        ) {
            val ids = (1..9).map { "10000000-1000-4000-8000-" + it.toString().padStart(12, '0') }
            val queries = ids.map { Query(chatThreadId = it) }
            openCatalog(queries[0])
            for (i in 1..7) switchCatalog(queries[i])

            val beforeCatalog = catalogRequests.size
            assertEquals(listOf("art-${ids[0]}"), catalog(queries[0]).itemIds())
            withCollectors {
                val _ = collect(model.observeCatalog(queries[0]))
                runCurrent()
            }
            assertEquals(beforeCatalog, catalogRequests.size)

            switchCatalog(queries[8])
            assertNull(catalog(queries[0]).catalog)
            assertNotNull(catalog(queries[1]).catalog)

            for (id in listOf("doc-1", "doc-2", "doc-3")) selectText(id)
            val beforePreview = detailRequests.size
            assertNotNull(preview("doc-1")?.content)
            withCollectors {
                val _ = collect(model.observePreview("doc-1"))
                runCurrent()
            }
            assertEquals(beforePreview, detailRequests.size)

            selectText("doc-4")
            assertNull(preview("doc-1"))
            for (id in listOf("doc-2", "doc-3", "doc-4")) assertNotNull(id, preview(id)?.content)

            model.relatedWorkflowIds(chatA, setOf("referenced-workflow"))
            model.query(qA, debounce = false)
            model.observeCatalog(qA).first {
                it.page != null &&
                    it.reading == null &&
                    it.relatedChats.confirmed != null &&
                    !it.relatedChats.checking &&
                    it.workflows.confirmed != null &&
                    !it.workflows.checking
            }

            withCollectors {
                val observedA = collect(model.observeCatalog(qA))
                val beforeSwitch = catalogRequests.size
                runStep { switchCatalog(qB) }
                val inactiveA = observedA.last()
                assertEquals(qA, inactiveA.query)
                assertEquals(listOf("art-$chatA"), inactiveA.itemIds())
                assertNotNull(inactiveA.relatedChats.confirmed)
                assertNotNull(inactiveA.workflows.confirmed)
                assertNull(inactiveA.reading)
                assertEquals(beforeSwitch + 1, catalogRequests.size)

                runStep { model.relatedWorkflowIds(chatA, emptySet()) }
                assertNull(observedA.last().workflows.confirmed)
                assertNull(catalog(qA).workflows.confirmed)
            }
            model.setActive(false)
        }

    @Test
    fun inactiveChatRevocationEvictsAffectedCatalogAndPreviewsWhileRetainingOtherChats() {
        val gate = LatchGate()
        val sources = mapOf("art-a" to chatA, "art-b" to chatB)
        withKeyedCatalog(
            gates = listOf(gate),
            fileSource = { sources[it] },
            defaultBytes = null,
            routes = { _, path ->
                when {
                    path == "/api/artifacts/catalog/art-b-loading" -> {
                        gate.hold(8)
                        fileDetailResponse("art-b-loading", "Chat B loading note", chatB)
                    }
                    path.startsWith("/artifact-bytes/") ->
                        MockResponse().setBody("Body ${path.removePrefix("/artifact-bytes/")}")
                    else -> null
                }
            },
        ) {
            openCatalog(qA)
            selectText("art-a", chatA)
            selectText("art-unknown")
            switchCatalog(qB)
            selectText("art-b", chatB)

            withCollectors {
                val catA = collect(model.observeCatalog(qA))
                val catB = collect(model.observeCatalog(qB))
                val prevA = collect(model.observePreview("art-a"))
                val prevUnk = collect(model.observePreview("art-unknown"))
                val prevB = collect(model.observePreview("art-b"))
                val prevUnloaded = collect(model.observePreview("unloaded-other"))

                setUnavailable(chatA)
                assertEquals(fUnavail, catA.last().failedRead)
                assertNull(catA.last().catalog)
                assertNull(catA.last().relatedChats.confirmed)
                assertNull(catA.last().workflows.confirmed)
                assertNull(prevA.last())
                assertNull(prevUnk.last())
                assertNull(prevUnloaded.last())

                assertNull(catB.last().failedRead)
                assertEquals(listOf("art-$chatB"), catB.last().itemIds())
                assertNull(prevB.last()?.problem)
                assertEquals("Body art-b", prevB.last().textContent())

                selectAndRun("art-b-loading", chatB)
                gate.awaitEntered()
                setUnavailable(chatA, "chat-c")
                assertProblem("art-b-loading", null)
                gate.release.countDown()
                val actual = awaitContent<ArtifactContent.Text>("art-b-loading").textContent()
                assertEquals("Body art-b-loading", actual)

                selectText("art-b-unknown", chatB)
                setUnavailable(chatA, "chat-c", "chat-d")
                assertProblem("art-b-unknown", null)
                model.select("art-b", sourceChatId = chatB)
                assertEquals("Body art-b-unknown", preview("art-b-unknown").textContent())

                setUnavailable()
                assertNull(catA.last().failedRead)
                assertEquals(listOf("art-$chatA"), switchCatalog(qA).itemIds())

                setUnavailable(chatA)
                assertEquals(fUnavail, catA.last().failedRead)
                unavailable.value = emptySet()
                assertEquals(listOf("art-$chatA"), awaitCatalog(qA).itemIds())
            }
            model.setActive(false)
        }
    }

    @Test
    fun workspaceDenialNotifiesAllMountedAndResubscribedObserversAndClearResets() =
        withKeyedCatalog(catalogParam = "kind", fileSource = { null }, defaultBytes = "content") {
            openCatalog(qAll)
            selectText("art-all")
            switchCatalog(qFiles)
            selectText("art-file")

            withCollectors {
                val allCat = collect(model.observeCatalog(qAll))
                val filesCat = collect(model.observeCatalog(qFiles))
                val allPrev = collect(model.observePreview("art-all"))
                val filePrev = collect(model.observePreview("art-file"))

                denyWorkspace()
                for ((label, st) in listOf("all" to allCat.last(), "files" to filesCat.last())) {
                    assertEquals(label, fDenied, st.failedRead)
                    assertNull(label, st.catalog)
                }
                for ((label, st) in listOf("all" to allPrev.last(), "file" to filePrev.last())) {
                    assertEquals(label, pDenied, st?.problem)
                    assertNull(label, st?.content)
                }
                assertEquals(fDenied, catalog(qImages).failedRead)
                assertProblem("unmounted-art", pDenied)

                selectText("art-after-denial")
                selectText("art-after-denial-2")
                assertNotNull(preview("art-after-denial")?.content)
                assertProblem("art-after-denial", null)

                runStep { owners.clear() }
                assertNull(allCat.last().failedRead)
                assertNull(allCat.last().catalog)
                assertNull(allPrev.last())
                assertNull(filePrev.last())
                assertNull(catalog(qImages).failedRead)
                assertNull(catalog(qAll).catalog)
                for (id in listOf("unmounted-art", "art-after-denial", "art-after-denial-2")) {
                    assertNull(id, preview(id))
                }
                assertNull(model.saveResult.value)
            }
        }

    @Test
    fun catalogObserverIgnoresPreviewAndSaveMutations() {
        val checklistId = "art-checklist"
        val summaryId = "art-summary"
        val checklistBody = "# Release checklist\n- Verify tests\n"
        val ref = "checklist1.md"
        withKeyedCatalog(
            defaultBytes = "Summary body",
            routes = { _, path ->
                val bytesUrl = server.url("/artifact-bytes/$checklistId").toString()
                when (path) {
                    "/api/artifacts/catalog" ->
                        singleArtifactCatalogJson(checklistId).toJsonResponse()
                    "/api/artifacts/catalog/$checklistId" ->
                        fileDetailResponse(
                            checklistId,
                            "Release checklist",
                            filename = "checklist.md",
                            fileUrl = "/artifacts/$ref",
                        )
                    "/api/artifact-references/$ref" ->
                        """{"artifactId":"$checklistId","url":"$bytesUrl","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$bytesUrl","downloadAllowed":true,"filename":"checklist.md","contentType":"text/markdown","target":{"kind":"file","id":"$checklistId"}}"""
                            .toJsonResponse()
                    "/api/artifact-references/$ref/download" ->
                        """{"kind":"file","filename":"checklist.md","contentType":"text/markdown","url":"$bytesUrl"}"""
                            .toJsonResponse()
                    "/api/artifacts/catalog/$summaryId" -> fileDetailResponse(summaryId, "Summary")
                    "/artifact-bytes/$checklistId" -> MockResponse().setBody(checklistBody)
                    else -> null
                }
            },
        ) {
            openCatalog(qAll)
            withCollectors {
                val emissions = collect(model.observeCatalog(qAll))
                runCurrent()
                val baseline = emissions.size

                val saved = ByteArrayOutputStream()
                selectText(checklistId)
                model.save(checklistId) { saved }
                model.saveResult.first { it == (checklistId to ArtifactSaveResult.Saved) }
                assertEquals(checklistBody, saved.toString(Charsets.UTF_8.name()))
                runStep { selectText(summaryId) }
                assertEquals(baseline, emissions.size)
            }
            model.setActive(false)
        }
    }

    @Test
    fun reselectingSamePreviewInAnotherChatUpdatesSourceContextAndReloadsAfterEviction() =
        withKeyedCatalog(fileSource = { null }, defaultBytes = "Shared body") {
            model.setActive(true, showCatalog = false)
            selectText("art-shared", chatA)

            model.select("art-shared", sourceChatId = chatB)
            setUnavailable(chatA)
            assertProblem("art-shared", null)
            assertNotNull(preview("art-shared")?.content)

            setUnavailable(chatA, chatB)
            assertMissing("art-shared")

            assertNull(selectText("art-shared", "chat-c")?.problem)
            model.setActive(false)
        }

    @Test
    fun evictedChatSequenceBlocksNeighborReadsAndPreservesMissingAcrossResubscription(): Unit =
        withKeyedCatalog(
            catalogParam = "cursor",
            catalogFallback = "",
            fileSource = { if (it == "art-b") chatB else chatA },
            defaultBytes = "content",
            routes = { _, path ->
                when (path) {
                    "/api/artifacts/catalog" -> singleArtifactCatalogJson("seq-3").toJsonResponse()
                    "/api/artifacts/catalog/art-fail" -> MockResponse().setResponseCode(400)
                    else -> null
                }
            },
        ) {
            val firstItem = Item("seq-1", "Seq 1", Kind.File, null)
            val secondItem = Item("seq-2", "Seq 2", Kind.File, null)
            val entry = ArtifactPreviewEntry("seq-1", "Seq 1", item = firstItem)
            val entries = listOf(entry, ArtifactPreviewEntry("seq-2", "Seq 2", item = secondItem))
            val visit = ArtifactPreviewVisit(chatA, entries, 0, query = qA, cursor = "page-2")
            model.setActive(true, showCatalog = false)
            model.showArtifactVisit(visit)
            model.select("seq-1", firstItem, chatA)
            awaitContent<ArtifactContent.Text>("seq-1")
            model.previewStore.prepareNeighbors(visit, 0, ready = true)
            awaitContent<ArtifactContent.Text>("seq-2")

            withCollectors {
                val seq2 = collect(model.observePreview("seq-2"))
                setUnavailable(chatA)
                assertProblem("seq-1", pMissing)
                assertNull(seq2.last())

                val dBefore = detailRequests.size
                val cBefore = catalogRequests.size
                model.previewStore.prepareNeighbors(visit, 0, ready = true)
                model.previewStore.loadPreviewEdge(visit)
                selectAndRun("seq-2", chatA, secondItem)
                assertEquals(dBefore, detailRequests.size)
                assertEquals(cBefore, catalogRequests.size)
                assertEquals(pMissing, seq2.last()?.problem)
            }

            setUnavailable()
            model.showArtifactVisit(null)
            selectText("art-unsub", chatA)
            model.select("art-fail", Item("art-fail", "Fail", Kind.File, null), chatA)
            awaitProblem("art-fail", pUnavail)

            withCollectors {
                val failed = collect(model.observePreview("art-fail"))
                runCurrent()
                assertEquals(pUnavail, failed.last()?.problem)

                setUnavailable(chatA)
                assertNull(preview("art-unsub"))
                assertEquals(pMissing, failed.last()?.problem)
                assertNull(failed.last()?.item)

                val before = detailCount("art-unsub")
                selectAndRun("art-unsub", chatA)
                assertProblem("art-unsub", pMissing)
                assertEquals(before, detailCount("art-unsub"))

                setUnavailable()
                selectText("art-unsub", chatA, clear = true)
            }
            model.setActive(false)
        }

    @Test
    fun reenteringHubOnDifferentFilterClearsExpiredPreviousCatalogForMountedObserver() {
        val clock = TestTimeSource()
        withKeyedCatalog(snapshotClock = clock, catalogParam = "kind") {
            openCatalog(qAll)
            model.setActive(false)
            clock += 10.minutes
            withCollectors {
                val allStates = collect(model.observeCatalog(qAll))
                runStep { openCatalog(qFiles) }
                assertNull(allStates.last().catalog)
            }
            model.setActive(false)
        }
    }

    @Test
    fun successfulCatalogReadReconcilesMountedDeniedAndMissingObservers() {
        val personalStatus = AtomicInteger(200)
        withKeyedCatalog(
            catalogStatus = { if (it == chatA) personalStatus.get() else 200 },
            fileSource = { if (it == "art-project") chatB else chatA },
        ) {
            openCatalog(qA)
            selectText("art-personal", chatA)
            model.select(null)

            withCollectors {
                val prevA = collect(model.observePreview("art-personal"))
                runCurrent()
                personalStatus.set(404)
                runStep { reenterFailure(qA, fMissing) }
                assertNull(prevA.last())

                personalStatus.set(200)
                reenter(qA)
                runStep { awaitCatalog(qA, clear = true) }
                assertNull(prevA.last())
            }

            selectText("art-project", chatB)
            model.select(null)
            setUnavailable(chatA)

            withCollectors {
                val qAStates = collect(model.observeCatalog(qA))
                val qAllStates = collect(model.observeCatalog(qAll))
                val prevB = collect(model.observePreview("art-project"))
                runCurrent()
                denyWorkspace()
                assertEquals(fDenied, qAStates.last().failedRead)
                assertEquals(fDenied, qAllStates.last().failedRead)
                assertEquals(pDenied, prevB.last()?.problem)

                runStep { switchCatalog(qB, clear = true) }
                assertEquals(fUnavail, qAStates.last().failedRead)
                assertNull(qAllStates.last().failedRead)
                assertNull(prevB.last())
            }
            model.setActive(false)
        }
    }

    @Test
    fun keyedPreviewLinkEditorsEvictOnUnavailableChatAndPreserveSharedCacheOnChildClear() {
        val cachedId = "10000000-1000-4000-8000-000000000202"
        val healthyId = "10000000-1000-4000-8000-000000000203"
        val directId = "10000000-1000-4000-8000-000000000205"
        val previewReqs = CopyOnWriteArrayList<String>()
        val bySlug =
            mapOf("cached-a" to cachedId, "healthy-b" to healthyId, "direct-unavail" to directId)
        withKeyedCatalog(
            routes = { _, path ->
                when {
                    path == "/api/artifacts/catalog/$cachedId" ->
                        websiteDetail(cachedId, "Cached Site A", "cached-a", chatA)
                    path == "/api/artifacts/catalog/$healthyId" ->
                        websiteDetail(healthyId, "Healthy Site B", "healthy-b", chatB)
                    path == "/api/host/sites/direct-unavail/preview" -> {
                        previewReqs += path
                        MockResponse().setResponseCode(500)
                    }
                    else -> siteMetaRoute(path, bySlug)
                }
            },
        ) {
            val childOwners = ViewModelStore()
            val siblingOwners = ViewModelStore()
            try {
                model.setActive(true, showCatalog = false)
                model.select(cachedId, sourceChatId = chatA)
                val cachedSrc =
                    checkNotNull(awaitContent<ArtifactContent.HostedWeb>(cachedId)?.linkSource)
                model.select(healthyId, sourceChatId = chatB)
                val healthySrc =
                    checkNotNull(awaitContent<ArtifactContent.HostedWeb>(healthyId)?.linkSource)

                val cachedEd = readyEditor(cachedSrc)
                val healthyEd = readyEditor(healthySrc)

                setUnavailable(chatA)
                assertEditorEvicted(cachedEd, cachedSrc)
                assertEquals(ArtifactLinkPhase.Ready, healthyEd.state.value.phase)
                assertEquals(ArtifactAudience.PUBLIC, healthyEd.state.value.usable?.audience)
                assertSame(healthyEd, model.linkEditor(healthySrc))

                val directSrc =
                    ArtifactLinkSource.Website("https://direct-unavail.okou.app/".toHttpUrl())
                val directEd = readyEditor(directSrc)
                val directUrl = "https://direct-unavail.okou.app/report"
                selectAndRun(directUrl, chatA)
                assertProblem(directUrl, pMissing)
                assertTrue(previewReqs.isEmpty())
                assertEditorEvicted(directEd, directSrc)

                fun borrow() =
                    ArtifactCatalogModel(
                        api.artifacts,
                        sharedInlineImages = model.inlineImages,
                        sharedLinkEditors = model.linkEditors,
                    ) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                val child = borrow()
                val sibling = borrow()
                owners.put("child", child, childOwners)
                owners.put("sibling", sibling, siblingOwners)

                assertSame(healthyEd, child.linkEditor(healthySrc))
                runStep { childOwners.clear() }
                assertEquals(ArtifactLinkPhase.Ready, healthyEd.state.value.phase)
                assertSame(healthyEd, model.linkEditor(healthySrc))
                assertSame(healthyEd, sibling.linkEditor(healthySrc))

                runStep { owners.clear() }
                assertEquals(ArtifactLinkPhase.Idle, healthyEd.state.value.phase)
                assertNull(healthyEd.state.value.usable)
                assertNotSame(healthyEd, sibling.linkEditor(healthySrc))
            } finally {
                childOwners.clear()
                siblingOwners.clear()
            }
        }
    }

    @Test
    fun activeAndFailClosedEvictedPreviewsRecoverAcrossForegroundPausedAndInactiveStates() =
        withKeyedCatalog(
            fileSource = { if (it == "art-shared") null else chatA },
            defaultBytes = "# Recovered",
        ) {
            openCatalog(qA)

            selectText("art-personal", chatA)
            setUnavailable(chatA)
            assertProblem("art-personal", pMissing)
            setUnavailable()
            resumeText("art-personal")

            model.pause()
            setUnavailable(chatA)
            assertProblem("art-personal", pMissing)
            val whilePaused = detailCount("art-personal")
            setUnavailable()
            assertEquals(whilePaused, detailCount("art-personal"))
            model.resume()
            awaitContent<ArtifactContent.Text>("art-personal", clear = true)
            assertTrue(detailCount("art-personal") > whilePaused)

            withCollectors {
                val inactive = collect(model.observePreview("art-personal"))
                setUnavailable(chatA)
                assertEquals(pMissing, inactive.last()?.problem)
                model.setActive(false)
                setUnavailable()
                reopenText("art-personal", chatA)
            }

            model.select(null)
            setUnavailable(chatA)
            selectAndRun("art-uncached-1", chatA)
            assertProblem("art-uncached-1", pMissing)
            assertEquals(0, detailCount("art-uncached-1"))

            withCollectors {
                val failClosed = collect(model.observePreview("art-uncached-1"))
                selectAndRun(null)
                assertNull(failClosed.last())

                selectAndRun("art-uncached-2", chatA)
                assertProblem("art-uncached-2", pMissing)
                assertEquals(0, detailCount("art-uncached-2"))

                setUnavailable()
                selectText("art-uncached-2", chatA, clear = true)
                assertEquals(1, detailCount("art-uncached-2"))
            }

            model.select(null)
            reenter(qA)
            awaitCatalog(qA)
            selectText("art-shared")
            setUnavailable(chatA)
            assertProblem("art-shared", pMissing)
            selectText("art-shared", chatB, clear = true)
            model.setActive(false)
        }

    @Test
    fun workspaceDenialRecoveryReloadsActivePreviewAndDemotesUnavailableChatPreviewsToMissing() =
        withKeyedCatalog(fileSource = { if (it == "art-project") chatB else chatA }) {
            openCatalog(qA)
            selectText("art-personal", chatA)
            model.select(null)
            setUnavailable(chatA)
            switchCatalog(qB)
            selectText("art-project", chatB)

            withCollectors {
                val personalStates = collect(model.observePreview("art-personal"))
                runCurrent()
                assertNull(personalStates.last())

                denyWorkspace()
                assertEquals(pDenied, personalStates.last()?.problem)
                assertProblem("art-project", pDenied)

                val before = detailCount("art-personal")
                runStep { switchCatalog(qAll, clear = true) }
                assertNull(personalStates.last())
                assertEquals(before, detailCount("art-personal"))

                resumeText("art-project")
                setUnavailable()
                assertNull(personalStates.last())
            }

            model.select(null)
            switchCatalog(qA)
            selectText("art-personal", chatA)
            setUnavailable(chatA)
            assertProblem("art-personal", pMissing)
            denyWorkspace()
            assertProblem("art-personal", pDenied)

            val beforeRecovery = detailCount("art-personal")
            runStep { switchCatalog(qB, clear = true) }
            assertProblem("art-personal", pMissing)
            assertEquals(beforeRecovery, detailCount("art-personal"))

            setUnavailable()
            resumeText("art-personal")
            assertEquals(beforeRecovery + 1, detailCount("art-personal"))
            model.setActive(false)
        }

    @Test
    fun sameIdReselectToUnavailableChatFailsClosedAndCatalogMissingDoesNotMaskDirectPreview() {
        val personalStatus = AtomicInteger(200)
        withKeyedCatalog(
            initialUnavailable = setOf(chatA),
            catalogStatus = { if (it == chatA) personalStatus.get() else 200 },
            fileSource = { if (it == "art-shared") null else chatA },
            routes = { _, path ->
                if (path == "/api/artifacts/catalog/art-personal") {
                    fileDetailResponse("art-personal", "Personal File", chatA)
                } else null
            },
        ) {
            model.setActive(true, showCatalog = false)
            selectText("art-shared", chatB)
            selectAndRun("art-shared", chatA)
            assertMissing("art-shared")

            setUnavailable()
            selectText("art-shared", chatA, clear = true)

            model.select(null)
            model.pause()
            model.select("art-shared", sourceChatId = chatB)
            val overlay =
                ArtifactPreviewVisit(
                    artifactDocumentImageScope("art-shared"),
                    listOf(ArtifactPreviewEntry("doc-img", "Doc Image")),
                    0,
                )
            assertTrue(model.previewStore.openDocumentVisit("art-shared", "doc-img", overlay))
            setUnavailable(chatA)
            assertNotNull(model.previewStore.documentOverlay)
            assertTrue(preview("art-shared")?.content is ArtifactContent.Text)
            setUnavailable()
            model.resume()

            model.select(null)
            reenter(qA)
            awaitCatalog(qA)
            selectText("art-personal", chatA)
            model.select(null)

            personalStatus.set(404)
            reenterFailure(qA, fMissing)
            assertNull(preview("art-personal"))

            val actual = selectText("art-personal", chatA, clear = true)?.info?.item?.title
            assertEquals("Personal File", actual)
            model.setActive(false)
        }
    }

    @Test
    fun outlivingSaveRevocationUpdatesInactiveMountedImageWithoutResurrectingBitmap() {
        val decoded = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val pngBytes = samplePng()
        val memoryCache =
            ApplicationProvider.getApplicationContext<Context>().imageLoader.memoryCache
        val revokeMounted = AtomicBoolean(false)
        val revokeCached = AtomicBoolean(false)
        val mountedGate = LatchGate()
        val cachedGate = LatchGate()
        withKeyedCatalog(
            gates = listOf(mountedGate, cachedGate),
            routes = { url, path ->
                when {
                    path == "/api/web/file-url" &&
                        url.queryParameter("file_id") == "upload-mounted" ->
                        if (revokeMounted.get()) {
                            mountedGate.hold(8)
                            MockResponse().setResponseCode(403)
                        } else
                            fileUrlResponse(server.url("/downloads/upload-mounted.png").toString())
                    path == "/api/web/file-url" &&
                        url.queryParameter("file_id") == "upload-cached" ->
                        if (revokeCached.get()) {
                            cachedGate.hold(8)
                            MockResponse().setResponseCode(404)
                        } else
                            fileUrlResponse(server.url("/downloads/upload-cached.png").toString())
                    path.startsWith("/downloads/") -> pngResponse(pngBytes)
                    else -> null
                }
            },
        ) {
            suspend fun loadAndRetain(fileId: String, filename: String, keyName: String): String {
                val id =
                    ChatAttachmentReference(fileId, filename, "image/png").attachmentPreviewId()
                model.select(id, sourceChatId = chatA)
                val loaded =
                    model.observePreview(id).first {
                        it?.content is ArtifactContent.OriginalImage && it.access?.save != null
                    }
                val cacheKey = MemoryCache.Key(keyName)
                if (memoryCache != null)
                    memoryCache[cacheKey] = MemoryCache.Value(decoded.asImage())
                val source = loaded?.content as ArtifactContent.OriginalImage
                model.previewStore.retainDecodedImage(id, source, decoded, cacheKey)
                return id
            }

            model.setActive(true, showCatalog = false)

            val mountedId = loadAndRetain("upload-mounted", "mounted.png", "test-revoked-mounted")
            withCollectors {
                val states = collect(model.observePreview(mountedId))
                revokeMounted.set(true)
                model.save(mountedId) { ByteArrayOutputStream() }
                runCurrent()
                mountedGate.awaitEntered()
                mountedGate.release.countDown()
                model.saveResult.first { it == (mountedId to ArtifactSaveResult.Denied) }
                runCurrent()
                val revoked = checkNotNull(states.last())
                assertEquals(pDenied, revoked.problem)
                assertNull(revoked.content)
                assertNull(revoked.access)
            }

            val cachedId = loadAndRetain("upload-cached", "cached.png", "test-revoked-cached")
            revokeCached.set(true)
            model.save(cachedId) { ByteArrayOutputStream() }
            runCurrent()
            cachedGate.awaitEntered()
            selectAndRun(null)

            withCollectors {
                val states = collect(model.observePreview(cachedId))
                runCurrent()
                assertTrue(states.last()?.content is ArtifactContent.Image)
                cachedGate.release.countDown()
                model.saveResult.first { it == null }
                runCurrent()
                assertNull(states.last())
            }
            model.setActive(false)
        }
    }

    @Test
    fun postInfoUnavailableChatFailsClosedBeforeContentAndEvictsLinkEditor() {
        val bytesReqs = CopyOnWriteArrayList<String>()
        val coverReqs = CopyOnWriteArrayList<String>()
        val siteId = "art-hidden-site"
        withKeyedCatalog(
            initialUnavailable = setOf(chatA),
            defaultBytes = null,
            routes = { _, path ->
                when {
                    path == "/api/artifacts/catalog" ->
                        singleArtifactCatalogJson("art-hidden-file").toJsonResponse()
                    path == "/api/artifacts/catalog/art-hidden-file" ->
                        fileDetailResponse("art-hidden-file", "Hidden File", chatA)
                    path == "/api/artifacts/catalog/$siteId" ->
                        websiteDetail(
                            siteId,
                            "Hidden Site",
                            "secret-site",
                            chatA,
                            server.url("/site-cover/secret.png").toString(),
                        )
                    path.startsWith("/artifact-bytes/") -> {
                        bytesReqs += path
                        MockResponse().setBody("Sensitive body")
                    }
                    path.startsWith("/site-cover/") -> {
                        coverReqs += path
                        MockResponse().setResponseCode(404)
                    }
                    else -> siteMetaRoute(path, mapOf("secret-site" to siteId))
                }
            },
        ) {
            openCatalog(qAll)

            model.select("art-hidden-file")
            assertNull(awaitProblem("art-hidden-file", pMissing)?.content)
            assertTrue(bytesReqs.isEmpty())

            val address = "https://secret-site.okou.app/".toHttpUrl()
            val siteSrc = ArtifactLinkSource.Website(address, siteId, 1, artifactId = siteId)
            val siteEd = readyEditor(siteSrc)
            model.select(siteId)
            assertNull(awaitProblem(siteId, pMissing)?.content)
            assertTrue(coverReqs.isEmpty())
            assertEditorEvicted(siteEd, siteSrc)

            setUnavailable()
            pauseResume()
            val actualValue =
                awaitContent<ArtifactContent.HostedWeb>(siteId, clear = true)?.info?.item?.title
            assertEquals("Hidden Site", actualValue)
            val actual = selectText("art-hidden-file", clear = true).textContent()
            assertEquals("Sensitive body", actual)
            assertEquals(listOf("/artifact-bytes/art-hidden-file"), bytesReqs)
            model.setActive(false)
        }
    }

    @Test
    fun offMainPdfReleaseDispatchesToMainAndClearedModelIgnoresLateRelease() {
        val pdfId = "10000000-1000-4000-8000-000000000109"
        withKeyedCatalog(
            defaultBytes = "%PDF-1.7 off-main",
            routes = { _, path ->
                if (path == "/api/artifacts/catalog/$pdfId") {
                    fileDetailResponse(
                        pdfId,
                        "Off-main PDF",
                        chatA,
                        "/artifact-bytes/off-main.pdf",
                        "off-main.pdf",
                        "application/pdf",
                        fileId = "file-off-main-1",
                        size = 64,
                    )
                } else null
            },
        ) {
            model.setActive(true, showCatalog = false)
            val mainThread = Thread.currentThread()
            var sawPdf = false
            var clearThread: Thread? = null
            val previewFlow = model.observePreview(pdfId)
            val observer =
                scope.launch(Dispatchers.Unconfined) {
                    previewFlow.collect { state ->
                        if (state?.content is ArtifactContent.Pdf) sawPdf = true
                        else if (sawPdf && state?.content == null && clearThread == null) {
                            clearThread = Thread.currentThread()
                        }
                    }
                }
            try {
                model.select(pdfId, Item(pdfId, "Off-main PDF", Kind.Pdf, null))
                val firstSrc =
                    (awaitContent<ArtifactContent.Pdf>(pdfId)?.content as ArtifactContent.Pdf)
                        .source
                val offMainPin = checkNotNull(firstSrc.pin())
                runStep { model.pause() }
                assertSame(firstSrc, (previewFlow.value?.content as? ArtifactContent.Pdf)?.source)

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

                model.resume()
                val secondSrc =
                    (awaitContent<ArtifactContent.Pdf>(pdfId)?.content as ArtifactContent.Pdf)
                        .source
                val latePin = checkNotNull(secondSrc.pin())
                owners.clear()
                withContext(Dispatchers.IO) { latePin.close() }
                runCurrent()
                assertNull(previewFlow.value)
            } finally {
                observer.cancel()
            }
        }
    }

    @Test
    fun evictedSelectedPreviewRecoversOnResumeAndSameIdReselectWhileUnavailableChatStaysFailClosed() {
        val personalStatus = AtomicInteger(200)
        val allStatus = AtomicInteger(200)
        val gateRenew = AtomicBoolean(false)
        val changes = MutableSharedFlow<ArtifactCatalogChanges>(extraBufferCapacity = 4)
        val renewGate = LatchGate()
        withKeyedCatalog(
            catalogChanges = changes,
            catalogStatus = {
                when (it) {
                    chatA -> personalStatus.get()
                    null -> allStatus.get()
                    else -> 200
                }
            },
            fileSource = { if (it == "art-project") chatB else chatA },
            defaultBytes = "# Body",
            gates = listOf(renewGate),
            routes = { _, path ->
                when (path) {
                    "/api/artifacts/catalog/art-denied" -> MockResponse().setResponseCode(403)
                    "/api/artifacts/catalog/art-video" -> {
                        if (gateRenew.get()) renewGate.hold(8)
                        fileDetailResponse(
                            "art-video",
                            "Clip",
                            bytePath = "/artifact-bytes/clip.mp4",
                            filename = "clip.mp4",
                            contentType = "video/mp4",
                        )
                    }
                    else -> null
                }
            },
        ) {
            model.select("art-project", sourceChatId = chatB)
            model.setActive(true, showCatalog = false)
            awaitContent<ArtifactContent.Text>("art-project")
            denyWorkspace()
            assertProblem("art-project", pDenied)
            resumeText("art-project")
            denyWorkspace()
            assertProblem("art-project", pDenied)
            reopenText("art-project", chatB)

            model.setActive(false)
            model.select(null)
            openCatalog(qA)
            selectText("art-personal", chatA)
            setUnavailable(chatA)
            denyWorkspace()
            val before = detailCount("art-personal")
            runStep { pauseResume() }
            assertEquals(fDenied, catalog(qA).failedRead)
            assertProblem("art-personal", pDenied)
            selectAndRun("art-personal", chatA)
            assertEquals(before, detailCount("art-personal"))
            assertProblem("art-personal", pDenied)

            unavailable.value = emptySet()
            switchCatalog(qB, clear = true)
            switchCatalog(qA)
            selectText("art-personal", chatA, clear = true)
            personalStatus.set(404)
            reenterFailure(qA, fMissing)
            assertProblem("art-personal", pMissing)
            reopenText("art-personal", chatA)
            reenterFailure(qA, fMissing)
            assertProblem("art-personal", pMissing)
            personalStatus.set(200)
            resumeText("art-personal")
            awaitCatalog(qA, clear = true)

            val deniedItem = Item("art-denied", "Denied Doc", Kind.File, null)
            model.select("art-denied", deniedItem, chatA)
            awaitProblem("art-denied", pDenied)
            val afterDenied = detailCount("art-denied")
            model.select("art-denied", deniedItem, chatA)
            setUnavailable(chatA)
            assertProblem("art-denied", pDenied)
            assertNull(preview("art-denied")?.item)
            assertTrue(changes.tryEmit(ArtifactCatalogChange(resync = true)))
            selectAndRun("art-denied", chatA, deniedItem)
            setUnavailable()
            selectAndRun("art-denied", chatA, deniedItem)
            assertProblem("art-denied", pDenied)
            assertEquals(afterDenied, detailCount("art-denied"))

            model.select(null)
            switchCatalog(qAll)
            selectText("art-personal", clear = true)
            setUnavailable(chatA)
            allStatus.set(403)
            denyWorkspace()
            val duringDenial = detailCount("art-personal")
            pauseResume()
            awaitFailure(qAll, fDenied, settled = true)
            selectAndRun("art-personal")
            assertEquals(duringDenial, detailCount("art-personal"))
            assertProblem("art-personal", pDenied)

            allStatus.set(200)
            pauseResume()
            runStep { awaitCatalog(qAll, clear = true) }
            assertEquals(duringDenial, detailCount("art-personal"))
            assertProblem("art-personal", pMissing)

            setUnavailable()
            assertNull(preview("art-personal"))
            model.setActive(false)
            val hydrated = Item("art-personal", "Personal File", Kind.File, null)
            model.select("art-personal", hydrated)
            assertEquals(hydrated, preview("art-personal")?.item)
            assertNull(problem("art-personal"))
            model.setActive(true, showCatalog = false)
            awaitContent<ArtifactContent.Text>("art-personal", clear = true)

            model.select(null)
            model.select("art-video", sourceChatId = chatA)
            awaitContent<ArtifactContent.Media>("art-video", clear = true)
            setUnavailable(chatA)
            val videoBefore = detailCount("art-video")
            assertNull(model.previewStore.renewMediaAccess("art-video"))
            assertEquals(videoBefore, detailCount("art-video"))

            setUnavailable()
            pauseResume()
            awaitContent<ArtifactContent.Media>("art-video", clear = true)
            gateRenew.set(true)
            val inFlight = scope.async { model.previewStore.renewMediaAccess("art-video") }
            runCurrent()
            renewGate.awaitEntered()
            setUnavailable(chatA)
            renewGate.release.countDown()
            assertNull(inFlight.await())
            runCurrent()
            assertMissing("art-video")
            model.setActive(false)
        }
    }

    @Test
    fun hostedWebMetadataDoesNotEvictCachedTextDocumentsWhileFourthDocumentStillEvictsLru() {
        val siteId = "10000000-1000-4000-8000-000000000301"
        val slidesId = "10000000-1000-4000-8000-000000000302"
        val bySlug = mapOf("site-one" to siteId, "slides-two" to slidesId)
        val gateDocOne = AtomicBoolean(false)
        val gateDocTwo = AtomicBoolean(false)
        val docOneGate = LatchGate()
        val docTwoGate = LatchGate()
        withKeyedCatalog(
            fileSource = { chatA },
            gates = listOf(docOneGate, docTwoGate),
            routes = { _, path ->
                when {
                    path == "/api/artifacts/catalog/$siteId" ->
                        websiteDetail(siteId, "Site One", "site-one", chatA)
                    path == "/api/artifacts/catalog/$slidesId" ->
                        websiteDetail(
                            slidesId,
                            "Slides Two",
                            "slides-two",
                            chatA,
                            kind = "presentation",
                        )
                    path == "/api/artifacts/catalog/doc-1" && gateDocOne.get() -> {
                        docOneGate.hold(8)
                        null
                    }
                    path == "/api/artifacts/catalog/doc-2" && gateDocTwo.get() -> {
                        docTwoGate.hold(8)
                        null
                    }
                    path == "/artifact-bytes/doc-1" && gateDocOne.get() ->
                        MockResponse().setBody("Updated body for doc-1")
                    path.startsWith("/artifact-bytes/") ->
                        MockResponse().setBody("Body for ${path.removePrefix("/artifact-bytes/")}")
                    else -> siteMetaRoute(path, bySlug)
                }
            },
        ) {
            model.setActive(true, showCatalog = false)
            assertEquals("Body for doc-1", selectText("doc-1", chatA).textContent())
            assertEquals("Body for doc-2", selectText("doc-2", chatA).textContent())
            assertEquals("Body for doc-3", selectText("doc-3", chatA).textContent())

            model.select(siteId, sourceChatId = chatA)
            val siteSrc = checkNotNull(awaitContent<ArtifactContent.HostedWeb>(siteId)?.linkSource)
            model.select(slidesId, sourceChatId = chatA)
            assertNotNull(awaitContent<ArtifactContent.HostedWeb>(slidesId))
            val siteEditor = readyEditor(siteSrc)

            gateDocOne.set(true)
            model.select("doc-1", sourceChatId = chatA)
            assertEquals("Body for doc-1", preview("doc-1").textContent())
            runCurrent()
            docOneGate.awaitEntered()
            assertEquals("Body for doc-1", preview("doc-1").textContent())
            docOneGate.release.countDown()
            val refreshed =
                model.observePreview("doc-1").first { it.textContent() == "Updated body for doc-1" }
            assertEquals("Updated body for doc-1", refreshed.textContent())

            assertEquals("Body for doc-4", selectText("doc-4", chatA).textContent())
            gateDocTwo.set(true)
            model.select("doc-2", sourceChatId = chatA)
            assertNull(preview("doc-2").textContent())
            runCurrent()
            docTwoGate.awaitEntered()
            assertNull(preview("doc-2").textContent())
            docTwoGate.release.countDown()
            assertEquals(
                "Body for doc-2",
                awaitContent<ArtifactContent.Text>("doc-2").textContent(),
            )

            setUnavailable(chatA)
            assertEditorEvicted(siteEditor, siteSrc)
            model.setActive(false)
        }
    }
}
