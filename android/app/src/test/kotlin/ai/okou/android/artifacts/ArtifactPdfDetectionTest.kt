package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.ArtifactApiFixture as ArtifactApi
import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.artifacts.ArtifactCatalogModel as CatalogModel
import ai.okou.android.artifacts.ArtifactContent as Content
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.chat.*
import ai.okou.android.chat.ChatAttachmentReference as AttachmentRef
import ai.okou.android.testImageContext
import android.net.Uri
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*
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
@Config(sdk = [35])
class ArtifactPdfDetectionTest {
    private fun withPdfCatalog(
        files: ArtifactFileRoutes.() -> Unit = {},
        routes: ChatApi.(String?) -> MockResponse? = { null },
        block: suspend TestScope.(ChatApi, ArtifactApi, CatalogModel) -> Unit,
    ) =
        withArtifactCatalogFixture(
            configure = { api, _ ->
                val fileRoutes = ArtifactFileRoutes(api).apply(files)
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath
                    fileRoutes.resolve(path) ?: api.routes(path) ?: previous(request)
                }
            },
            block = block,
        )

    private fun ArtifactFileRoutes.pdf(
        id: String,
        filename: String,
        text: String = "",
        ref: String? = null,
        path: String = "/artifact-bytes/$filename",
        downloadAllowed: Boolean = true,
        deny: () -> Boolean = { false },
        body: (() -> MockResponse)? = null,
    ) =
        file(
            id,
            filename,
            text.toByteArray(),
            ref,
            size = maxOf(64L, text.length.toLong()),
            contentType = "application/pdf",
            path = path,
            downloadAllowed = downloadAllowed,
            deny = deny,
            body = body,
        )

    private fun countingBody(counter: AtomicInteger, body: String): () -> MockResponse = {
        counter.incrementAndGet()
        MockResponse().setBody(body)
    }

    private fun visitOf(vararg items: Item) =
        ArtifactPreviewVisit(
            CHAT_PERSONAL,
            items.map { ArtifactPreviewEntry(it.id, it.title, item = it) },
            0,
        )

    private val createdAt = "2026-12-10T10:00:00.000Z"

    private fun ChatApi.catalogPdf(
        id: String,
        title: String,
        filename: String,
        fileId: String = "file-$filename",
        url: Any = server.url("/artifact-bytes/$filename"),
        contentType: String = "application/pdf",
        size: Int = 64,
        updatedAt: String = createdAt,
        previewImageUrl: Any? = null,
    ): MockResponse {
        val cover = previewImageUrl?.let { "\"$it\"" } ?: "null"
        return """{"id":"$id","title":"$title","kind":"file","createdAt":"$createdAt","updatedAt":"$updatedAt","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"$fileId","filename":"$filename","contentType":"$contentType","size":$size,"url":"$url","previewImageUrl":$cover}}"""
            .toJsonResponse()
    }

    private fun withLocalPdfVisit(
        localFilename: String,
        localContent: String,
        attachmentId: String,
        attachmentName: String,
        routes: ChatApi.(String?) -> MockResponse?,
        leadingEntries: (ArtifactApi) -> List<ArtifactPreviewEntry> = { emptyList() },
        block: suspend TestScope.(CatalogModel, ArtifactPreviewVisit, String, Item) -> Unit,
    ) {
        val localPdf =
            File(testImageContext().cacheDir, localFilename).apply { writeText(localContent) }
        try {
            withPdfCatalog(routes = routes) { _, fixture, model ->
                val attachment =
                    AttachmentRef(attachmentId, attachmentName, "application/pdf", 128L)
                val pdfId = attachment.attachmentPreviewId()
                val pdfItem = Item(pdfId, attachment.filename, Kind.Pdf, null)
                val pdfEntry = ArtifactPreviewEntry(pdfId, attachment.filename, localPdf, pdfItem)
                val visit =
                    ArtifactPreviewVisit(CHAT_PERSONAL, leadingEntries(fixture) + pdfEntry, 0)
                model.showArtifactVisit(visit)
                block(model, visit, pdfId, pdfItem)
            }
        } finally {
            localPdf.delete()
        }
    }

    private fun fileUrlJson(url: Any): String =
        """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","publicUrl":null,"previewImageUrl":null}"""

    private suspend inline fun <reified T : Content> CatalogModel.await(
        id: String,
    ): ArtifactPreviewState = checkNotNull(observePreview(id).first { it?.content is T })

    private suspend fun CatalogModel.awaitPdfSource(id: String): ArtifactPdfFile =
        (await<Content.Pdf>(id).content as Content.Pdf).source

    private suspend fun CatalogModel.awaitProblem(
        id: String,
        problem: ArtifactProblem,
    ): ArtifactPreviewState? = observePreview(id).first { it?.problem == problem }

    @Test
    fun detectsPdfByMimeTypeAndExtensionAcrossArtifactsAndDrafts() {
        assertEquals(Kind.Pdf, fileArtifactKind("application/pdf", "document"))
        assertEquals(Kind.Pdf, fileArtifactKind("application/pdf; charset=utf-8", "document"))
        assertEquals(Kind.Pdf, fileArtifactKind("application/octet-stream", "Report.PDF"))
        assertEquals(Kind.Pdf, fileArtifactKind("", "quarterly.pdf"))
        assertEquals(Kind.File, fileArtifactKind("text/plain", "notes.pdf"))
        assertEquals(Kind.File, fileArtifactKind("application/octet-stream", "archive.bin"))
        assertEquals(Kind.Zip, fileArtifactKind("application/octet-stream", "archive.zip"))
        assertEquals(Kind.Zip, fileArtifactKind("application/zip", "bundle"))

        for (url in
            listOf(
                "https://app.okou.ai/artifacts/j0cekeay38.pdf",
                "/api/web/file-url?file_id=file-pdf-1&filename=spec.pdf",
                "https://cdn.okou.io/artifacts/j0cekeay38.pdf",
            )) {
            val parsed = parseMessageArtifact(url, "https://app.okou.ai")
            assertEquals(Kind.Pdf, parsed?.kind)
            assertFalse(checkNotNull(parsed).mayRenderInlineMedia)
        }

        val chatAttachment = AttachmentRef("f-1", "brief.pdf", "application/octet-stream")
        assertEquals(Kind.Pdf, parsePreviewTarget(chatAttachment.attachmentPreviewId()).directKind)
        val previewState = ArtifactPreviewState(chatAttachment.attachmentPreviewId(), item = null)
        assertAllTrue(previewState.isPdf, previewState.isFullScreenMedia)

        val mimeDraft = DraftChatAttachment("k1", "unnamed", "application/pdf")
        assertTrue(mimeDraft.isAttachmentPdf)
        assertEquals("application/pdf", mimeDraft.resolvedContentType())

        val extDraft = DraftChatAttachment("k2", "Design.PDF", "application/octet-stream")
        assertTrue(extDraft.isAttachmentPdf)
        assertEquals("application/pdf", extDraft.resolvedContentType())

        assertFalse(DraftChatAttachment("k3", "fake.pdf", "text/plain").isAttachmentPdf)
        assertFalse(DraftChatAttachment("k4", "notes.txt", "text/plain").isAttachmentPdf)
    }

    @Test
    fun validatePdfExternalLinkAllowsOnlyHttpHttpsAndMailto() {
        val https = validatePdfExternalLink(Uri.parse("https://example.com/report?page=2"))
        assertTrue(https is PdfExternalLink.Web)
        assertEquals("https://example.com/report?page=2", https?.displayDestination)

        val http = validatePdfExternalLink(Uri.parse("http://example.com/docs"))
        assertTrue(http is PdfExternalLink.Web)

        val mailto = validatePdfExternalLink(Uri.parse("mailto:team@example.com?subject=Hi"))
        assertTrue(mailto is PdfExternalLink.Mail)
        assertEquals("team@example.com", mailto?.displayDestination)

        for (unsafe in
            listOf(
                "",
                "   ",
                "javascript:alert(1)",
                "file:///data/local/tmp/secret",
                "content://ai.okou.android.chat-attachments/secret",
                "intent://scan/#Intent;scheme=zxing;end",
                "tel:+15551234567",
                "data:text/html,<h1>x</h1>",
            )) {
            val diagnostic = "Expected unsafe URI rejected: $unsafe"
            assertNull(diagnostic, validatePdfExternalLink(Uri.parse(unsafe)))
        }
    }

    @Test
    fun catalogModelLoadsPdfEnforcesPreviewOnlyAndDefersUncachedNeighbor() {
        val pdfId = "10000000-1000-4000-8000-000000000091"
        val neighborId = "10000000-1000-4000-8000-000000000092"
        val pdfDownloads = AtomicInteger()
        val neighborDownloads = AtomicInteger()
        withArtifactFileCatalog({
            val body = countingBody(pdfDownloads, "%PDF-1.7 spec")
            pdf(pdfId, "spec.pdf", ref = "pdfspec001.pdf", downloadAllowed = false, body = body)
            file(
                neighborId,
                "neighbor.pdf",
                ByteArray(0),
                size = 128,
                contentType = "application/octet-stream",
                date = "2026-12-10T09:00:00.000Z",
                body = countingBody(neighborDownloads, "%PDF-1.7 neighbor"),
            )
        }) { model ->
            val item1 = Item(pdfId, "Spec PDF", Kind.File, null)
            val item2 = Item(neighborId, "Neighbor PDF", Kind.File, null)
            val visit = visitOf(item1, item2)
            model.showArtifactVisit(visit)
            model.select(pdfId, item1)

            val preview = model.await<Content.Pdf>(pdfId)
            assertEquals(Kind.Pdf, preview.item?.kind)
            assertAllTrue(preview.isPdf, preview.isFullScreenMedia)
            assertTrue(preview.access?.previewOnly == true)
            assertNull(preview.access?.save)
            assertEquals("%PDF-1.7 spec", (preview.content as Content.Pdf).source.file.readText())
            assertEquals(1, pdfDownloads.get())

            model.previewStore.prepareNeighbors(visit, index = 0, ready = true)
            val prepared = model.await<Content.PreparedPdf>(neighborId)
            assertNull(prepared.access?.save)
            assertEquals(0, neighborDownloads.get())

            // Selecting the prepared neighbor promotes it to a full download.
            visit.selectedIndex = 1
            model.select(neighborId, item2)
            val promoted = model.await<Content.Pdf>(neighborId)
            assertFalse((promoted.content as Content.Pdf).prepared)
            assertEquals(1, neighborDownloads.get())
        }
    }

    @Test
    fun catalogModelRetiresVisiblePdfPreviewOnChatLossOrRevocationWithoutDeletingDiskCache() {
        val pdfId = "10000000-1000-4000-8000-000000000093"
        var denied = false
        val unavailableThreads = MutableStateFlow<Set<String>>(emptySet())
        withArtifactFileCatalog(
            unavailableThreads = unavailableThreads,
            query = ArtifactQuery(chatThreadId = CHAT_PERSONAL),
            setup = { pdf(pdfId, "private.pdf", "%PDF-private", deny = { denied }) },
        ) { model ->
            val pdfItem = Item(pdfId, "Private PDF", Kind.Pdf, null)
            model.select(pdfId, pdfItem)
            val cachedFile = model.awaitPdfSource(pdfId).file
            assertTrue(cachedFile.isFile)

            // Evicting the owning chat retires the visible preview while keeping the
            // app-owned disk cache intact (matching image and video cache policy).
            unavailableThreads.value = setOf(CHAT_PERSONAL)
            val missing = model.awaitProblem(pdfId, ArtifactProblem.Missing)
            assertAllNull(missing?.content, missing?.access)
            assertTrue(cachedFile.isFile)

            // Re-open, then revoke access with 403 and confirm UI/access retirement.
            runStep { unavailableThreads.value = emptySet() }
            model.select(null)
            model.select(pdfId, pdfItem)
            val reopenedFile = model.awaitPdfSource(pdfId).file
            assertTrue(reopenedFile.isFile)

            denied = true
            model.pause()
            model.resume()
            val revoked = model.awaitProblem(pdfId, ArtifactProblem.Denied)
            assertAllNull(revoked?.content, revoked?.access)
            assertTrue(reopenedFile.isFile)
        }
    }

    @Test
    fun catalogModelPreservesPinnedActivePdfAcrossPauseAndSwitchesToReplacedFileOnRefresh() {
        val pdfId = "10000000-1000-4000-8000-000000000094"
        var fileVersion = 1
        val infoRequests = AtomicInteger()
        val v1Downloads = AtomicInteger()
        val v2Downloads = AtomicInteger()
        withPdfCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$pdfId" -> {
                        val requestNumber = infoRequests.incrementAndGet()
                        if (fileVersion == 1) {
                            val title =
                                if (requestNumber == 1) "Versioned PDF"
                                else "Versioned PDF (checked)"
                            val signedUrl =
                                server.url(
                                    "/artifact-bytes/spec-v1.pdf?X-Amz-Signature=sig$requestNumber",
                                )
                            val signedCover =
                                server.url(
                                    "/artifact-bytes/spec-v1-cover.png?X-Amz-Signature=cov$requestNumber",
                                )
                            catalogPdf(
                                pdfId,
                                title,
                                "spec.pdf",
                                "file-v1",
                                signedUrl,
                                previewImageUrl = signedCover,
                            )
                        } else {
                            catalogPdf(
                                pdfId,
                                "Versioned PDF v2",
                                "spec.pdf",
                                "file-v2",
                                server.url("/artifact-bytes/spec-v2.pdf"),
                                updatedAt = "2026-12-10T10:05:00.000Z",
                            )
                        }
                    }
                    "/artifact-bytes/spec-v1.pdf" -> countingBody(v1Downloads, "%PDF-v1")()
                    "/artifact-bytes/spec-v2.pdf" -> countingBody(v2Downloads, "%PDF-v2")()
                    else -> null
                }
            },
        ) { _, _, model ->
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
            fileVersion = 2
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
    fun thumbnailSkipsCoilDecodeForDirectPdfUrls() = runChatApiTest { api ->
        val pdfFetches = AtomicInteger()
        val previous = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/direct.pdf") {
                pdfFetches.incrementAndGet()
                MockResponse().setBody("%PDF-1.7 direct")
            } else {
                previous(request)
            }
        }
        val directPdfUrl =
            api.server.url("/artifact-bytes/direct.pdf?X-Amz-Signature=sig1").toString()
        val read = api.service.artifacts.thumbnail(directPdfUrl, edge = 120)
        assertNull(checkNotNull(read).image)
        assertEquals(0, pdfFetches.get())
    }

    @Test
    fun fileAccessPromotedPdfUpdatesInfoKindAndSurvivesSignedUrlRefresh() {
        val pdfId = "10000000-1000-4000-8000-000000000095"
        val fileId = "file-promoted-1"
        val detailCalls = AtomicInteger()
        val referenceCalls = AtomicInteger()
        val pdfDownloads = AtomicInteger()
        var demoteToText = false
        withPdfCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$pdfId" -> {
                        val n = detailCalls.incrementAndGet()
                        catalogPdf(
                            pdfId,
                            "Promoted Report v$n",
                            "report",
                            fileId,
                            "/artifacts/promotepdf",
                            "application/octet-stream",
                            128,
                            previewImageUrl = server.url("/cover.png?sig=$n"),
                        )
                    }
                    "/api/artifact-references/promotepdf" -> {
                        val n = referenceCalls.incrementAndGet()
                        val ext = if (demoteToText) "txt" else "pdf"
                        val sig = if (demoteToText) "txt$n" else "sig$n"
                        val filename = "report.$ext"
                        val url = server.url("/artifact-bytes/$filename?X-Amz-Signature=$sig")
                        val download = server.url("/artifact-bytes/$filename?sig=$n")
                        val type = if (demoteToText) "text/plain" else "application/pdf"
                        """{"artifactId":"$pdfId","url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$download","downloadAllowed":true,"filename":"$filename","contentType":"$type","target":{"kind":"file","id":"$fileId"}}"""
                            .toJsonResponse()
                    }
                    "/artifact-bytes/report.pdf" ->
                        countingBody(pdfDownloads, "%PDF-1.7 promoted")()
                    "/artifact-bytes/report.txt" -> MockResponse().setBody("Now plain text")
                    else -> null
                }
            },
        ) { _, _, model ->
            model.select(pdfId, Item(pdfId, "Promoted Report", Kind.File, null))
            val preview = model.await<Content.Pdf>(pdfId)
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
                expectCurrent { assertEquals(Kind.Pdf, collector?.info?.item?.kind) }
                val message = "Expected item.kind to remain Pdf across refresh, saw $observedKinds"
                assertTrue(message, observedKinds.all { it == Kind.Pdf })
                assertEquals(1, pdfDownloads.get())
            }

            // If the server changes the file's MIME away from PDF, revert cleanly to File.
            demoteToText = true
            model.pause()
            model.resume()
            val demoted = model.await<Content.Text>(pdfId)
            assertEquals(Kind.File, demoted.item?.kind)
            assertEquals(Kind.File, demoted.info?.item?.kind)
        }
    }

    @Test
    fun catalogPdfDemotesWhenReferenceResolvesNonPdfAndSaveNormalizesOctetStreamPdf() {
        val demotedId = "10000000-1000-4000-8000-000000000096"
        val octetPdfId = "10000000-1000-4000-8000-000000000097"
        withPdfCatalog(
            files = {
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
            },
            routes = { path ->
                if (path == "/api/web/file-url")
                    fileUrlJson(server.url("/artifact-bytes/quarterly.pdf")).toJsonResponse()
                else null
            },
        ) { api, _, model ->
            model.select(demotedId, Item(demotedId, "Misnamed Notes", Kind.Pdf, null))
            val demoted = model.await<Content.Text>(demotedId)
            assertEquals(Kind.File, demoted.item?.kind)
            assertEquals(Kind.File, demoted.info?.item?.kind)
            assertEquals(false, demoted.isPdf)

            model.select(octetPdfId, Item(octetPdfId, "Octet PDF", Kind.Pdf, null))
            val octetLoaded = model.await<Content.Pdf>(octetPdfId)
            assertEquals("application/pdf", octetLoaded.access?.save?.contentType)

            val chatPdfId =
                AttachmentRef("chat-octet-pdf", "Quarterly.pdf", "application/octet-stream")
                    .attachmentPreviewId()
            val chatInfo = api.service.artifacts.info(chatPdfId)
            assertEquals("application/pdf", chatInfo.resolvedAccess?.save?.contentType)
        }
    }

    @Test
    fun reopeningCachedPdfAndSwipingBackInPagerReuseDiskCacheWithoutRedownloading() {
        val pdfId = "10000000-1000-4000-8000-000000000101"
        val middleId = "10000000-1000-4000-8000-000000000102"
        val farId = "10000000-1000-4000-8000-000000000103"
        val pdfDownloads = AtomicInteger()
        withArtifactFileCatalog({
            val body = countingBody(pdfDownloads, "%PDF-1.7 cached-once")
            pdf(pdfId, "spec.pdf", path = "/artifact-bytes/cached-spec.pdf", body = body)
            file(
                middleId,
                "mid.txt",
                "middle".toByteArray(),
                contentType = "text/plain",
                date = "2026-12-10T09:00:00.000Z",
            )
            file(
                farId,
                "far.txt",
                "far".toByteArray(),
                contentType = "text/plain",
                date = "2026-12-10T08:00:00.000Z",
            )
        }) { model ->
            val itemPdf = Item(pdfId, "Cached Spec", Kind.Pdf, null)
            val itemMid = Item(middleId, "Middle Note", Kind.File, null)
            val itemFar = Item(farId, "Far Note", Kind.File, null)

            // Open, close, and reopen must hit the disk cache without re-downloading.
            model.select(pdfId, itemPdf)
            val firstFile = model.awaitPdfSource(pdfId).file
            assertEquals("%PDF-1.7 cached-once", firstFile.readText())
            assertEquals(1, pdfDownloads.get())

            model.select(null)
            assertTrue("Expected cached PDF preserved across close", firstFile.isFile)

            val visit = visitOf(itemPdf, itemMid, itemFar)
            model.showArtifactVisit(visit)
            model.select(pdfId, itemPdf)
            val reopened = model.awaitPdfSource(pdfId)
            assertEquals("%PDF-1.7 cached-once", reopened.file.readText())
            assertEquals(1, pdfDownloads.get())

            // Leaving the window releases the live PDF handle but preserves the disk copy.
            visit.selectedIndex = 2
            model.select(farId, itemFar)
            model.await<Content.Text>(farId)
            runStep { model.previewStore.prepareNeighbors(visit, index = 2, ready = true) }
            assertNull(reopened.pin())

            visit.selectedIndex = 1
            model.select(middleId, itemMid)
            model.await<Content.Text>(middleId)
            model.previewStore.prepareNeighbors(visit, index = 1, ready = true)
            val neighborLoaded =
                model.observePreview(pdfId).first { state ->
                    val content = state?.content
                    content is Content.Pdf && content.prepared
                }
            val neighborPdf = neighborLoaded?.content as Content.Pdf
            assertEquals("%PDF-1.7 cached-once", neighborPdf.source.file.readText())
            assertEquals(1, pdfDownloads.get())
        }
    }

    @Test
    fun closedPdfReopensCleanlyAfterReplacementOrTypeChange() {
        val artifactId = "10000000-1000-4000-8000-000000000104"
        val siteConvertedId = "10000000-1000-4000-8000-000000000105"
        var mode = "pdf-v1"
        var siteMode = false
        withPdfCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$artifactId" ->
                        when (mode) {
                            "pdf-v1",
                            "pdf-v2" -> {
                                val version = mode.removePrefix("pdf-")
                                catalogPdf(
                                    artifactId,
                                    "Doc $version",
                                    "doc.pdf",
                                    "file-$version",
                                    server.url("/artifact-bytes/closed-$version.pdf"),
                                    updatedAt =
                                        if (version == "v1") createdAt
                                        else "2026-12-10T10:05:00.000Z",
                                )
                            }
                            "image" ->
                                """{"id":"$artifactId","title":"Doc Image","kind":"image","createdAt":"$createdAt","updatedAt":"2026-12-10T10:08:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"model":null,"provider":null,"file":{"id":"file-closed-img","filename":"doc.png","contentType":"image/png","size":16,"url":"${server.url("/artifact-bytes/closed.png")}","previewImageUrl":null}}"""
                                    .toJsonResponse()
                            else ->
                                catalogPdf(
                                    artifactId,
                                    "Doc Text",
                                    "doc.txt",
                                    "file-txt",
                                    server.url("/artifact-bytes/closed.txt"),
                                    "text/plain",
                                    16,
                                    updatedAt = "2026-12-10T10:10:00.000Z",
                                )
                        }
                    "/api/artifacts/catalog/$siteConvertedId" ->
                        if (!siteMode) {
                            catalogPdf(
                                siteConvertedId,
                                "Deck PDF",
                                "deck.pdf",
                                url = server.url("/artifact-bytes/site-pdf.pdf"),
                            )
                        } else {
                            """{"id":"$siteConvertedId","title":"Deck Site","kind":"hosted-site","createdAt":"$createdAt","updatedAt":"2026-12-10T10:05:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"site":{"id":"$siteConvertedId","slug":"fixture","publicSlug":"fixture","url":"https://fixture.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}"""
                                .toJsonResponse()
                        }
                    "/api/host/sites/fixture/preview" ->
                        """{"url":"https://fixture.okou.app/","expiresAt":null,"previewImageUrl":null}"""
                            .toJsonResponse()
                    "/artifact-bytes/closed-v1.pdf" -> MockResponse().setBody("%PDF-v1")
                    "/artifact-bytes/closed-v2.pdf" -> MockResponse().setBody("%PDF-v2")
                    "/artifact-bytes/closed.png" -> MockResponse().setBody("PNG")
                    "/artifact-bytes/closed.txt" -> MockResponse().setBody("plain text")
                    "/artifact-bytes/site-pdf.pdf" -> MockResponse().setBody("%PDF-site")
                    else -> null
                }
            },
        ) { _, _, model ->
            // 1. Replace PDF while closed -> reopening fetches v2 under its new cache key.
            model.select(artifactId)
            val v1Source = model.awaitPdfSource(artifactId)
            assertEquals("%PDF-v1", v1Source.file.readText())

            model.select(null)
            mode = "pdf-v2"
            model.select(artifactId)
            val v2Source = model.awaitPdfSource(artifactId)
            assertNotEquals(v1Source.cacheKey, v2Source.cacheKey)
            assertEquals("%PDF-v2", v2Source.file.readText())

            // 2. Demote PDF to Image while closed -> reopening renders image cleanly.
            model.select(null)
            mode = "image"
            model.select(artifactId)
            assertEquals(Kind.Image, model.await<Content.OriginalImage>(artifactId).item?.kind)

            // 3. Cache PDF again, close, then demote to plain text -> reopening renders text.
            model.select(null)
            mode = "pdf-v2"
            model.select(artifactId)
            model.await<Content.Pdf>(artifactId)
            model.select(null)
            mode = "text"
            model.select(artifactId)
            assertEquals(Kind.File, model.await<Content.Text>(artifactId).item?.kind)

            // 4. Convert PDF to hosted site while closed -> reopening loads hosted web preview.
            model.select(siteConvertedId)
            model.await<Content.Pdf>(siteConvertedId)

            model.select(null)
            siteMode = true
            model.select(siteConvertedId)
            val actualKind = model.await<Content.HostedWeb>(siteConvertedId).item?.kind
            assertEquals(Kind.Website, actualKind)
        }
    }

    @Test
    fun resumeAfterOsCachePurgeRedownloadsFreshPdfAndClearsDeadHandleOnOfflineFailure() {
        val pdfId = "10000000-1000-4000-8000-000000000106"
        val downloads = AtomicInteger()
        var failDownload = false
        withArtifactFileCatalog({
            pdf(pdfId, "trimmed.pdf") {
                if (failDownload) MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                else MockResponse().setBody("%PDF-1.7 trimmed-${downloads.incrementAndGet()}")
            }
        }) { model ->
            model.select(pdfId, Item(pdfId, "Trimmed PDF", Kind.Pdf, null))
            val firstSource = model.awaitPdfSource(pdfId)
            assertEquals(1, downloads.get())

            // Simulate background pause + OS reclaiming cacheDir while readers == 0.
            runStep { model.pause() }
            assertTrue(firstSource.file.delete())
            assertNull(firstSource.pin())

            model.resume()
            assertNull(model.observePreview(pdfId).value?.content)
            val secondSource = model.awaitPdfSource(pdfId)
            assertNotSame(firstSource, secondSource)
            assertEquals(2, downloads.get())
            assertEquals("%PDF-1.7 trimmed-2", secondSource.file.readText())

            // If OS trims cacheDir again and re-download fails transiently, drop the dead
            // handle so the UI shows a retryable temporary failure instead of a dead file.
            runStep { model.pause() }
            assertTrue(secondSource.file.delete())
            failDownload = true
            model.resume()
            assertNull(model.awaitProblem(pdfId, ArtifactProblem.Temporary)?.content)
        }
    }

    @Test
    fun readableLocalSentPdfNeighborPromotesWithoutRemoteDownloadOrCacheCopy() {
        val pdfCacheDir = File(testImageContext().cacheDir, "pdf_cache")
        pdfCacheDir.deleteRecursively()
        val remoteDownloads = AtomicInteger(0)
        var revokePdf = false
        withLocalPdfVisit(
            localFilename = "sent-local-neighbor.pdf",
            localContent = "%PDF-1.7 local-neighbor",
            attachmentId = "att-local-neighbor",
            attachmentName = "LocalNeighbor.pdf",
            routes = { path ->
                when (path) {
                    "/api/web/file-url" ->
                        if (revokePdf) MockResponse().setResponseCode(403)
                        else
                            fileUrlJson(server.url("/artifact-bytes/local-neighbor.pdf"))
                                .toJsonResponse()
                    "/artifact-bytes/local-neighbor.pdf" -> {
                        remoteDownloads.incrementAndGet()
                        MockResponse().setBody("%PDF-1.7 should-not-download")
                    }
                    else -> null
                }
            },
            leadingEntries = { fixture ->
                val artifactPreviewEntry =
                    ArtifactPreviewEntry(
                        source = fixture.image.id,
                        description = fixture.image.title,
                        item = Item(fixture.image.id, fixture.image.title, Kind.Image, null),
                    )
                listOf(artifactPreviewEntry)
            },
        ) { model, visit, pdfId, pdfItem ->
            val imageEntry = visit.entries.first()
            model.select(imageEntry.source, imageEntry.item)
            model.observePreview(imageEntry.source).first { it?.hasReadResult == true }

            // Neighbor stays PreparedPdf without downloading remote bytes or touching pdf_cache.
            model.previewStore.prepareNeighbors(visit, index = 0, ready = true)
            assertNull(model.await<Content.PreparedPdf>(pdfId).access?.save)
            assertEquals(0, remoteDownloads.get())
            assertTrue(pdfCacheDir.listFiles().orEmpty().isEmpty())

            // Selecting promotes to LocalPdf with Save/Share access and still 0 remote downloads.
            model.select(pdfId, pdfItem)
            assertNotNull(model.await<Content.LocalPdf>(pdfId).access?.save)
            assertEquals(0, remoteDownloads.get())
            assertTrue(pdfCacheDir.listFiles().orEmpty().isEmpty())

            // Revocation on refresh still retires the local preview.
            revokePdf = true
            model.pause()
            model.resume()
            val revoked = model.awaitProblem(pdfId, ArtifactProblem.Denied)
            assertAllNull(revoked?.content, revoked?.access)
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
        withPdfCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$id" -> {
                        val attempt = attempts.incrementAndGet()
                        check(started.trySend(attempt).isSuccess)
                        when (attempt) {
                            1 -> {
                                check(first.await(8, TimeUnit.SECONDS))
                                catalogPdf(id, filename, filename, contentType = contentType)
                            }
                            in 2..4 -> {
                                check(followUp.await(8, TimeUnit.SECONDS))
                                MockResponse().setResponseCode(503)
                            }
                            else -> MockResponse().setResponseCode(403)
                        }
                    }
                    "/artifact-bytes/$filename" -> MockResponse().setBody(body)
                    else -> null
                }
            },
        ) { _, _, model ->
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
                assertSame(content, model.awaitProblem(id, ArtifactProblem.Temporary)?.content)
                assertEquals(4, attempts.get())
                checkNotNull(source.pin()).close()

                model.previewStore.refreshActivePreviews()
                val denied = checkNotNull(model.awaitProblem(id, ArtifactProblem.Denied))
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
        withPdfCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$id" -> {
                        if (requests.incrementAndGet() > 1) refresh.hold(10)
                        catalogPdf(id, "Photo", "photo.png", contentType = "image/png")
                    }
                    "/artifact-bytes/photo.png" -> MockResponse().setBody("PNG")
                    else -> null
                }
            },
        ) { _, _, model ->
            releaseLatches(refresh.release) {
                model.select(id)
                val original =
                    model.await<Content.OriginalImage>(id).content as Content.OriginalImage
                val preview = model.observePreview(id)
                checkNotNull(original.source.pin()).use { _ ->
                    checkNotNull(original.source.pin()).use { _ ->
                        runStep { model.previewStore.refreshActivePreviews() }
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
                    model.await<Content.OriginalImage>(id).content as Content.OriginalImage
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
        withPdfCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$pdfId" -> {
                        if (gateRefresh.get()) refreshGate.hold(10)
                        catalogPdf(pdfId, "Lifecycle PDF", "lifecycle.pdf")
                    }
                    "/artifact-bytes/lifecycle.pdf" ->
                        countingBody(downloads, "%PDF-1.7 lifecycle")()
                    else -> null
                }
            },
        ) { _, _, model ->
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
                runStep { model.pause() }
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
                runStep { model.setActive(false) }
                assertHandleCleared(secondSource)

                model.setActive(true, showCatalog = false)
                val thirdSource = model.awaitPdfSource(pdfId)
                assertNotSame(secondSource, thirdSource)
                assertEquals(1, downloads.get())

                // Order 3: releasing an unpinned handle during an active refresh keeps
                // readStartedAt so loading skeleton timing is preserved.
                checkNotNull(thirdSource.pin()).use { _ ->
                    gateRefresh.set(true)
                    runStep { model.previewStore.refreshActivePreviews() }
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

    @Test
    fun failedLocalPdfFallbackClearsLocalContentWhenRemoteDownloadFails() {
        var failRemoteDownload = false
        withLocalPdfVisit(
            localFilename = "sent-local-fallback-offline.pdf",
            localContent = "%PDF-1.7 unreadable-by-renderer",
            attachmentId = "att-local-fallback-offline",
            attachmentName = "BrokenLocal.pdf",
            routes = { path ->
                when (path) {
                    "/api/web/file-url" ->
                        fileUrlJson(server.url("/artifact-bytes/local-fallback-offline.pdf"))
                            .toJsonResponse()
                    "/artifact-bytes/local-fallback-offline.pdf" ->
                        if (failRemoteDownload)
                            MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                        else MockResponse().setBody("%PDF-1.7 remote-ok")
                    else -> null
                }
            },
        ) { model, _, pdfId, pdfItem ->
            model.select(pdfId, pdfItem)
            model.await<Content.LocalPdf>(pdfId)

            failRemoteDownload = true
            model.previewStore.fallbackFromLocalPdf(pdfId)
            assertNull(model.observePreview(pdfId).value?.content)
            assertNull(model.awaitProblem(pdfId, ArtifactProblem.Temporary)?.content)
            assertFalse(model.previewStore.canUseLocalPdf(pdfId))
        }
    }

    @Test
    fun resolvesPreviewableDocumentExtensionsToConcreteMimeTypes() {
        val expected =
            mapOf(
                "md" to "text/markdown",
                "markdown" to "text/markdown",
                "csv" to "text/csv",
                "tsv" to "text/tab-separated-values",
                "json" to "application/json",
                "xml" to "application/xml",
                "yaml" to "text/yaml",
                "yml" to "text/yaml",
                "css" to "text/css",
                "js" to "text/javascript",
            ) +
                listOf("txt", "log", "ts", "kt", "py", "toml", "ini", "sh", "sql", "diff")
                    .associateWith { "text/plain" }
        for ((extension, mime) in expected) {
            val upper = extension.uppercase(Locale.ROOT)
            assertEquals(mime, artifactFileType("application/octet-stream", extension))
            assertEquals(mime, artifactFileType("", extension))
            assertEquals(mime, artifactFileType("", upper))
            assertTrue(isPreviewableDocument("application/octet-stream", "sample.$extension"))
            assertTrue(isPreviewableDocument("", "SAMPLE.$upper"))
        }
        assertEquals("application/pdf", artifactFileType("", "PDF"))
        assertEquals("image/png", artifactFileType("", "PNG"))

        val actual = artifactFileTypeForFilename("application/octet-stream", "Dockerfile")
        assertEquals("text/plain", actual)

        assertEquals("application/zip", artifactFileType("application/zip", "md"))
        assertFalse(isPreviewableDocument("application/zip", "fake.md"))
        assertFalse(isPreviewableDocument("image/png", "notes.txt"))

        val expectedText = "application/octet-stream"
        assertEquals(expectedText, artifactFileType("application/octet-stream", "html"))
        assertFalse(isPreviewableDocument("application/octet-stream", "archive.zip"))

        val actualValue =
            DraftChatAttachment("k5", "brief.md", "application/octet-stream").resolvedContentType()
        assertEquals("text/markdown", actualValue)
        val draftChatAttachment =
            DraftChatAttachment("k6", "payload.json", "application/octet-stream")
                .resolvedContentType()
        assertEquals("application/json", draftChatAttachment)
    }
}
