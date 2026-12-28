package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactContent as Content
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.chat.ChatAttachmentReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactPdfPreviewCatalogTest {
    private fun countingBody(counter: AtomicInteger, body: String): MockResponse {
        counter.incrementAndGet()
        return MockResponse().setBody(body)
    }

    private val createdAt = "2026-12-10T10:00:00.000Z"

    private fun ArtifactsTestApi.catalogFile(
        id: String,
        title: String,
        filename: String,
        fileId: String = "file-$filename",
        url: String = server.url("/artifact-bytes/$filename").toString(),
        contentType: String = "application/pdf",
        size: Long = 64,
        updatedAt: String = createdAt,
        previewImageUrl: String? = null,
    ) =
        server.fileDetailResponse(
            id,
            title,
            TEST_CHAT_PERSONAL,
            filename = filename,
            fileId = fileId,
            fileUrl = url,
            contentType = contentType,
            size = size,
            createdAt = createdAt,
            updatedAt = updatedAt,
            previewImageUrl = previewImageUrl,
        )

    private suspend fun ArtifactCatalogModel.awaitPdfSource(id: String): ArtifactPdfFile =
        (awaitContent<Content.Pdf>(id).content as Content.Pdf).source

    @Test
    fun catalogModelLoadsPdfEnforcesPreviewOnlyAndDefersUncachedNeighbor() {
        val pdfId = "10000000-1000-4000-8000-000000000091"
        val neighborId = "10000000-1000-4000-8000-000000000092"
        val pdfDownloads = AtomicInteger()
        val neighborDownloads = AtomicInteger()
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(
                    pdfId,
                    "spec.pdf",
                    ByteArray(0),
                    "pdfspec001.pdf",
                    size = 64,
                    contentType = "application/pdf",
                    downloadAllowed = false,
                    body = { countingBody(pdfDownloads, "%PDF-1.7 spec") },
                )
                file(
                    neighborId,
                    "neighbor.pdf",
                    ByteArray(0),
                    size = 128,
                    contentType = "application/octet-stream",
                    date = "2026-12-10T09:00:00.000Z",
                    body = { countingBody(neighborDownloads, "%PDF-1.7 neighbor") },
                )
            }
            val item1 = Item(pdfId, "Spec PDF", Kind.File, null)
            val item2 = Item(neighborId, "Neighbor PDF", Kind.File, null)
            val visit =
                ArtifactPreviewVisit(
                    TEST_CHAT_PERSONAL,
                    listOf(item1.previewEntry(), item2.previewEntry()),
                    start = 0,
                )
            model.showArtifactVisit(visit)
            model.select(pdfId, item1)

            val preview = model.awaitContent<Content.Pdf>(pdfId)
            assertEquals(Kind.Pdf, preview.item?.kind)
            assertAllTrue(preview.isPdf, preview.isFullScreenMedia)
            assertTrue(preview.access?.previewOnly == true)
            assertNull(preview.access?.save)
            assertEquals("%PDF-1.7 spec", (preview.content as Content.Pdf).source.file.readText())
            assertEquals(1, pdfDownloads.get())

            model.previewStore.prepareNeighbors(visit, index = 0, ready = true)
            val prepared = model.awaitContent<Content.PreparedPdf>(neighborId)
            assertNull(prepared.access?.save)
            assertEquals(0, neighborDownloads.get())

            // Selecting the prepared neighbor promotes it to a full download.
            visit.selectedIndex = 1
            model.select(neighborId, item2)
            val promoted = model.awaitContent<Content.Pdf>(neighborId)
            assertFalse((promoted.content as Content.Pdf).prepared)
            assertEquals(1, neighborDownloads.get())
        }
    }

    @Test
    fun catalogModelPreservesPinnedActivePdfAcrossPauseAndSwitchesToReplacedFileOnRefresh() {
        val pdfId = "10000000-1000-4000-8000-000000000094"
        val fileVersion = AtomicInteger(1)
        val infoRequests = AtomicInteger()
        val v1Downloads = AtomicInteger()
        val v2Downloads = AtomicInteger()
        withPreviewCatalog { api, model ->
            api.onPath("/api/artifacts/catalog/$pdfId") {
                val requestNumber = infoRequests.incrementAndGet()
                if (fileVersion.get() == 1) {
                    val title =
                        if (requestNumber == 1) "Versioned PDF" else "Versioned PDF (checked)"
                    val signedUrl =
                        api.server.url(
                            "/artifact-bytes/spec-v1.pdf?X-Amz-Signature=sig$requestNumber",
                        )
                    val signedCover =
                        api.server.url(
                            "/artifact-bytes/spec-v1-cover.png?X-Amz-Signature=cov$requestNumber",
                        )
                    api.catalogFile(
                        pdfId,
                        title,
                        "spec.pdf",
                        "file-v1",
                        signedUrl.toString(),
                        previewImageUrl = signedCover.toString(),
                    )
                } else {
                    api.catalogFile(
                        pdfId,
                        "Versioned PDF v2",
                        "spec.pdf",
                        "file-v2",
                        api.server.url("/artifact-bytes/spec-v2.pdf").toString(),
                        updatedAt = "2026-12-10T10:05:00.000Z",
                    )
                }
            }
            api.onPath("/artifact-bytes/spec-v1.pdf") {
                countingBody(v1Downloads, "%PDF-v1")
            }
            api.onPath("/artifact-bytes/spec-v2.pdf") {
                countingBody(v2Downloads, "%PDF-v2")
            }

            model.select(pdfId, Item(pdfId, "Versioned PDF", Kind.Pdf, null))
            val v1Source = model.awaitPdfSource(pdfId)
            val v1File = v1Source.file
            assertEquals("%PDF-v1", v1File.readText())
            assertEquals(1, v1Downloads.get())

            // Simulate a mounted PdfViewerPage holding its pin across Save/Share/background.
            checkNotNull(v1Source.pin()).use { _ ->
                model.pause()
                val pausedContent = model.observePreview(pdfId).value?.content as? Content.Pdf
                assertSame(v1Source, pausedContent?.source)

                model.resume()
                model.observePreview(pdfId).first { it?.item?.title == "Versioned PDF (checked)" }
                runCurrent()
                val resumedContent = model.observePreview(pdfId).value?.content as Content.Pdf
                assertSame(v1Source, resumedContent.source)
                assertEquals(1, v1Downloads.get())
            }
            // Resumed readPreview re-attached to the exact same active Read.
            checkNotNull(v1Source.pin()).close()

            // Replacing the artifact's underlying file on refresh selects a new cache key.
            fileVersion.set(2)
            model.pause()
            model.resume()
            val replaced =
                model.observePreview(pdfId).first { state ->
                    val pdf = state?.content as? Content.Pdf
                    pdf != null && pdf.source.file != v1File
                }
            val v2Source = (replaced?.content as Content.Pdf).source
            val v2File = v2Source.file
            assertNotSame(v1Source, v2Source)
            assertNotEquals(v1Source.cacheKey, v2Source.cacheKey)
            assertEquals("%PDF-v2", v2File.readText())
            assertEquals(1, v2Downloads.get())
            assertTrue(v2File.isFile)
        }
    }

    @Test
    fun fileAccessPromotedPdfUpdatesInfoKindAndSurvivesSignedUrlRefresh() {
        val pdfId = "10000000-1000-4000-8000-000000000095"
        val fileId = "file-promoted-1"
        val detailCalls = AtomicInteger()
        val referenceCalls = AtomicInteger()
        val pdfDownloads = AtomicInteger()
        val demoteToText = AtomicBoolean()
        withPreviewCatalog { api, model ->
            api.onPath("/api/artifacts/catalog/$pdfId") {
                val n = detailCalls.incrementAndGet()
                api.catalogFile(
                    pdfId,
                    "Promoted Report v$n",
                    "report",
                    fileId,
                    "/artifacts/promotepdf",
                    "application/octet-stream",
                    128,
                    previewImageUrl = api.server.url("/cover.png?sig=$n").toString(),
                )
            }
            api.onPath("/api/artifact-references/promotepdf") {
                val n = referenceCalls.incrementAndGet()
                val asText = demoteToText.get()
                val ext = if (asText) "txt" else "pdf"
                val sig = if (asText) "txt$n" else "sig$n"
                val filename = "report.$ext"
                val url = api.server.url("/artifact-bytes/$filename?X-Amz-Signature=$sig")
                val download = api.server.url("/artifact-bytes/$filename?sig=$n")
                val type = if (asText) "text/plain" else "application/pdf"
                """{"artifactId":"$pdfId","url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$download","downloadAllowed":true,"filename":"$filename","contentType":"$type","target":{"kind":"file","id":"$fileId"}}"""
                    .toJsonResponse()
            }
            api.onPath("/artifact-bytes/report.pdf") {
                countingBody(pdfDownloads, "%PDF-1.7 promoted")
            }
            api.onPath("/artifact-bytes/report.txt") {
                MockResponse().setBody("Now plain text")
            }

            model.select(pdfId, Item(pdfId, "Promoted Report", Kind.File, null))
            val preview = model.awaitContent<Content.Pdf>(pdfId)
            assertEquals(Kind.Pdf, preview.item?.kind)
            assertEquals(Kind.Pdf, preview.info?.item?.kind)
            assertEquals("file-promoted-1", preview.info?.mediaFileId)
            assertEquals(Kind.Pdf, model.knownArtifactKind(pdfId))
            val source = (preview.content as Content.Pdf).source
            assertEquals(1, pdfDownloads.get())

            // Pause + resume with a rotated signed URL must keep Pdf kind continuously and
            // must not evict or re-download the cached PDF.
            val observedKinds = mutableListOf<Kind?>()
            checkNotNull(source.pin()).use { _ ->
                model.pause()
                model.resume()
                val collector =
                    model.observePreview(pdfId).first { state ->
                        observedKinds.add(state?.item?.kind)
                        state?.item?.title == "Promoted Report v2" &&
                            referenceCalls.get() >= 2 &&
                            state.content is Content.Pdf
                    }
                runCurrent()
                assertEquals(Kind.Pdf, collector?.info?.item?.kind)
                val message = "Expected item.kind to remain Pdf across refresh, saw $observedKinds"
                assertTrue(message, observedKinds.all { it == Kind.Pdf })
                assertEquals(1, pdfDownloads.get())
            }

            // If the server changes the file's MIME away from PDF, revert cleanly to File.
            demoteToText.set(true)
            model.pause()
            model.resume()
            val demoted = model.awaitContent<Content.Text>(pdfId)
            assertEquals(Kind.File, demoted.item?.kind)
            assertEquals(Kind.File, demoted.info?.item?.kind)
        }
    }

    @Test
    fun catalogPdfDemotesWhenReferenceResolvesNonPdfAndSaveNormalizesOctetStreamPdf() {
        val demotedId = "10000000-1000-4000-8000-000000000096"
        val octetPdfId = "10000000-1000-4000-8000-000000000097"
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(
                    demotedId,
                    "notes.pdf",
                    "Actually plain text".toByteArray(),
                    "misnamepdf",
                    contentType = "application/octet-stream",
                    refContentType = "text/plain",
                    path = "/artifact-bytes/notes.txt",
                )
                file(
                    octetPdfId,
                    "Quarterly.pdf",
                    "%PDF-1.7 octet".toByteArray(),
                    "octetpdf01",
                    contentType = "application/octet-stream",
                    path = "/artifact-bytes/quarterly.pdf",
                )
            }
            api.onPath("/api/web/file-url") {
                fileUrlResponse(api.server.url("/artifact-bytes/quarterly.pdf").toString())
            }
            model.select(demotedId, Item(demotedId, "Misnamed Notes", Kind.Pdf, null))
            val demoted = model.awaitContent<Content.Text>(demotedId)
            assertEquals(Kind.File, demoted.item?.kind)
            assertEquals(Kind.File, demoted.info?.item?.kind)
            assertEquals(false, demoted.isPdf)

            model.select(octetPdfId, Item(octetPdfId, "Octet PDF", Kind.Pdf, null))
            val octetLoaded = model.awaitContent<Content.Pdf>(octetPdfId)
            assertEquals("application/pdf", octetLoaded.access?.save?.contentType)

            val chatPdfId =
                ChatAttachmentReference(
                        "chat-octet-pdf",
                        "Quarterly.pdf",
                        "application/octet-stream",
                    )
                    .attachmentPreviewId()
            val chatInfo = api.artifacts.info(chatPdfId)
            assertEquals("application/pdf", chatInfo.resolvedAccess?.save?.contentType)
        }
    }

    @Test
    fun closedPdfReopensCleanlyAfterReplacementOrTypeChange() {
        val artifactId = "10000000-1000-4000-8000-000000000104"
        val siteConvertedId = "10000000-1000-4000-8000-000000000105"
        val documentMode = AtomicReference("pdf-v1")
        val siteMode = AtomicBoolean()
        withPreviewCatalog { api, model ->
            api.onPath("/api/artifacts/catalog/$artifactId") {
                when (val mode = documentMode.get()) {
                    "pdf-v1",
                    "pdf-v2" -> {
                        val version = mode.removePrefix("pdf-")
                        api.catalogFile(
                            artifactId,
                            "Doc $version",
                            "doc.pdf",
                            "file-$version",
                            api.server.url("/artifact-bytes/closed-$version.pdf").toString(),
                            updatedAt =
                                if (version == "v1") createdAt else "2026-12-10T10:05:00.000Z",
                        )
                    }
                    "image" ->
                        """{"id":"$artifactId","title":"Doc Image","kind":"image","createdAt":"$createdAt","updatedAt":"2026-12-10T10:08:00.000Z","sourceChatThreadId":"$TEST_CHAT_PERSONAL","thumbnail":null,"model":null,"provider":null,"file":{"id":"file-closed-img","filename":"doc.png","contentType":"image/png","size":16,"url":"${api.server.url("/artifact-bytes/closed.png")}","previewImageUrl":null}}"""
                            .toJsonResponse()
                    else ->
                        api.catalogFile(
                            artifactId,
                            "Doc Text",
                            "doc.txt",
                            "file-txt",
                            api.server.url("/artifact-bytes/closed.txt").toString(),
                            "text/plain",
                            16,
                            updatedAt = "2026-12-10T10:10:00.000Z",
                        )
                }
            }
            api.onPath("/api/artifacts/catalog/$siteConvertedId") {
                if (!siteMode.get()) {
                    api.catalogFile(
                        siteConvertedId,
                        "Deck PDF",
                        "deck.pdf",
                        url = api.server.url("/artifact-bytes/site-pdf.pdf").toString(),
                    )
                } else {
                    """{"id":"$siteConvertedId","title":"Deck Site","kind":"hosted-site","createdAt":"$createdAt","updatedAt":"2026-12-10T10:05:00.000Z","sourceChatThreadId":"$TEST_CHAT_PERSONAL","thumbnail":null,"site":{"id":"$siteConvertedId","slug":"fixture","publicSlug":"fixture","url":"https://fixture.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}"""
                        .toJsonResponse()
                }
            }
            api.onPath("/api/host/sites/fixture/preview") {
                sitePreviewResponse("https://fixture.okou.app/")
            }
            api.onPath("/artifact-bytes/closed-v1.pdf") {
                MockResponse().setBody("%PDF-v1")
            }
            api.onPath("/artifact-bytes/closed-v2.pdf") {
                MockResponse().setBody("%PDF-v2")
            }
            api.onPath("/artifact-bytes/closed.png") {
                MockResponse().setBody("PNG")
            }
            api.onPath("/artifact-bytes/closed.txt") {
                MockResponse().setBody("plain text")
            }
            api.onPath("/artifact-bytes/site-pdf.pdf") {
                MockResponse().setBody("%PDF-site")
            }

            // 1. Replace PDF while closed -> reopening fetches v2 under its new cache key.
            model.select(artifactId)
            val v1Source = model.awaitPdfSource(artifactId)
            assertEquals("%PDF-v1", v1Source.file.readText())

            model.select(null)
            documentMode.set("pdf-v2")
            model.select(artifactId)
            val v2Source = model.awaitPdfSource(artifactId)
            assertNotEquals(v1Source.cacheKey, v2Source.cacheKey)
            assertEquals("%PDF-v2", v2Source.file.readText())

            // 2. Demote PDF to Image while closed -> reopening renders image cleanly.
            model.select(null)
            documentMode.set("image")
            model.select(artifactId)
            assertEquals(
                Kind.Image,
                model.awaitContent<Content.OriginalImage>(artifactId).item?.kind,
            )

            // 3. Cache PDF again, close, then demote to plain text -> reopening renders text.
            model.select(null)
            documentMode.set("pdf-v2")
            model.select(artifactId)
            model.awaitContent<Content.Pdf>(artifactId)
            model.select(null)
            documentMode.set("text")
            model.select(artifactId)
            assertEquals(Kind.File, model.awaitContent<Content.Text>(artifactId).item?.kind)

            // 4. Convert PDF to hosted site while closed -> reopening loads hosted web preview.
            model.select(siteConvertedId)
            model.awaitContent<Content.Pdf>(siteConvertedId)

            model.select(null)
            siteMode.set(true)
            model.select(siteConvertedId)
            val actualKind = model.awaitContent<Content.HostedWeb>(siteConvertedId).item?.kind
            assertEquals(Kind.Website, actualKind)
        }
    }

    @Test fun queuedRefreshKeepsTheNewPdfAvailableToTheViewer() = checkPdfRefresh(duringLoad = true)

    @Test
    fun refreshAfterPdfLoadKeepsTheFileUntilTheViewerMounts() = checkPdfRefresh(duringLoad = false)

    private fun checkPdfRefresh(duringLoad: Boolean) =
        checkRefreshBeforeViewerPin(
            duringLoad,
            "queued.pdf",
            "application/pdf",
            "%PDF-1.7 queued",
        ) {
            (it as Content.Pdf).source
        }

    @Test
    fun queuedRefreshKeepsTheNewImageAvailableToTheViewer() = checkImageRefresh(duringLoad = true)

    @Test
    fun refreshAfterImageLoadKeepsTheFileUntilTheViewerMounts() =
        checkImageRefresh(duringLoad = false)

    private fun checkImageRefresh(duringLoad: Boolean) =
        checkRefreshBeforeViewerPin(duringLoad, "queued.png", "image/png", "PNG") {
            (it as Content.OriginalImage).source
        }

    private fun checkRefreshBeforeViewerPin(
        duringLoad: Boolean,
        filename: String,
        contentType: String,
        body: String,
        sourceOf: (Content) -> PinnedDiskFile,
    ) {
        val id = "10000000-1000-4000-8000-000000000110"
        val attempts = AtomicInteger()
        val started = Channel<Int>(Channel.UNLIMITED)
        val first = CountDownLatch(1)
        val followUp = CountDownLatch(1)
        withPreviewCatalog { api, model ->
            api.onPath("/api/artifacts/catalog/$id") {
                val attempt = attempts.incrementAndGet()
                check(started.trySend(attempt).isSuccess)
                when (attempt) {
                    1 -> {
                        check(first.await(8, TimeUnit.SECONDS))
                        api.catalogFile(id, filename, filename, contentType = contentType)
                    }
                    in 2..4 -> {
                        check(followUp.await(8, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(503)
                    }
                    else -> MockResponse().setResponseCode(403)
                }
            }
            api.onPath("/artifact-bytes/$filename") {
                MockResponse().setBody(body)
            }

            releaseLatches(first, followUp) {
                val preview = model.observePreview(id)
                model.select(id)
                assertEquals(1, started.receive())
                if (duringLoad) model.previewStore.refreshActivePreviews()
                first.countDown()
                val content = checkNotNull(preview.first { it?.content != null }?.content)
                if (!duringLoad) {
                    runCurrent()
                    model.previewStore.refreshActivePreviews()
                }
                assertEquals(2, started.receive())

                // The viewer has not mounted yet. Its first pin must still succeed.
                assertSame(content, preview.value?.content)
                val source = sourceOf(content)
                checkNotNull(source.pin()).use { assertEquals(body, source.file.readText()) }
                followUp.countDown()
                assertSame(content, model.awaitProblem(id, ArtifactProblem.Temporary).content)
                assertEquals(4, attempts.get())
                checkNotNull(source.pin()).close()

                model.previewStore.refreshActivePreviews()
                val denied = model.awaitProblem(id, ArtifactProblem.Denied)
                assertAllNull(denied.content, denied.access)
                runCurrent()
                assertNull(source.pin())
                assertEquals(5, attempts.get())
            }
        }
    }

    @Test
    fun refreshKeepsTheOriginalImageUntilItsLastViewerCloses() {
        val id = "10000000-1000-4000-8000-000000000111"
        val refresh = LatchGate()
        val requests = AtomicInteger()
        withPreviewCatalog { api, model ->
            api.onPath("/api/artifacts/catalog/$id") {
                if (requests.incrementAndGet() > 1) refresh.hold(10)
                api.catalogFile(id, "Photo", "photo.png", contentType = "image/png")
            }
            api.onPath("/artifact-bytes/photo.png") {
                MockResponse().setBody("PNG")
            }

            releaseLatches(refresh.release) {
                model.select(id)
                val original =
                    model.awaitContent<Content.OriginalImage>(id).content as Content.OriginalImage
                val preview = model.observePreview(id)
                checkNotNull(original.source.pin()).use { _ ->
                    checkNotNull(original.source.pin()).use { _ ->
                        model.previewStore.refreshActivePreviews()
                        runCurrent()
                        assertTrue(refresh.started.await(10, TimeUnit.SECONDS))
                    }
                    assertSame(original, preview.value?.content)
                    assertEquals("PNG", original.source.file.readText())
                }
                runCurrent()
                assertNull(original.source.pin())
                assertTrue(preview.value?.content is Content.PreparedImage)
                assertNotNull(preview.value?.readStartedAt)
                refresh.release.countDown()
                val restored =
                    model.awaitContent<Content.OriginalImage>(id).content as Content.OriginalImage
                assertNotSame(original.source, restored.source)
                checkNotNull(restored.source.pin()).close()
            }
        }
    }

    @Test
    fun releasingLastPdfPinAfterPauseOrDeactivateClearsDeadHandleBeforeResume() {
        val pdfId = "10000000-1000-4000-8000-000000000108"
        val refreshGate = LatchGate()
        val downloads = AtomicInteger()
        val gateRefresh = AtomicBoolean(false)
        withPreviewCatalog { api, model ->
            api.onPath("/api/artifacts/catalog/$pdfId") {
                if (gateRefresh.get()) refreshGate.hold(10)
                api.catalogFile(pdfId, "Lifecycle PDF", "lifecycle.pdf")
            }
            api.onPath("/artifact-bytes/lifecycle.pdf") {
                countingBody(downloads, "%PDF-1.7 lifecycle")
            }

            releaseLatches(refreshGate.release) {
                model.select(pdfId, Item(pdfId, "Lifecycle PDF", Kind.Pdf, null))
                val firstSource = model.awaitPdfSource(pdfId)
                assertEquals(1, downloads.get())

                fun assertHandleCleared(source: ArtifactPdfFile) {
                    assertNull(source.pin())
                    assertNull(model.observePreview(pdfId).value?.content)
                    assertNull(model.observePreview(pdfId).value?.readStartedAt)
                }

                // Order 1 (config change): ON_STOP pause() runs before ON_DESTROY unmounts viewer.
                val rotationPin = checkNotNull(firstSource.pin())
                model.pause()
                runCurrent()
                val actual = (model.observePreview(pdfId).value?.content as? Content.Pdf)?.source
                assertSame(firstSource, actual)
                rotationPin.close()
                assertHandleCleared(firstSource)

                // ON_START resume() reopens from disk cache without re-downloading.
                model.resume()
                val secondSource = model.awaitPdfSource(pdfId)
                assertNotSame(firstSource, secondSource)
                assertEquals(1, downloads.get())

                // Order 2 (tab switch / source detour): viewer unmounts before setActive(false).
                checkNotNull(secondSource.pin()).close()
                model.setActive(false)
                runCurrent()
                assertHandleCleared(secondSource)

                model.setActive(true, showCatalog = false)
                val thirdSource = model.awaitPdfSource(pdfId)
                assertNotSame(secondSource, thirdSource)
                assertEquals(1, downloads.get())

                // Order 3: releasing an unpinned handle during an active refresh keeps
                // readStartedAt so loading skeleton timing is preserved.
                checkNotNull(thirdSource.pin()).use { _ ->
                    gateRefresh.set(true)
                    model.previewStore.refreshActivePreviews()
                    runCurrent()
                    assertTrue(refreshGate.started.await(10, TimeUnit.SECONDS))
                }
                runCurrent()
                val inFlight = model.observePreview(pdfId).first { it?.content == null }
                assertNotNull(inFlight?.readStartedAt)
                refreshGate.release.countDown()
                assertNotSame(thirdSource, model.awaitPdfSource(pdfId))
            }
        }
    }
}
