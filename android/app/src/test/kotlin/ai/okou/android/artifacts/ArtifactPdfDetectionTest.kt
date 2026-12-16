package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouApplication
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.isAttachmentPdf
import ai.okou.android.chat.resolvedContentType
import ai.okou.android.jsonResponse
import ai.okou.android.testImageContext
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class ArtifactPdfDetectionTest {
    private suspend fun ArtifactCatalogModel.awaitPdfSource(id: String): ArtifactPdfFile {
        val preview = observePreview(id).first { it?.content is ArtifactContent.Pdf }
        return (preview?.content as ArtifactContent.Pdf).source
    }

    @Test
    fun detectsPdfByMimeTypeAndExtensionAcrossArtifactsAndDrafts() {
        assertEquals(ArtifactKind.Pdf, fileArtifactKind("application/pdf", "document"))
        assertEquals(
            ArtifactKind.Pdf,
            fileArtifactKind("application/pdf; charset=utf-8", "document"),
        )
        assertEquals(ArtifactKind.Pdf, fileArtifactKind("application/octet-stream", "Report.PDF"))
        assertEquals(ArtifactKind.Pdf, fileArtifactKind("", "quarterly.pdf"))
        assertEquals(ArtifactKind.File, fileArtifactKind("text/plain", "notes.pdf"))
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", "archive.zip"))

        val canonical =
            parseMessageArtifact(
                "https://app.okou.ai/artifacts/j0cekeay38.pdf",
                "https://app.okou.ai",
            )
        assertEquals(ArtifactKind.Pdf, canonical?.kind)
        assertFalse(checkNotNull(canonical).mayRenderInlineMedia)

        val uploaded =
            parseMessageArtifact(
                "/api/web/file-url?file_id=file-pdf-1&filename=spec.pdf",
                "https://app.okou.ai",
            )
        assertEquals(ArtifactKind.Pdf, uploaded?.kind)
        assertFalse(checkNotNull(uploaded).mayRenderInlineMedia)

        val published =
            parseMessageArtifact(
                "https://cdn.okou.io/artifacts/j0cekeay38.pdf",
                "https://app.okou.ai",
            )
        assertEquals(ArtifactKind.Pdf, published?.kind)
        assertFalse(checkNotNull(published).mayRenderInlineMedia)

        val chatAttachment = ChatAttachmentReference("f-1", "brief.pdf", "application/octet-stream")
        assertEquals(
            ArtifactKind.Pdf,
            parsePreviewTarget(chatAttachment.attachmentPreviewId()).directKind,
        )
        assertTrue(ArtifactPreviewState(chatAttachment.attachmentPreviewId(), item = null).isPdf)
        assertTrue(
            ArtifactPreviewState(chatAttachment.attachmentPreviewId(), item = null)
                .isFullScreenMedia,
        )

        val mimeDraft = DraftChatAttachment("k1", "unnamed", "application/pdf")
        assertTrue(mimeDraft.isAttachmentPdf)
        assertEquals("application/pdf", mimeDraft.resolvedContentType())

        val extDraft = DraftChatAttachment("k2", "Design.PDF", "application/octet-stream")
        assertTrue(extDraft.isAttachmentPdf)
        assertEquals("application/pdf", extDraft.resolvedContentType())

        val textDraft = DraftChatAttachment("k3", "fake.pdf", "text/plain")
        assertFalse(textDraft.isAttachmentPdf)

        val plainDraft = DraftChatAttachment("k4", "notes.txt", "text/plain")
        assertFalse(plainDraft.isAttachmentPdf)
    }

    @Test
    fun resolvesPreviewableDocumentExtensionsToConcreteMimeTypes() {
        val expected =
            mapOf(
                "txt" to "text/plain",
                "log" to "text/plain",
                "md" to "text/markdown",
                "markdown" to "text/markdown",
                "csv" to "text/csv",
                "tsv" to "text/tab-separated-values",
                "json" to "application/json",
            )
        for ((extension, mime) in expected) {
            assertEquals(mime, artifactFileType("application/octet-stream", extension))
            assertEquals(mime, artifactFileType("", extension))
            assertTrue(isPreviewableDocument("application/octet-stream", "sample.$extension"))
            assertTrue(isPreviewableDocument("", "SAMPLE.${extension.uppercase()}"))
        }

        assertEquals("application/zip", artifactFileType("application/zip", "md"))
        assertFalse(isPreviewableDocument("application/zip", "fake.md"))
        assertFalse(isPreviewableDocument("image/png", "notes.txt"))

        assertEquals(
            "application/octet-stream",
            artifactFileType("application/octet-stream", "html"),
        )
        assertFalse(isPreviewableDocument("application/octet-stream", "index.html"))
        assertFalse(isPreviewableDocument("application/octet-stream", "archive.zip"))

        assertEquals(
            "text/markdown",
            DraftChatAttachment("k5", "brief.md", "application/octet-stream").resolvedContentType(),
        )
        assertEquals(
            "application/json",
            DraftChatAttachment("k6", "payload.json", "application/octet-stream")
                .resolvedContentType(),
        )
    }

    @Test
    fun supportsPdfPasswordUnlockMatchesApiLevelAndSExtensionMatrix() {
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 28) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 29) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 30) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 30) { 12 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 30) { 13 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 34) { 12 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 34) { 13 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 35) { 0 })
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
            assertNull(
                "Expected unsafe URI rejected: $unsafe",
                validatePdfExternalLink(Uri.parse(unsafe)),
            )
        }
    }

    @Test
    fun catalogModelLoadsPdfEnforcesPreviewOnlyAndDefersUncachedNeighbor() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000091"
                val neighborId = "10000000-1000-4000-8000-000000000092"
                val pdfDownloads = AtomicInteger()
                val neighborDownloads = AtomicInteger()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" ->
                            jsonResponse(
                                """{"id":"$pdfId","title":"Spec PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-1","filename":"spec.pdf","contentType":"application/pdf","size":128,"url":"/artifacts/pdfspec001.pdf","previewImageUrl":null}}""",
                            )
                        "/api/artifacts/catalog/$neighborId" ->
                            jsonResponse(
                                """{"id":"$neighborId","title":"Neighbor PDF","kind":"file","createdAt":"2026-12-10T09:00:00.000Z","updatedAt":"2026-12-10T09:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-2","filename":"neighbor.pdf","contentType":"application/octet-stream","size":128,"url":"${api.server.url("/artifact-bytes/neighbor.pdf")}","previewImageUrl":null}}""",
                            )
                        "/api/artifact-references/pdfspec001.pdf" ->
                            jsonResponse(
                                """{"artifactId":"$pdfId","url":"${api.server.url("/artifact-bytes/spec.pdf")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/spec.pdf")}","downloadAllowed":false,"filename":"spec.pdf","contentType":"application/pdf","target":{"kind":"file","id":"file-pdf-1"}}""",
                            )
                        "/artifact-bytes/spec.pdf" -> {
                            pdfDownloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 spec")
                        }
                        "/artifact-bytes/neighbor.pdf" -> {
                            neighborDownloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 neighbor")
                        }
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                val item1 = ArtifactItem(pdfId, "Spec PDF", ArtifactKind.File, null)
                val item2 = ArtifactItem(neighborId, "Neighbor PDF", ArtifactKind.File, null)
                val visit =
                    ArtifactPreviewVisit(
                        CHAT_PERSONAL,
                        listOf(
                            ArtifactPreviewEntry(pdfId, item1.title, item = item1),
                            ArtifactPreviewEntry(neighborId, item2.title, item = item2),
                        ),
                        start = 0,
                    )
                model.showArtifactVisit(visit)
                model.select(pdfId, item1)

                val preview =
                    checkNotNull(
                        model.observePreview(pdfId).first { it?.content is ArtifactContent.Pdf },
                    )
                assertEquals(ArtifactKind.Pdf, preview.item?.kind)
                assertTrue(preview.isPdf)
                assertTrue(preview.isFullScreenMedia)
                assertTrue(preview.access?.previewOnly == true)
                assertNull(preview.access?.save)
                val pdfContent = preview.content as ArtifactContent.Pdf
                assertEquals("%PDF-1.7 spec", pdfContent.source.file.readText())
                assertEquals(1, pdfDownloads.get())

                model.previewStore.prepareNeighbors(visit, index = 0, ready = true)
                val neighbor = model.observePreview(neighborId)
                val prepared = neighbor.first { it?.content is ArtifactContent.PreparedPdf }
                assertNull(prepared?.access?.save)
                assertEquals(0, neighborDownloads.get())

                // Selecting the prepared neighbor promotes it to a full download.
                visit.selectedIndex = 1
                model.select(neighborId, item2)
                val promoted = neighbor.first { it?.content is ArtifactContent.Pdf }
                assertFalse((promoted?.content as ArtifactContent.Pdf).prepared)
                assertEquals(1, neighborDownloads.get())
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun catalogModelRetiresVisiblePdfPreviewOnChatLossOrRevocationWithoutDeletingDiskCache() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = ArtifactApiFixture(api)
                    fixture.install()
                    val pdfId = "10000000-1000-4000-8000-000000000093"
                    var denied = false
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        when (request.requestUrl?.encodedPath) {
                            "/api/artifacts/catalog/$pdfId" ->
                                if (denied) MockResponse().setResponseCode(403)
                                else
                                    jsonResponse(
                                        """{"id":"$pdfId","title":"Private PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-private","filename":"private.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/private.pdf")}","previewImageUrl":null}}""",
                                    )
                            "/artifact-bytes/private.pdf" -> MockResponse().setBody("%PDF-private")
                            else -> previous(request)
                        }
                    }
                    val unavailableThreads = MutableStateFlow<Set<String>>(emptySet())
                    val model =
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailableThreads,
                        ) {
                            throw it
                        }
                    owners.put("catalog", model)
                    model.setActive(true, ArtifactQuery(chatThreadId = CHAT_PERSONAL))

                    model.select(pdfId, ArtifactItem(pdfId, "Private PDF", ArtifactKind.Pdf, null))
                    val cachedFile = model.awaitPdfSource(pdfId).file
                    assertTrue(cachedFile.isFile)

                    // Evicting the owning chat retires the visible preview while keeping the
                    // app-owned disk cache intact (matching image and video cache policy).
                    unavailableThreads.value = setOf(CHAT_PERSONAL)
                    val missing =
                        model.observePreview(pdfId).first { it?.problem == ArtifactProblem.Missing }
                    assertNull(missing?.content)
                    assertNull(missing?.access)
                    assertTrue(cachedFile.isFile)

                    // Re-open, then revoke access with 403 and confirm UI/access retirement.
                    unavailableThreads.value = emptySet()
                    runCurrent()
                    model.select(null)
                    model.select(pdfId, ArtifactItem(pdfId, "Private PDF", ArtifactKind.Pdf, null))
                    val reopenedFile = model.awaitPdfSource(pdfId).file
                    assertTrue(reopenedFile.isFile)

                    denied = true
                    model.pause()
                    model.resume()
                    val revoked =
                        model.observePreview(pdfId).first { it?.problem == ArtifactProblem.Denied }
                    assertNull(revoked?.content)
                    assertNull(revoked?.access)
                    assertTrue(reopenedFile.isFile)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun catalogModelPreservesPinnedActivePdfAcrossPauseAndSwitchesToReplacedFileOnRefresh() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = ArtifactApiFixture(api)
                    fixture.install()
                    val pdfId = "10000000-1000-4000-8000-000000000094"
                    var fileVersion = 1
                    val infoRequests = AtomicInteger()
                    val v1Downloads = AtomicInteger()
                    val v2Downloads = AtomicInteger()
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        when (request.requestUrl?.encodedPath) {
                            "/api/artifacts/catalog/$pdfId" -> {
                                val requestNumber = infoRequests.incrementAndGet()
                                if (fileVersion == 1) {
                                    val title =
                                        if (requestNumber == 1) "Versioned PDF"
                                        else "Versioned PDF (checked)"
                                    val signedUrl =
                                        api.server.url(
                                            "/artifact-bytes/spec-v1.pdf?X-Amz-Signature=sig$requestNumber",
                                        )
                                    val signedCover =
                                        api.server.url(
                                            "/artifact-bytes/spec-v1-cover.png?X-Amz-Signature=cov$requestNumber",
                                        )
                                    jsonResponse(
                                        """{"id":"$pdfId","title":"$title","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-v1","filename":"spec.pdf","contentType":"application/pdf","size":64,"url":"$signedUrl","previewImageUrl":"$signedCover"}}""",
                                    )
                                } else {
                                    jsonResponse(
                                        """{"id":"$pdfId","title":"Versioned PDF v2","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:05:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-v2","filename":"spec.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/spec-v2.pdf")}","previewImageUrl":null}}""",
                                    )
                                }
                            }
                            "/artifact-bytes/spec-v1.pdf" -> {
                                v1Downloads.incrementAndGet()
                                MockResponse().setBody("%PDF-v1")
                            }
                            "/artifact-bytes/spec-v2.pdf" -> {
                                v2Downloads.incrementAndGet()
                                MockResponse().setBody("%PDF-v2")
                            }
                            else -> previous(request)
                        }
                    }
                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    model.setActive(true, showCatalog = false)

                    model.select(
                        pdfId,
                        ArtifactItem(pdfId, "Versioned PDF", ArtifactKind.Pdf, null),
                    )
                    val v1Source = model.awaitPdfSource(pdfId)
                    val v1File = v1Source.file
                    assertEquals("%PDF-v1", v1File.readText())
                    assertEquals(1, v1Downloads.get())

                    // Simulate a mounted PdfViewerPage holding its pin across
                    // Save/Share/background.
                    val viewerPin = checkNotNull(v1Source.pin())
                    try {
                        model.pause()
                        val pausedContent =
                            model.observePreview(pdfId).value?.content as? ArtifactContent.Pdf
                        assertSame(v1Source, pausedContent?.source)

                        model.resume()
                        model.observePreview(pdfId).first {
                            it?.item?.title == "Versioned PDF (checked)"
                        }
                        runCurrent()
                        val resumedContent =
                            model.observePreview(pdfId).value?.content as ArtifactContent.Pdf
                        assertSame(v1Source, resumedContent.source)
                        assertEquals(1, v1Downloads.get())
                    } finally {
                        viewerPin.close()
                    }
                    // Resumed readPreview re-attached to the exact same active Read.
                    checkNotNull(v1Source.pin()).close()

                    // Replacing the artifact's underlying file on refresh selects a new cache key.
                    fileVersion = 2
                    model.pause()
                    model.resume()
                    val replaced =
                        model.observePreview(pdfId).first { state ->
                            val pdf = state?.content as? ArtifactContent.Pdf
                            pdf != null && pdf.source.file != v1File
                        }
                    val v2Source = (replaced?.content as ArtifactContent.Pdf).source
                    val v2File = v2Source.file
                    assertNotSame(v1Source, v2Source)
                    assertNotEquals(v1Source.cacheKey, v2Source.cacheKey)
                    assertEquals("%PDF-v2", v2File.readText())
                    assertEquals(1, v2Downloads.get())
                    assertTrue(v2File.isFile)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun thumbnailSkipsCoilDecodeForDirectPdfUrls() = runTest {
        ChatListApiFixture().use { api ->
            val pdfFetches = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/direct.pdf" -> {
                        pdfFetches.incrementAndGet()
                        MockResponse().setBody("%PDF-1.7 direct")
                    }
                    else -> previous(request)
                }
            }
            val directPdfUrl =
                api.server.url("/artifact-bytes/direct.pdf?X-Amz-Signature=sig1").toString()
            val read = api.service.artifacts.thumbnail(directPdfUrl, edge = 120)
            assertNotNull(read)
            assertNull(read?.image)
            assertEquals(0, pdfFetches.get())
        }
    }

    @Test
    fun fileAccessPromotedPdfUpdatesInfoKindAndSurvivesSignedUrlRefresh() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000095"
                val detailCalls = AtomicInteger()
                val referenceCalls = AtomicInteger()
                val pdfDownloads = AtomicInteger()
                var demoteToText = false
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" -> {
                            val n = detailCalls.incrementAndGet()
                            jsonResponse(
                                """{"id":"$pdfId","title":"Promoted Report v$n","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-promoted-1","filename":"report","contentType":"application/octet-stream","size":128,"url":"/artifacts/promotepdf","previewImageUrl":"${api.server.url("/cover.png?sig=$n")}"}}""",
                            )
                        }
                        "/api/artifact-references/promotepdf" -> {
                            val n = referenceCalls.incrementAndGet()
                            if (demoteToText) {
                                jsonResponse(
                                    """{"artifactId":"$pdfId","url":"${api.server.url("/artifact-bytes/report.txt?X-Amz-Signature=txt$n")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/report.txt?sig=$n")}","downloadAllowed":true,"filename":"report.txt","contentType":"text/plain","target":{"kind":"file","id":"file-promoted-1"}}""",
                                )
                            } else {
                                jsonResponse(
                                    """{"artifactId":"$pdfId","url":"${api.server.url("/artifact-bytes/report.pdf?X-Amz-Signature=sig$n")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/report.pdf?sig=$n")}","downloadAllowed":true,"filename":"report.pdf","contentType":"application/pdf","target":{"kind":"file","id":"file-promoted-1"}}""",
                                )
                            }
                        }
                        "/artifact-bytes/report.pdf" -> {
                            pdfDownloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 promoted")
                        }
                        "/artifact-bytes/report.txt" -> MockResponse().setBody("Now plain text")
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select(pdfId, ArtifactItem(pdfId, "Promoted Report", ArtifactKind.File, null))
                val preview =
                    checkNotNull(
                        model.observePreview(pdfId).first { it?.content is ArtifactContent.Pdf },
                    )
                assertEquals(ArtifactKind.Pdf, preview.item?.kind)
                assertEquals(ArtifactKind.Pdf, preview.info?.item?.kind)
                assertEquals("file-promoted-1", preview.info?.mediaFileId)
                assertEquals(ArtifactKind.Pdf, model.knownArtifactKind(pdfId))
                val source = (preview.content as ArtifactContent.Pdf).source
                assertEquals(1, pdfDownloads.get())

                // Pause + resume with a rotated signed URL must keep Pdf kind continuously and
                // must not evict or re-download the cached PDF.
                val observedKinds = mutableListOf<ArtifactKind?>()
                val viewerPin = checkNotNull(source.pin())
                try {
                    model.pause()
                    model.resume()
                    val collector =
                        model.observePreview(pdfId).first { state ->
                            observedKinds.add(state?.item?.kind)
                            state?.item?.title == "Promoted Report v2" &&
                                referenceCalls.get() >= 2 &&
                                state.content is ArtifactContent.Pdf
                        }
                    runCurrent()
                    assertEquals(ArtifactKind.Pdf, collector?.info?.item?.kind)
                    assertTrue(
                        "Expected item.kind to remain Pdf across refresh, saw $observedKinds",
                        observedKinds.all { it == ArtifactKind.Pdf },
                    )
                    assertEquals(1, pdfDownloads.get())
                } finally {
                    viewerPin.close()
                }

                // If the server changes the file's MIME away from PDF, revert cleanly to File.
                demoteToText = true
                model.pause()
                model.resume()
                val demoted =
                    model.observePreview(pdfId).first { it?.content is ArtifactContent.Text }
                assertEquals(ArtifactKind.File, demoted?.item?.kind)
                assertEquals(ArtifactKind.File, demoted?.info?.item?.kind)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun catalogPdfDemotesWhenReferenceResolvesNonPdfAndSaveNormalizesOctetStreamPdf() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val demotedId = "10000000-1000-4000-8000-000000000096"
                val octetPdfId = "10000000-1000-4000-8000-000000000097"
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$demotedId" ->
                            jsonResponse(
                                """{"id":"$demotedId","title":"Misnamed Notes","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-misnamed-1","filename":"notes.pdf","contentType":"application/octet-stream","size":64,"url":"/artifacts/misnamepdf","previewImageUrl":null}}""",
                            )
                        "/api/artifact-references/misnamepdf" ->
                            jsonResponse(
                                """{"artifactId":"$demotedId","url":"${api.server.url("/artifact-bytes/notes.txt")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/notes.txt")}","downloadAllowed":true,"filename":"notes.pdf","contentType":"text/plain","target":{"kind":"file","id":"file-misnamed-1"}}""",
                            )
                        "/artifact-bytes/notes.txt" -> MockResponse().setBody("Actually plain text")
                        "/api/artifacts/catalog/$octetPdfId" ->
                            jsonResponse(
                                """{"id":"$octetPdfId","title":"Octet PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-octet-1","filename":"Quarterly.pdf","contentType":"application/octet-stream","size":128,"url":"/artifacts/octetpdf01","previewImageUrl":null}}""",
                            )
                        "/api/artifact-references/octetpdf01" ->
                            jsonResponse(
                                """{"artifactId":"$octetPdfId","url":"${api.server.url("/artifact-bytes/quarterly.pdf")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/quarterly.pdf")}","downloadAllowed":true,"filename":"Quarterly.pdf","contentType":"application/octet-stream","target":{"kind":"file","id":"file-octet-1"}}""",
                            )
                        "/artifact-bytes/quarterly.pdf" -> MockResponse().setBody("%PDF-1.7 octet")
                        "/api/web/file-url" ->
                            jsonResponse(
                                """{"url":"${api.server.url("/artifact-bytes/quarterly.pdf")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/quarterly.pdf")}","publicUrl":null,"previewImageUrl":null}""",
                            )
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select(
                    demotedId,
                    ArtifactItem(demotedId, "Misnamed Notes", ArtifactKind.Pdf, null),
                )
                val demoted =
                    model.observePreview(demotedId).first { it?.content is ArtifactContent.Text }
                assertEquals(ArtifactKind.File, demoted?.item?.kind)
                assertEquals(ArtifactKind.File, demoted?.info?.item?.kind)
                assertEquals(false, demoted?.isPdf)

                model.select(
                    octetPdfId,
                    ArtifactItem(octetPdfId, "Octet PDF", ArtifactKind.Pdf, null),
                )
                val octetLoaded =
                    model.observePreview(octetPdfId).first { it?.content is ArtifactContent.Pdf }
                assertEquals("application/pdf", octetLoaded?.access?.save?.contentType)

                val chatPdfId =
                    ChatAttachmentReference(
                            "chat-octet-pdf",
                            "Quarterly.pdf",
                            "application/octet-stream",
                        )
                        .attachmentPreviewId()
                val chatInfo = api.service.artifacts.info(chatPdfId)
                assertEquals("application/pdf", chatInfo.resolvedAccess?.save?.contentType)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun resumeAfterPdfCacheEvictionDropsStaleHandleAndRedownloadsFreshPdf() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000098"
                val downloads = AtomicInteger()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" ->
                            jsonResponse(
                                """{"id":"$pdfId","title":"Evicted PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-evict-1","filename":"evicted.pdf","contentType":"application/pdf","size":128,"url":"/artifacts/evictedpdf","previewImageUrl":null}}""",
                            )
                        "/api/artifact-references/evictedpdf" ->
                            jsonResponse(
                                """{"artifactId":"$pdfId","url":"${api.server.url("/artifact-bytes/evicted.pdf")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/evicted.pdf")}","downloadAllowed":true,"filename":"evicted.pdf","contentType":"application/pdf","target":{"kind":"file","id":"file-evict-1"}}""",
                            )
                        "/artifact-bytes/evicted.pdf" -> {
                            val attempt = downloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 copy-$attempt")
                        }
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select(pdfId, ArtifactItem(pdfId, "Evicted PDF", ArtifactKind.Pdf, null))
                val firstSource = model.awaitPdfSource(pdfId)
                assertEquals(1, downloads.get())

                model.pause()
                runCurrent()
                val pdfDiskCache =
                    (testImageContext().applicationContext as OkouApplication).pdfDiskCache
                assertTrue(pdfDiskCache.remove(firstSource.cacheKey))
                assertNull(firstSource.pin())

                model.resume()
                // Stale unpinnable handle is dropped before re-download finishes.
                assertNull(model.observePreview(pdfId).value?.content)
                val secondSource = model.awaitPdfSource(pdfId)
                assertEquals(2, downloads.get())
                assertNotSame(firstSource, secondSource)
                val pin = checkNotNull(secondSource.pin())
                pin.close()
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun reopeningCachedPdfAndSwipingBackInPagerReuseDiskCacheWithoutRedownloading() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000101"
                val middleId = "10000000-1000-4000-8000-000000000102"
                val farId = "10000000-1000-4000-8000-000000000103"
                val pdfDownloads = AtomicInteger()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" ->
                            jsonResponse(
                                """{"id":"$pdfId","title":"Cached Spec","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-cached-1","filename":"spec.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/cached-spec.pdf")}","previewImageUrl":null}}""",
                            )
                        "/api/artifacts/catalog/$middleId" ->
                            jsonResponse(
                                """{"id":"$middleId","title":"Middle Note","kind":"file","createdAt":"2026-12-10T09:00:00.000Z","updatedAt":"2026-12-10T09:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-mid-1","filename":"mid.txt","contentType":"text/plain","size":16,"url":"${api.server.url("/artifact-bytes/mid.txt")}","previewImageUrl":null}}""",
                            )
                        "/api/artifacts/catalog/$farId" ->
                            jsonResponse(
                                """{"id":"$farId","title":"Far Note","kind":"file","createdAt":"2026-12-10T08:00:00.000Z","updatedAt":"2026-12-10T08:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-far-1","filename":"far.txt","contentType":"text/plain","size":16,"url":"${api.server.url("/artifact-bytes/far.txt")}","previewImageUrl":null}}""",
                            )
                        "/artifact-bytes/cached-spec.pdf" -> {
                            pdfDownloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 cached-once")
                        }
                        "/artifact-bytes/mid.txt" -> MockResponse().setBody("middle")
                        "/artifact-bytes/far.txt" -> MockResponse().setBody("far")
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                val itemPdf = ArtifactItem(pdfId, "Cached Spec", ArtifactKind.Pdf, null)
                val itemMid = ArtifactItem(middleId, "Middle Note", ArtifactKind.File, null)
                val itemFar = ArtifactItem(farId, "Far Note", ArtifactKind.File, null)

                // Open, close, and reopen must hit the disk cache without re-downloading.
                model.select(pdfId, itemPdf)
                val firstFile = model.awaitPdfSource(pdfId).file
                assertEquals("%PDF-1.7 cached-once", firstFile.readText())
                assertEquals(1, pdfDownloads.get())

                model.select(null)
                assertTrue("Expected cached PDF preserved across close", firstFile.isFile)

                val visit =
                    ArtifactPreviewVisit(
                        CHAT_PERSONAL,
                        listOf(
                            ArtifactPreviewEntry(pdfId, itemPdf.title, item = itemPdf),
                            ArtifactPreviewEntry(middleId, itemMid.title, item = itemMid),
                            ArtifactPreviewEntry(farId, itemFar.title, item = itemFar),
                        ),
                        start = 0,
                    )
                model.showArtifactVisit(visit)
                model.select(pdfId, itemPdf)
                val reopened = model.awaitPdfSource(pdfId)
                assertEquals("%PDF-1.7 cached-once", reopened.file.readText())
                assertEquals(1, pdfDownloads.get())

                // Leaving the window releases the live PDF handle but preserves the disk copy.
                visit.selectedIndex = 2
                model.select(farId, itemFar)
                model.observePreview(farId).first { it?.content is ArtifactContent.Text }
                model.previewStore.prepareNeighbors(visit, index = 2, ready = true)
                runCurrent()
                assertNull(reopened.pin())

                visit.selectedIndex = 1
                model.select(middleId, itemMid)
                model.observePreview(middleId).first { it?.content is ArtifactContent.Text }
                model.previewStore.prepareNeighbors(visit, index = 1, ready = true)
                val neighborLoaded =
                    model.observePreview(pdfId).first { state ->
                        val content = state?.content
                        content is ArtifactContent.Pdf && content.prepared
                    }
                val neighborPdf = neighborLoaded?.content as ArtifactContent.Pdf
                assertEquals("%PDF-1.7 cached-once", neighborPdf.source.file.readText())
                assertEquals(1, pdfDownloads.get())
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun closedPdfReopensCleanlyAfterReplacementOrTypeChange() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val artifactId = "10000000-1000-4000-8000-000000000104"
                val siteConvertedId = "10000000-1000-4000-8000-000000000105"
                var mode = "pdf-v1"
                var siteMode = false
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$artifactId" ->
                            when (mode) {
                                "pdf-v1" ->
                                    jsonResponse(
                                        """{"id":"$artifactId","title":"Doc v1","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-closed-v1","filename":"doc.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/closed-v1.pdf")}","previewImageUrl":null}}""",
                                    )
                                "pdf-v2" ->
                                    jsonResponse(
                                        """{"id":"$artifactId","title":"Doc v2","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:05:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-closed-v2","filename":"doc.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/closed-v2.pdf")}","previewImageUrl":null}}""",
                                    )
                                "image" ->
                                    jsonResponse(
                                        """{"id":"$artifactId","title":"Doc Image","kind":"image","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:08:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"model":null,"provider":null,"file":{"id":"file-closed-img","filename":"doc.png","contentType":"image/png","size":16,"url":"${api.server.url("/artifact-bytes/closed.png")}","previewImageUrl":null}}""",
                                    )
                                else ->
                                    jsonResponse(
                                        """{"id":"$artifactId","title":"Doc Text","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:10:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-closed-txt","filename":"doc.txt","contentType":"text/plain","size":16,"url":"${api.server.url("/artifact-bytes/closed.txt")}","previewImageUrl":null}}""",
                                    )
                            }
                        "/api/artifacts/catalog/$siteConvertedId" ->
                            if (!siteMode) {
                                jsonResponse(
                                    """{"id":"$siteConvertedId","title":"Deck PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-site-pdf","filename":"deck.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/site-pdf.pdf")}","previewImageUrl":null}}""",
                                )
                            } else {
                                jsonResponse(
                                    """{"id":"$siteConvertedId","title":"Deck Site","kind":"hosted-site","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:05:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"site":{"id":"$siteConvertedId","slug":"fixture","publicSlug":"fixture","url":"https://fixture.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                                )
                            }
                        "/artifact-bytes/closed-v1.pdf" -> MockResponse().setBody("%PDF-v1")
                        "/artifact-bytes/closed-v2.pdf" -> MockResponse().setBody("%PDF-v2")
                        "/artifact-bytes/closed.png" -> MockResponse().setBody("PNG")
                        "/artifact-bytes/closed.txt" -> MockResponse().setBody("plain text")
                        "/artifact-bytes/site-pdf.pdf" -> MockResponse().setBody("%PDF-site")
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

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
                val asImage =
                    model.observePreview(artifactId).first {
                        it?.content is ArtifactContent.OriginalImage
                    }
                assertEquals(ArtifactKind.Image, asImage?.item?.kind)

                // 3. Cache PDF again, close, then demote to plain text -> reopening renders text.
                model.select(null)
                mode = "pdf-v2"
                model.select(artifactId)
                model.observePreview(artifactId).first { it?.content is ArtifactContent.Pdf }
                model.select(null)
                mode = "text"
                model.select(artifactId)
                val asText =
                    model.observePreview(artifactId).first { it?.content is ArtifactContent.Text }
                assertEquals(ArtifactKind.File, asText?.item?.kind)

                // 4. Convert PDF to hosted site while closed -> reopening renders website cover.
                model.select(siteConvertedId)
                model.observePreview(siteConvertedId).first { it?.content is ArtifactContent.Pdf }

                model.select(null)
                siteMode = true
                model.select(siteConvertedId)
                val asSite =
                    model.observePreview(siteConvertedId).first {
                        it?.content is ArtifactContent.WebsiteCover
                    }
                assertEquals(ArtifactKind.Website, asSite?.item?.kind)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun resumeAfterOsCachePurgeRedownloadsFreshPdfAndClearsDeadHandleOnOfflineFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000106"
                val downloads = AtomicInteger()
                var failDownload = false
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" ->
                            jsonResponse(
                                """{"id":"$pdfId","title":"Trimmed PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-trim-1","filename":"trimmed.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/trimmed.pdf")}","previewImageUrl":null}}""",
                            )
                        "/artifact-bytes/trimmed.pdf" ->
                            if (failDownload) {
                                MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                            } else {
                                val attempt = downloads.incrementAndGet()
                                MockResponse().setBody("%PDF-1.7 trimmed-$attempt")
                            }
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select(pdfId, ArtifactItem(pdfId, "Trimmed PDF", ArtifactKind.Pdf, null))
                val firstSource = model.awaitPdfSource(pdfId)
                assertEquals(1, downloads.get())

                // Simulate background pause + OS reclaiming cacheDir while readers == 0.
                model.pause()
                runCurrent()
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
                model.pause()
                runCurrent()
                assertTrue(secondSource.file.delete())
                failDownload = true
                model.resume()
                val failed =
                    model.observePreview(pdfId).first { it?.problem == ArtifactProblem.Temporary }
                assertNull(failed?.content)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun readableLocalSentPdfNeighborPromotesWithoutRemoteDownloadOrCacheCopy() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        val localPdf =
            File(testImageContext().cacheDir, "sent-local-neighbor.pdf").apply {
                writeText("%PDF-1.7 local-neighbor")
            }
        val pdfCacheDir = File(testImageContext().cacheDir, "pdf_cache")
        pdfCacheDir.deleteRecursively()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val remoteDownloads = AtomicInteger(0)
                var revokePdf = false
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/web/file-url" ->
                            if (revokePdf) {
                                MockResponse().setResponseCode(403)
                            } else {
                                jsonResponse(
                                    """{"url":"${api.server.url("/artifact-bytes/local-neighbor.pdf")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/local-neighbor.pdf")}","publicUrl":null,"previewImageUrl":null}""",
                                )
                            }
                        "/artifact-bytes/local-neighbor.pdf" -> {
                            remoteDownloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 should-not-download")
                        }
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                val imageEntry =
                    ArtifactPreviewEntry(
                        source = fixture.image.id,
                        description = fixture.image.title,
                        item =
                            ArtifactItem(
                                fixture.image.id,
                                fixture.image.title,
                                ArtifactKind.Image,
                                null,
                            ),
                    )
                val attachment =
                    ChatAttachmentReference(
                        "att-local-neighbor",
                        "LocalNeighbor.pdf",
                        "application/pdf",
                        128L,
                    )
                val pdfId = attachment.attachmentPreviewId()
                val pdfItem = ArtifactItem(pdfId, attachment.filename, ArtifactKind.Pdf, null)
                val pdfEntry =
                    ArtifactPreviewEntry(
                        source = pdfId,
                        description = attachment.filename,
                        localFile = localPdf,
                        item = pdfItem,
                    )
                val visit =
                    ArtifactPreviewVisit(
                        CHAT_PERSONAL,
                        entries = listOf(imageEntry, pdfEntry),
                        start = 0,
                    )
                model.showArtifactVisit(visit)
                model.select(imageEntry.source, imageEntry.item)
                model.observePreview(imageEntry.source).first {
                    it?.hasReadResult == true
                }

                // Neighbor stays PreparedPdf without downloading remote bytes or touching
                // pdf_cache.
                model.previewStore.prepareNeighbors(visit, index = 0, ready = true)
                val neighborPrepared =
                    model.observePreview(pdfId).first {
                        it?.content is ArtifactContent.PreparedPdf
                    }
                assertNull(neighborPrepared?.access?.save)
                assertEquals(0, remoteDownloads.get())
                assertTrue(pdfCacheDir.listFiles().orEmpty().isEmpty())

                // Selecting promotes to LocalPdf with Save/Share access and still 0 remote
                // downloads.
                model.select(pdfId, pdfItem)
                val promoted =
                    model.observePreview(pdfId).first {
                        it?.content == ArtifactContent.LocalPdf
                    }
                assertNotNull(promoted?.access?.save)
                assertEquals(0, remoteDownloads.get())
                assertTrue(pdfCacheDir.listFiles().orEmpty().isEmpty())

                // Revocation on refresh still retires the local preview.
                revokePdf = true
                model.pause()
                model.resume()
                val revoked =
                    model.observePreview(pdfId).first { it?.problem == ArtifactProblem.Denied }
                assertNull(revoked?.content)
                assertNull(revoked?.access)
            }
        } finally {
            owners.clear()
            localPdf.delete()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun releasingLastPdfPinAfterPauseOrDeactivateClearsDeadHandleBeforeResume() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000108"
                val downloads = AtomicInteger()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" ->
                            jsonResponse(
                                """{"id":"$pdfId","title":"Lifecycle PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-lifecycle-1","filename":"lifecycle.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/lifecycle.pdf")}","previewImageUrl":null}}""",
                            )
                        "/artifact-bytes/lifecycle.pdf" -> {
                            downloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 lifecycle")
                        }
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select(pdfId, ArtifactItem(pdfId, "Lifecycle PDF", ArtifactKind.Pdf, null))
                val firstSource = model.awaitPdfSource(pdfId)
                assertEquals(1, downloads.get())

                // Order 1 (config change): ON_STOP pause() runs before ON_DESTROY unmounts viewer.
                val rotationPin = checkNotNull(firstSource.pin())
                model.pause()
                runCurrent()
                assertSame(
                    firstSource,
                    (model.observePreview(pdfId).value?.content as? ArtifactContent.Pdf)?.source,
                )
                rotationPin.close()
                assertNull(firstSource.pin())
                assertNull(model.observePreview(pdfId).value?.content)
                assertNull(model.observePreview(pdfId).value?.readStartedAt)

                // ON_START resume() reopens from disk cache without re-downloading.
                model.resume()
                val secondSource = model.awaitPdfSource(pdfId)
                assertNotSame(firstSource, secondSource)
                assertEquals(1, downloads.get())

                // Order 2 (tab switch / source detour): viewer unmounts before setActive(false).
                val detourPin = checkNotNull(secondSource.pin())
                detourPin.close()
                model.setActive(false)
                runCurrent()
                assertNull(secondSource.pin())
                assertNull(model.observePreview(pdfId).value?.content)
                assertNull(model.observePreview(pdfId).value?.readStartedAt)

                model.setActive(true, showCatalog = false)
                val thirdSource = model.awaitPdfSource(pdfId)
                assertNotSame(secondSource, thirdSource)
                assertEquals(1, downloads.get())
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedLocalPdfFallbackClearsLocalContentWhenRemoteDownloadFails() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        val localPdf =
            File(testImageContext().cacheDir, "sent-local-fallback-offline.pdf").apply {
                writeText("%PDF-1.7 unreadable-by-renderer")
            }
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                var failRemoteDownload = false
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/web/file-url" ->
                            jsonResponse(
                                """{"url":"${api.server.url("/artifact-bytes/local-fallback-offline.pdf")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/local-fallback-offline.pdf")}","publicUrl":null,"previewImageUrl":null}""",
                            )
                        "/artifact-bytes/local-fallback-offline.pdf" ->
                            if (failRemoteDownload) {
                                MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                            } else {
                                MockResponse().setBody("%PDF-1.7 remote-ok")
                            }
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                val attachment =
                    ChatAttachmentReference(
                        "att-local-fallback-offline",
                        "BrokenLocal.pdf",
                        "application/pdf",
                        128L,
                    )
                val pdfId = attachment.attachmentPreviewId()
                val pdfItem = ArtifactItem(pdfId, attachment.filename, ArtifactKind.Pdf, null)
                val visit =
                    ArtifactPreviewVisit(
                        CHAT_PERSONAL,
                        entries =
                            listOf(
                                ArtifactPreviewEntry(
                                    source = pdfId,
                                    description = attachment.filename,
                                    localFile = localPdf,
                                    item = pdfItem,
                                ),
                            ),
                        start = 0,
                    )
                model.showArtifactVisit(visit)
                model.select(pdfId, pdfItem)
                model.observePreview(pdfId).first { it?.content == ArtifactContent.LocalPdf }

                failRemoteDownload = true
                model.previewStore.fallbackFromLocalPdf(pdfId)
                assertNull(model.observePreview(pdfId).value?.content)
                val failed =
                    model.observePreview(pdfId).first { it?.problem == ArtifactProblem.Temporary }
                assertNull(failed?.content)
                assertFalse(model.previewStore.canUseLocalPdf(pdfId))
            }
        } finally {
            owners.clear()
            localPdf.delete()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun refreshingUnpinnedPdfPreservesReadStartedAtWhenPreviousFileReleases() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000098"
                val gateRefresh = AtomicBoolean(false)
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" -> {
                            if (gateRefresh.get()) {
                                refreshStarted.countDown()
                                check(releaseRefresh.await(10, TimeUnit.SECONDS))
                            }
                            jsonResponse(
                                """{"id":"$pdfId","title":"Refresh PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-refresh","filename":"refresh.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/refresh.pdf")}","previewImageUrl":null}}""",
                            )
                        }
                        "/artifact-bytes/refresh.pdf" -> MockResponse().setBody("%PDF-1.7 refresh")
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select(pdfId, ArtifactItem(pdfId, "Refresh PDF", ArtifactKind.Pdf, null))
                val firstSource = model.awaitPdfSource(pdfId)
                val viewerPin = checkNotNull(firstSource.pin())
                try {
                    gateRefresh.set(true)
                    model.previewStore.refreshActivePreviews()
                    runCurrent()
                    assertTrue(refreshStarted.await(10, TimeUnit.SECONDS))
                } finally {
                    viewerPin.close()
                }
                runCurrent()

                val inFlight = model.observePreview(pdfId).first { it?.content == null }
                assertNull(inFlight?.content)
                assertNotNull(inFlight?.readStartedAt)

                releaseRefresh.countDown()
                val reloadedSource = model.awaitPdfSource(pdfId)
                assertNotSame(firstSource, reloadedSource)
            }
        } finally {
            releaseRefresh.countDown()
            owners.clear()
            Dispatchers.resetMain()
        }
    }
}
