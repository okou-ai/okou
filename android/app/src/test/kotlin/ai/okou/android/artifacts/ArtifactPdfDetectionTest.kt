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
import java.io.File
import java.util.concurrent.atomic.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    private fun ArtifactFileRoutes.pdf(
        id: String,
        filename: String,
        text: String = "",
        path: String = "/artifact-bytes/$filename",
        deny: () -> Boolean = { false },
        body: (() -> MockResponse)? = null,
    ) =
        file(
            id,
            filename,
            text.toByteArray(),
            size = maxOf(64L, text.length.toLong()),
            contentType = "application/pdf",
            path = path,
            deny = deny,
            body = body,
        )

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
            withArtifactCatalogFixture(
                configure = { api, _ ->
                    api.interceptCommand { api.routes(it.requestUrl?.encodedPath) }
                },
            ) { _, fixture, model ->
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
    fun detectsDraftPdfByMimeTypeAndExtension() {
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
    fun catalogModelRetiresVisiblePdfPreviewOnChatLossOrRevocationWithoutDeletingDiskCache() {
        val pdfId = "10000000-1000-4000-8000-000000000093"
        val denied = AtomicBoolean()
        val unavailableThreads = MutableStateFlow<Set<String>>(emptySet())
        withArtifactFileCatalog(
            unavailableThreads = unavailableThreads,
            query = ArtifactQuery(chatThreadId = CHAT_PERSONAL),
            setup = { pdf(pdfId, "private.pdf", "%PDF-private", deny = denied::get) },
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

            denied.set(true)
            model.pause()
            model.resume()
            val revoked = model.awaitProblem(pdfId, ArtifactProblem.Denied)
            assertAllNull(revoked?.content, revoked?.access)
            assertTrue(reopenedFile.isFile)
        }
    }

    @Test
    fun reopeningCachedPdfAndSwipingBackInPagerReuseDiskCacheWithoutRedownloading() {
        val pdfId = "10000000-1000-4000-8000-000000000101"
        val middleId = "10000000-1000-4000-8000-000000000102"
        val farId = "10000000-1000-4000-8000-000000000103"
        val pdfDownloads = AtomicInteger()
        withArtifactFileCatalog({
            pdf(pdfId, "spec.pdf", path = "/artifact-bytes/cached-spec.pdf") {
                pdfDownloads.incrementAndGet()
                MockResponse().setBody("%PDF-1.7 cached-once")
            }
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

            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(itemPdf, itemMid, itemFar).map(Item::previewEntry),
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
    fun resumeAfterOsCachePurgeRedownloadsFreshPdfAndClearsDeadHandleOnOfflineFailure() {
        val pdfId = "10000000-1000-4000-8000-000000000106"
        val downloads = AtomicInteger()
        val failDownload = AtomicBoolean()
        withArtifactFileCatalog({
            pdf(pdfId, "trimmed.pdf") {
                if (failDownload.get())
                    MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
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
            failDownload.set(true)
            model.resume()
            assertNull(model.awaitProblem(pdfId, ArtifactProblem.Temporary)?.content)
        }
    }

    @Test
    fun readableLocalSentPdfNeighborPromotesWithoutRemoteDownloadOrCacheCopy() {
        val pdfCacheDir = File(testImageContext().cacheDir, "pdf_cache")
        pdfCacheDir.deleteRecursively()
        val remoteDownloads = AtomicInteger(0)
        val revokePdf = AtomicBoolean()
        withLocalPdfVisit(
            localFilename = "sent-local-neighbor.pdf",
            localContent = "%PDF-1.7 local-neighbor",
            attachmentId = "att-local-neighbor",
            attachmentName = "LocalNeighbor.pdf",
            routes = { path ->
                when (path) {
                    "/api/web/file-url" ->
                        if (revokePdf.get()) MockResponse().setResponseCode(403)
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
            revokePdf.set(true)
            model.pause()
            model.resume()
            val revoked = model.awaitProblem(pdfId, ArtifactProblem.Denied)
            assertAllNull(revoked?.content, revoked?.access)
        }
    }

    @Test
    fun failedLocalPdfFallbackClearsLocalContentWhenRemoteDownloadFails() {
        val failRemoteDownload = AtomicBoolean()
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
                        if (failRemoteDownload.get())
                            MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                        else MockResponse().setBody("%PDF-1.7 remote-ok")
                    else -> null
                }
            },
        ) { model, _, pdfId, pdfItem ->
            model.select(pdfId, pdfItem)
            model.await<Content.LocalPdf>(pdfId)

            failRemoteDownload.set(true)
            model.previewStore.fallbackFromLocalPdf(pdfId)
            assertNull(model.observePreview(pdfId).value?.content)
            assertNull(model.awaitProblem(pdfId, ArtifactProblem.Temporary)?.content)
            assertFalse(model.previewStore.canUseLocalPdf(pdfId))
        }
    }

    @Test
    fun resolvesDraftDocumentExtensionsToConcreteMimeTypes() {
        val actualValue =
            DraftChatAttachment("k5", "brief.md", "application/octet-stream").resolvedContentType()
        assertEquals("text/markdown", actualValue)
        val draftChatAttachment =
            DraftChatAttachment("k6", "payload.json", "application/octet-stream")
                .resolvedContentType()
        assertEquals("application/json", draftChatAttachment)
    }
}
