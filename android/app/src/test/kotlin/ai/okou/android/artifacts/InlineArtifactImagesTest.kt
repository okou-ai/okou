package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.api.ApiFailure
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.chat.*
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InlineArtifactImagesTest : AppFilesFixture() {

    private val onePixelPng by lazy { testPngBytes() }

    private class RequestGate {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        fun blockOnce() {
            if (started.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
        }
    }

    private fun withCatalogFixture(
        onSessionFailure: (Exception) -> Unit = { throw it },
        block: suspend TestScope.(ChatApi, ArtifactCatalogModel) -> Unit,
    ) =
        withArtifactCatalog(
            timeout = 15.seconds,
            activate = false,
            onSessionFailure = onSessionFailure,
            block = block,
        )

    private fun TestScope.observeEagerly(
        images: InlineArtifactImages,
        request: InlineImageRequest,
    ) = images.observe(request).stateIn(backgroundScope, SharingStarted.Eagerly, null)

    private fun TestScope.observeCachedEagerly(
        images: InlineArtifactImages,
        request: InlineImageRequest,
    ) = images.observeCached(request).stateIn(backgroundScope, SharingStarted.Eagerly, null)

    private suspend fun Flow<InlineImageState?>.awaitBitmap() =
        checkNotNull(first { it?.bitmap != null })

    private suspend fun Flow<InlineImageState?>.awaitUnavailable() =
        checkNotNull(first { it?.status == InlineImageStatus.Unavailable })

    private suspend fun Flow<InlineImageState?>.awaitReady() =
        checkNotNull(first { it?.status == InlineImageStatus.Ready })

    private fun imageRequest(source: String, width: Int = 80, threadId: String = CHAT_PERSONAL) =
        InlineImageRequest(threadId, source, width)

    private fun ChatAttachmentReference.imageRequest() =
        InlineImageRequest(CHAT_PERSONAL, attachmentPreviewId(), 240)

    private fun TestScope.collectEmissions(
        images: InlineArtifactImages,
        request: InlineImageRequest,
    ): Pair<MutableList<InlineImageState?>, Job> {
        val emissions = mutableListOf<InlineImageState?>()
        val collector = backgroundScope.launch { images.observe(request).collect(emissions::add) }
        return emissions to collector
    }

    private suspend fun assertUploadPreviewCleared(
        images: InlineArtifactImages,
        request: InlineImageRequest,
        cached: StateFlow<InlineImageState?>,
    ) {
        cached.first { it == null }
        assertNull(images.get(request))
        assertNull(images.thumbnail(CHAT_PERSONAL, request.source))
    }

    private suspend fun TestScope.whileBlocked(gate: RequestGate, block: suspend () -> Unit): Unit =
        releaseLatches(gate.release) {
            testScheduler.runCurrent()
            gate.started.await()
            block()
        }

    private suspend fun ChatApi.cacheUploadedPng(
        id: String,
        filename: String,
    ): ChatAttachmentReference {
        val (attachment, staged) = stagedPngAttachment(id, filename)
        service.artifacts.cacheUploadedVisual(attachment, staged)
        assertTrue(staged.delete())
        return attachment
    }

    private fun ChatAttachmentReference.authenticatedLink() =
        checkNotNull(inlineImageSource("/api/web/file-url?file_id=$id&filename=$filename"))

    private fun stagedPngAttachment(
        id: String,
        filename: String,
    ): Pair<ChatAttachmentReference, File> =
        ChatAttachmentReference(
            id = id,
            filename = filename,
            contentType = "image/png",
            size = onePixelPng.size.toLong(),
        ) to File(temporary.root, "staged-$filename").apply { writeBytes(onePixelPng) }

    private class UploadResolver(@Volatile var gate: RequestGate?, @Volatile var denied: Boolean) {
        val resolves = AtomicInteger()
        val downloads = AtomicInteger()
    }

    private fun ChatApi.stubUploadResolver(
        attachmentId: String,
        uploadPath: String? = null,
        gate: RequestGate? = null,
        denied: Boolean = false,
    ) =
        UploadResolver(gate, denied).also { resolver ->
            interceptCommand { request ->
                val url = checkNotNull(request.requestUrl)
                when {
                    url.encodedPath == "/api/web/file-url" &&
                        url.queryParameter("file_id") == attachmentId -> {
                        resolver.resolves.incrementAndGet()
                        resolver.gate?.blockOnce()
                        if (resolver.denied) {
                            MockResponse().setResponseCode(403)
                        } else {
                            val fileUrl =
                                server.url("${checkNotNull(uploadPath)}?X-Amz-Signature=s1")
                            """{"url":"$fileUrl","downloadUrl":"$fileUrl","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}"""
                                .toJsonResponse()
                        }
                    }
                    uploadPath != null && url.encodedPath == uploadPath -> {
                        resolver.downloads.incrementAndGet()
                        MockResponse().setResponseCode(500)
                    }
                    else -> null
                }
            }
        }

    @Test
    fun reopeningADocumentRechecksAnImageDeniedInAnotherChat() = withCatalogFixture { api, model ->
        val fixture = InlineImageFixture(api).apply { readyReferenceDenied = true }
        fixture.install(earlier = false)
        val images = model.inlineImages
        val source = "/artifacts/${fixture.readyReference}"
        val chat = imageRequest(source)
        val document = chat.copy(threadId = artifactDocumentImageScope("document"))

        images.observe(chat).awaitUnavailable()
        assertEquals(setOf(source), images.unavailableSources(document.threadId))
        images.observe(document).awaitUnavailable()
        assertEquals(listOf(fixture.readyReference), fixture.references.toList())

        fixture.readyReferenceDenied = false
        images.revisit(document.threadId)
        val restored = images.observe(document.copy(width = 160)).awaitBitmap()
        assertEquals(fixture.filename, restored.grant?.filename)
        assertEquals(emptySet<String>(), images.unavailableSources(document.threadId))
        assertEquals(emptySet<String>(), images.unavailableSources(chat.threadId))
        assertEquals(2, fixture.references.size)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
    }

    @Test
    fun revokingResultCardsClearsCrossChatMetadataPreservesWrittenLabelsAndRestoresAfterReauth() =
        withCatalogFixture { api, model ->
            val pdfRef = "cardpdf001.pdf"
            val csvRef = "cardcsv001.csv"
            val pdfLink = "/artifacts/$pdfRef"
            val csvLink = "/artifacts/$csvRef"
            val pdfStatus = AtomicInteger(200)
            val csvStatus = AtomicInteger(200)
            val pdfCalls = AtomicInteger(0)
            val csvCalls = AtomicInteger(0)
            val beforePdf = AtomicReference<() -> Unit> {}
            val coverUrl = api.server.url("/card-covers/pdf.png").toString()
            val fileUrl = api.server.url("/card-downloads/file").toString()

            api.interceptCommand { request ->
                when (checkNotNull(request.requestUrl).encodedPath) {
                    "/api/artifact-references/$pdfRef" -> {
                        pdfCalls.incrementAndGet()
                        beforePdf.get().invoke()
                        val code = pdfStatus.get()
                        if (code != 200) MockResponse().setResponseCode(code)
                        else
                            """{"url":"$fileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$fileUrl","downloadAllowed":true,"filename":"quarterly.pdf","contentType":"application/pdf","sizeBytes":245760,"previewImageUrl":"$coverUrl","artifactId":"art-card-pdf","target":{"kind":"file","id":"66666666-6666-4666-8666-666666666601"}}"""
                                .toJsonResponse()
                    }
                    "/api/artifact-references/$csvRef" -> {
                        csvCalls.incrementAndGet()
                        val code = csvStatus.get()
                        if (code != 200) MockResponse().setResponseCode(code)
                        else
                            """{"url":"$fileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$fileUrl","downloadAllowed":true,"filename":"ledger.csv","contentType":"text/csv","sizeBytes":245760,"artifactId":"art-card-csv","target":{"kind":"file","id":"66666666-6666-4666-8666-666666666602"}}"""
                                .toJsonResponse()
                    }
                    "/card-covers/pdf.png" ->
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(onePixelPng))
                    else -> null
                }
            }

            val images = model.inlineImages
            val covers = images.covers
            val chatAPdf = MessageCoverRequest(CHAT_PERSONAL, pdfLink, maxWidth = 640)
            val chatACsv =
                MessageCoverRequest(CHAT_PERSONAL, csvLink, hasPicture = false, maxWidth = 0)
            val documentScope = artifactDocumentImageScope("document")
            val docPdfNarrow = MessageCoverRequest(documentScope, "$pdfLink#page=2", maxWidth = 640)
            val docPdfWide = docPdfNarrow.copy(maxWidth = 800)
            val docCsv =
                MessageCoverRequest(documentScope, csvLink, hasPicture = false, maxWidth = 0)

            fun watch(request: MessageCoverRequest) =
                covers
                    .observe(request)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(request))
            val activeAPdf = watch(chatAPdf)
            val readyPdf = activeAPdf.first { it.status == MessageCoverStatus.Ready }
            assertEquals("quarterly.pdf", readyPdf.filename)
            assertEquals(245_760L, readyPdf.sizeBytes)
            assertNotNull(readyPdf.bitmap)
            val pdf = checkNotNull(parseMessageArtifact(pdfLink))
            val bareCard = pdf.replyArtifact(pdfRef)
            val labeledCard = pdf.replyArtifact("Quarterly Report")
            assertEquals("quarterly.pdf", bareCard.displayTitle(readyPdf))
            assertEquals("Quarterly Report", labeledCard.displayTitle(readyPdf))

            val readyCsv =
                covers.observe(chatACsv).first { it.status == MessageCoverStatus.Missing }
            assertEquals("ledger.csv", readyCsv.filename)
            assertEquals(245_760L, readyCsv.sizeBytes)

            pdfStatus.set(403)
            csvStatus.set(404)
            model.setActive(visible = true, showCatalog = false)
            model.select(pdfLink)
            model.observePreview(pdfLink).first { it?.problem == ArtifactProblem.Denied }
            val deniedPdf = activeAPdf.first { it.status == MessageCoverStatus.Denied }
            assertEquals(MessageArtifactCover(MessageCoverStatus.Denied), deniedPdf)
            assertEquals(pdfRef, bareCard.displayTitle(deniedPdf))
            assertEquals("Quarterly Report", labeledCard.displayTitle(deniedPdf))

            model.select(csvLink)
            model.observePreview(csvLink).first { it?.problem == ArtifactProblem.Missing }
            val missingCsv = MessageArtifactCover(MessageCoverStatus.Unavailable)
            assertEquals(missingCsv, covers.get(chatACsv))

            val pdfCallsAfterRevoke = pdfCalls.get()
            val csvCallsAfterRevoke = csvCalls.get()
            val docPdfState = watch(docPdfNarrow)
            assertEquals(deniedPdf, docPdfState.first { it.status == MessageCoverStatus.Denied })
            assertEquals(
                missingCsv,
                covers.observe(docCsv).first { it.status == MessageCoverStatus.Unavailable },
            )
            assertEquals(pdfCallsAfterRevoke, pdfCalls.get())
            assertEquals(csvCallsAfterRevoke, csvCalls.get())

            pdfStatus.set(200)
            csvStatus.set(200)
            val gate = RequestGate()
            beforePdf.set(gate::blockOnce)
            images.revisit(documentScope)
            whileBlocked(gate) {
                val wide =
                    covers.observe(docPdfWide).first { it.status == MessageCoverStatus.Ready }
                assertEquals("quarterly.pdf", wide.filename)
                assertEquals(245_760L, wide.sizeBytes)
                assertNotNull(wide.bitmap)
                assertEquals(emptySet<String>(), images.unavailableSources(documentScope))
            }
            for (observer in listOf(docPdfState, activeAPdf)) {
                val restored = observer.first { it.status == MessageCoverStatus.Ready }
                assertEquals(readyPdf.filename, restored.filename)
                assertEquals(readyPdf.sizeBytes, restored.sizeBytes)
                assertNotNull(restored.bitmap)
            }
            assertEquals(
                readyCsv,
                covers.observe(docCsv).first { it.status == MessageCoverStatus.Missing },
            )
        }

    @Test
    fun metadataPressureKeepsVisibleCoversAndAllowsEvictedDenialsToBeRechecked() =
        withCatalogFixture { api, model ->
            val fixture = InlineImageFixture(api)
            fixture.install(earlier = false)
            val images = model.inlineImages
            val visible = imageRequest("/artifacts/${fixture.readyReference}")
            val denied = imageRequest("/artifacts/${fixture.deniedReference}")
            observeEagerly(images, visible).awaitBitmap()
            images.observe(denied).awaitUnavailable()

            // Fill the metadata cache while reusing a single set of image bytes.
            val url = api.server.url("/inline-thumbnail/other.png")
            val other = checkNotNull(inlineImageSource(url.toString()))
            repeat(256) { index ->
                images.observe(imageRequest(other, threadId = "thread-$index")).awaitBitmap()
            }
            assertNotNull(images.thumbnail(CHAT_PERSONAL, visible.source))
            val expectedList = listOf(fixture.readyReference, fixture.deniedReference)
            assertEquals(expectedList, fixture.references.toList())

            images.revisit(CHAT_PERSONAL)
            images.observe(denied).awaitUnavailable()
            assertEquals(2, fixture.references.count { it == fixture.deniedReference })
        }

    @Test
    fun freshSessionRequiresAuthorizationBeforeReadingRetainedUploadedBytes() =
        withCatalogFixture { api, model ->
            val (attachment, staged) = stagedPngAttachment("uploaded-restart-1", "restart.png")
            val gate = RequestGate()
            val resolver =
                api.stubUploadResolver(
                    attachment.id,
                    "/chat-upload/restart.png",
                    gate,
                    denied = true,
                )

            // Retain bytes in the app-scoped Coil cache without recording a current-session
            // upload on ArtifactService (simulates app restart / sign-out / workspace
            // switch).
            assertTrue(
                api.service.artifacts.images.retainLocalFile(
                    uploadedAttachmentImageKey(attachment.id),
                    staged,
                ),
            )
            assertTrue(staged.delete())

            val images = model.inlineImages
            val request = attachment.imageRequest()
            assertNull(images.get(request))
            assertNull(images.thumbnail(CHAT_PERSONAL, request.source))

            val (emissions, collector) = collectEmissions(images, request)
            val observed = observeEagerly(images, request)
            whileBlocked(gate) {
                assertNull(images.get(request)?.bitmap)
                assertTrue(emissions.none { it?.bitmap != null })
            }

            assertNull(observed.awaitUnavailable().bitmap)
            assertTrue(emissions.none { it?.bitmap != null })

            // Once the server grants access, persistent disk bytes are still reused without
            // downloading over the network.
            resolver.denied = false
            runStep { images.revisit(CHAT_PERSONAL) }
            assertNotNull(observed.awaitReady().bitmap)
            assertEquals(0, resolver.downloads.get())
            collector.cancel()
        }

    @Test
    fun revokingAuthenticatedFileLinkClearsMatchingSessionUploadedPreview() =
        withCatalogFixture { api, model ->
            val attachment = api.cacheUploadedPng("uploaded-auth-link-1", "shared.png")

            val images = model.inlineImages
            val request = attachment.imageRequest()
            val cached = observeCachedEagerly(images, request)
            cached.awaitBitmap()

            runStep { images.revoke(attachment.authenticatedLink()) }
            assertUploadPreviewCleared(images, request, cached)
        }

    @Test
    fun revokingAuthenticatedFileLinkClearsDiskDecodedSessionPreviewAndActiveObserver() =
        withCatalogFixture { api, model ->
            val attachment =
                api.cacheUploadedPng("uploaded-disk-preview-revoke-1", "disk-preview.png")
            val gate = RequestGate()
            api.stubUploadResolver(attachment.id, gate = gate, denied = true)

            val uploadedKey = uploadedAttachmentImageKey(attachment.id)
            // Simulate memory pressure evicting the warmed upload key before observe()
            // falls back to readCachedUploadedVisual() from disk.
            api.service.artifacts.images.removeMemoryPreview(uploadedKey)

            val images = model.inlineImages
            val request = attachment.imageRequest()
            val observed = observeEagerly(images, request)
            whileBlocked(gate) {
                observed.awaitBitmap()
                assertNotNull(api.service.artifacts.images.cachedBitmap(uploadedKey, 240))

                runStep { images.revoke(attachment.authenticatedLink()) }

                observed.first { it != null && it.bitmap == null }
                assertNull(images.get(request)?.bitmap)
                assertNull(images.thumbnail(CHAT_PERSONAL, request.source))
                assertNull(api.service.artifacts.images.cachedBitmap(uploadedKey, 240))
            }
            observed.awaitUnavailable()
        }

    @Test
    fun inlineImageSessionFailuresRevokeCachedAccessAndReportWorkspaceFailures() {
        val failures = mutableListOf<Exception>()
        withCatalogFixture(onSessionFailure = failures::add) { api, model ->
            val fixture = InlineImageFixture(api).also { it.install(earlier = false) }
            val images = model.inlineImages
            val first = imageRequest("/artifacts/${fixture.readyReference}")
            val second =
                imageRequest(
                    "/artifacts/${fixture.earlierReference}",
                    threadId = artifactDocumentImageScope("document"),
                )
            val firstState = observeEagerly(images, first)
            val secondState = observeEagerly(images, second)
            firstState.awaitBitmap()
            secondState.awaitBitmap()

            val responseStatus = AtomicInteger(401)
            api.interceptCommand { request ->
                when (checkNotNull(request.requestUrl).encodedPath) {
                    "/api/artifact-references/${fixture.readyReference}" ->
                        if (responseStatus.get() == 401) MockResponse().setResponseCode(401)
                        else null
                    "/api/artifact-references/${fixture.earlierReference}" ->
                        if (responseStatus.get() == 426) {
                            """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update required"},"minimumSupportedVersion":"0.3.0"}"""
                                .toJsonResponse(426)
                        } else null
                    else -> null
                }
            }

            runStep { images.revisit(first.threadId) }
            assertNull(firstState.awaitUnavailable().bitmap)
            assertTrue(first.source in images.unavailableSources(first.threadId))
            assertEquals(401, (failures.single() as ApiFailure.Http).status)

            responseStatus.set(426)
            runStep { images.revisit(second.threadId) }
            assertNull(secondState.awaitUnavailable().bitmap)
            assertTrue(second.source in images.unavailableSources(second.threadId))
            assertEquals(2, failures.size)
            val updateFailure = failures.last() as ApiFailure.UpdateRequired
            assertEquals("0.3.0", updateFailure.requirement.minimumSupportedVersion)
        }
    }

    private fun ArtifactFileRoutes.archiveFile(
        index: Int,
        filename: String,
        contentType: String,
        bytes: ByteArray,
        downloads: AtomicInteger? = null,
    ): String {
        val id = "20000000-1000-4000-8000-${index.toString().padStart(12, '0')}"
        file(
            id = id,
            filename = filename,
            bytes = bytes,
            ref = "arc${index.toString().padStart(7, '0')}.${filename.substringAfterLast('.')}",
            contentType = contentType,
            date = "2026-12-18T10:00:00.000Z",
            path = "/bytes/$filename",
            body =
                downloads?.let { counter ->
                    {
                        counter.incrementAndGet()
                        bytesResponse(bytes)
                    }
                },
        )
        return id
    }

    @Test
    fun marksDeclaredGzipBombTarArchiveAsUnsafeAndEvictsCachedFile() {
        // Single TAR header declaring a 200 MiB entry inside a tiny gzip stream triggers the
        // pre-skip bomb classification (>128 MiB ceiling and >100x ratio) without large test RAM.
        val downloads = AtomicInteger()
        var bombId = ""
        withArtifactFileCatalog({
            val bytes = buildDeclaredBombTarGzBytes()
            bombId = archiveFile(4, "bomb.tar.gz", "application/gzip", bytes, downloads)
        }) { model ->
            model.select(bombId, ArtifactItem(bombId, "bomb.tar.gz", Kind.File, null))
            val preview =
                model.observePreview(bombId).first { it?.content == ArtifactContent.ZipUnsafe }
            assertEquals(Kind.Zip, checkNotNull(preview).item?.kind)
            assertEquals(1, downloads.get())
        }
    }

    @Test
    fun previewTargetsRetainTheIdentityNeededToRevokeInlineImages() {
        val attachment = ChatAttachmentReference("att/1", "team photo (final).png", "image/png")
        val id = attachment.attachmentPreviewId()
        val parsed = parsePreviewTarget(id) as PreviewTarget.ChatAttachment
        assertEquals(attachment, parsed.attachment)
        assertEquals(id, parsed.inlineRevokeSource)
        val photo = externalMediaPreviewId("https://cdn.example.test/photo.jpg")
        assertEquals(photo, parsePreviewTarget(photo).inlineRevokeSource)
        val link = "https://a.okou.io/abc1234567.png"
        assertEquals(externalMediaPreviewId(link), parsePreviewTarget(link).inlineRevokeSource)
        assertTrue(parsePreviewTarget("https://a.okou.io/abc1234567.mp4").isVideo)
        assertNull(parsePreviewTarget("https://fixture.okou.app/").inlineRevokeSource)
        val catalogId = "10000000-1000-4000-8000-000000000001"
        assertEquals(PreviewTarget.Artifact(catalogId), parsePreviewTarget(catalogId))
    }
}
