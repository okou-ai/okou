package ai.okou.android.artifacts

import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.releaseLatches
import ai.okou.android.toJsonResponse
import android.graphics.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class MessageArtifactCoversTest {
    private class RequestGate {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        fun blockOnce() {
            if (started.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
        }
    }

    private suspend fun TestScope.whileBlocked(gate: RequestGate, block: suspend () -> Unit) =
        releaseLatches(gate.release) {
            testScheduler.runCurrent()
            gate.started.await()
            block()
        }

    private suspend fun MessageArtifactCovers.awaitCover(
        ref: String,
        withPicture: Boolean = true,
        maxHeight: Int? = null,
        threadId: String = "thread-1",
    ) =
        observe(
                MessageCoverRequest(
                    threadId,
                    "/artifacts/$ref",
                    withPicture,
                    maxWidth = if (withPicture) 640 else 0,
                    maxHeight = maxHeight,
                ),
            )
            .first { it.status != MessageCoverStatus.Loading }

    private fun withApi(block: suspend TestScope.(ArtifactsTestApi) -> Unit) = runTest {
        ArtifactsTestApi().use { block(it) }
    }

    private fun pngOf(width: Int, height: Int, color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream()
            .also {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
            }
            .toByteArray()
    }

    private fun TestScope.watch(covers: MessageArtifactCovers, request: MessageCoverRequest) =
        covers
            .observe(request)
            .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(request))

    private fun fileResponse(
        fileUrl: String,
        artifactId: String,
        filename: String,
        sizeBytes: Long,
        previewImageUrl: String? = null,
        contentType: String = "application/pdf",
    ): MockResponse {
        val targetId = UUID.nameUUIDFromBytes(artifactId.encodeToByteArray())
        val preview = previewImageUrl?.let { ""","previewImageUrl":"$it"""" }.orEmpty()
        return """{"url":"$fileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$fileUrl","downloadAllowed":true,"filename":"$filename","contentType":"$contentType","sizeBytes":$sizeBytes,"artifactId":"$artifactId"$preview,"target":{"kind":"file","id":"$targetId"}}"""
            .toJsonResponse()
    }

    @Test
    fun coverWidthsAreBucketedAndBoundedEvenForOversizedRequests() {
        assertEquals(256, MessageCoverRequest.coverWidthBucket(0))
        assertEquals(448, MessageCoverRequest.coverWidthBucket(432))
        assertEquals(800, MessageCoverRequest.coverWidthBucket(Int.MAX_VALUE))
    }

    @Test
    fun directoryDenialDropsSharedChatCoverMetadataUntilARevisit() =
        withArtifactCatalogModel { api, chat, owners ->
            val directory = chat.directory().also { owners.put("directory", it) }
            val ref = "sizedfile1.pdf"
            val request = MessageCoverRequest("thread-1", "/artifacts/$ref", hasPicture = false)
            val fileUrl = api.server.url("/downloads/report.pdf").toString()
            api.onPath("/api/artifact-references/$ref") {
                fileResponse(fileUrl, "art-report", "report.pdf", 512L)
            }
            val covers = chat.inlineImages.covers
            covers.observe(request).first { it.filename == "report.pdf" }
            assertEquals("report.pdf", directory.inlineImages.covers.get(request).filename)

            api.onPath("/api/artifacts/catalog") { MockResponse().setResponseCode(403) }
            directory.setActive(true)
            directory.observeCatalog(ArtifactQuery()).first {
                it.failedRead == ArtifactCatalogFailure.Denied
            }
            assertNull(covers.get(request).filename)
            assertNull(covers.get(request).sizeBytes)

            api.onPath("/api/artifact-references/$ref") {
                fileResponse(fileUrl, "art-report", "updated.pdf", 1024L)
            }
            val fresh = covers.observe(request).first { it.status != MessageCoverStatus.Loading }
            assertEquals("updated.pdf", fresh.filename)
            assertEquals(1024L, fresh.sizeBytes)
        }

    @Test
    fun referenceCoverResolvesSizeInSingleInfoRequestWithoutCatalogLookup() = withApi { api ->
        val refWithSize = "sizedfile1.csv"
        val refLegacy = "legacyfil1.csv"
        val fileUrl = api.server.url("/downloads/report.csv").toString()
        val seen = CopyOnWriteArrayList<String>()
        api.commandResponse = { req ->
            val path = req.requestUrl?.encodedPath.orEmpty()
            seen += path
            when (path) {
                "/api/artifact-references/$refWithSize" ->
                    """{"url":"$fileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$fileUrl","downloadAllowed":true,"filename":"report.csv","contentType":"text/csv","sizeBytes":245760,"artifactId":"art-sized-1","target":{"kind":"file","id":"11111111-1111-4111-8111-111111111111"}}"""
                        .toJsonResponse()
                "/api/artifact-references/$refLegacy" ->
                    """{"url":"$fileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$fileUrl","downloadAllowed":true,"filename":"legacy.csv","contentType":"text/csv","artifactId":"art-legacy-1","target":{"kind":"file","id":"22222222-2222-4222-8222-222222222222"}}"""
                        .toJsonResponse()
                else -> null
            }
        }
        val covers = MessageArtifactCovers(api.artifacts, backgroundScope, ::artifactProblem)
        val sized = covers.awaitCover(refWithSize, withPicture = false)
        assertEquals(MessageCoverStatus.Missing, sized.status)
        assertEquals("report.csv", sized.filename)
        assertEquals(245760L, sized.sizeBytes)

        val legacy = covers.awaitCover(refLegacy, withPicture = false)
        assertEquals(MessageCoverStatus.Missing, legacy.status)
        assertEquals("legacy.csv", legacy.filename)
        assertNull(legacy.sizeBytes)

        assertEquals(
            listOf("/api/artifact-references/$refWithSize", "/api/artifact-references/$refLegacy"),
            seen,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun coverDecodingBoundsSlidesToBoxAndKeepsCroppedDocumentsFullWidth() = withApi { api ->
        val slideRef = "slide00001.pptx"
        val docRef = "document01.pdf"
        val slideCoverUrl = api.server.url("/covers/slide.png").toString()
        val docCoverUrl = api.server.url("/covers/doc.png").toString()
        val slideFileUrl = api.server.url("/downloads/deck.pptx").toString()
        val docFileUrl = api.server.url("/downloads/spec.pdf").toString()
        val slideBytes = pngOf(1600, 1200, Color.BLUE)
        val docBytes = pngOf(1000, 1400, Color.GREEN)
        api.commandResponse = { req ->
            when (req.requestUrl?.encodedPath) {
                "/api/artifact-references/$slideRef" ->
                    """{"url":"$slideFileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$slideFileUrl","downloadAllowed":true,"filename":"deck.pptx","contentType":"application/vnd.openxmlformats-officedocument.presentationml.presentation","sizeBytes":1048576,"previewImageUrl":"$slideCoverUrl","target":{"kind":"file","id":"33333333-3333-4333-8333-333333333333"}}"""
                        .toJsonResponse()
                "/api/artifact-references/$docRef" ->
                    """{"url":"$docFileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$docFileUrl","downloadAllowed":true,"filename":"spec.pdf","contentType":"application/pdf","sizeBytes":524288,"previewImageUrl":"$docCoverUrl","target":{"kind":"file","id":"44444444-4444-4444-8444-444444444444"}}"""
                        .toJsonResponse()
                "/covers/slide.png" -> pngResponse(slideBytes)
                "/covers/doc.png" -> pngResponse(docBytes)
                else -> null
            }
        }
        val covers = MessageArtifactCovers(api.artifacts, backgroundScope, ::artifactProblem)
        val slide = covers.awaitCover(slideRef, maxHeight = 360)
        val slideBitmap = checkNotNull(slide.bitmap)
        assertEquals(480, slideBitmap.width)
        assertEquals(360, slideBitmap.height)

        val doc = covers.awaitCover(docRef, maxHeight = null)
        val docBitmap = checkNotNull(doc.bitmap)
        assertEquals(640, docBitmap.width)
        assertEquals(896, docBitmap.height)
    }

    @Test
    fun thumbnailResizeTransformsMatchSlideAndDocumentCoverShapes() = withApi { api ->
        with(api.artifacts) {
            val r2 =
                checkNotNull(
                    parseHttpsUrl(
                        "https://bucket.r2.cloudflarestorage.com/private-artifacts/id/cover.png?X-Amz-Signature=sig",
                    ),
                )
            val expected =
                "https://a.okou.io/cdn-cgi/image/width=800,height=450,fit=scale-down,format=auto,quality=85,metadata=none/$r2"
            assertEquals(expected, r2.inlineThumbnail(800, "image/*", 450)?.toString())
            assertEquals(
                "https://a.okou.io/cdn-cgi/image/width=800,fit=scale-down,format=auto,quality=85,metadata=none/$r2",
                r2.inlineThumbnail(800, "image/*", InlineImageRequest.PAGE_HEIGHT)?.toString(),
            )
            val staticCover = "https://static.okou.io/templates/cover.png".toHttpUrl()
            assertNotNull(staticCover.inlineThumbnail(640, "image/*", 360))
            assertEquals(
                "https://static.okou.io/cdn-cgi/image/width=640,fit=scale-down,format=auto,quality=85,metadata=none/templates/cover.png",
                staticCover
                    .inlineThumbnail(640, "image/*", InlineImageRequest.PAGE_HEIGHT)
                    ?.toString(),
            )
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun revokingClearsActiveInactiveAndMetadataOnlyCardsAcrossChatsFragmentsAndSizes() {
        checkRevocation(403, MessageCoverStatus.Denied)
        checkRevocation(404, MessageCoverStatus.Unavailable)
    }

    private suspend fun Flow<MessageArtifactCover>.awaitResult() = first {
        it.status != MessageCoverStatus.Loading
    }

    private fun checkRevocation(httpCode: Int, expectedStatus: MessageCoverStatus) =
        withApi { api ->
            val pdfRef = "revokepdf1.pdf"
            val csvRef = "revokecsv1.csv"
            val otherRef = "keepalive1.pdf"
            val pdfCoverUrl = api.server.url("/covers/revoke-pdf.png").toString()
            val otherCoverUrl = api.server.url("/covers/keep-pdf.png").toString()
            val fileUrl = api.server.url("/downloads/file").toString()
            val coverBytes = pngOf(640, 480, Color.BLUE)
            val rejectStatus = AtomicInteger(0)
            val pdfLookups = AtomicInteger(0)
            val csvLookups = AtomicInteger(0)

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$pdfRef" -> {
                        pdfLookups.incrementAndGet()
                        val code = rejectStatus.get()
                        if (code != 0) MockResponse().setResponseCode(code)
                        else
                            fileResponse(
                                fileUrl,
                                "art-pdf-revoke",
                                "brief.pdf",
                                245_760L,
                                pdfCoverUrl,
                            )
                    }
                    "/api/artifact-references/$csvRef" -> {
                        csvLookups.incrementAndGet()
                        val code = rejectStatus.get()
                        if (code != 0) MockResponse().setResponseCode(code)
                        else
                            fileResponse(
                                fileUrl,
                                "art-csv-revoke",
                                "ledger.csv",
                                245_760L,
                                contentType = "text/csv",
                            )
                    }
                    "/api/artifact-references/$otherRef" ->
                        fileResponse(
                            fileUrl,
                            "art-other-keep",
                            "unrelated.pdf",
                            128_000L,
                            otherCoverUrl,
                        )
                    "/covers/revoke-pdf.png",
                    "/covers/keep-pdf.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            val images = InlineArtifactImages(api.artifacts, backgroundScope, ::artifactProblem)
            val covers = images.covers

            val activePdfA = MessageCoverRequest("chat-a", "/artifacts/$pdfRef", maxWidth = 640)
            val inactivePdfA =
                MessageCoverRequest("chat-a", "/artifacts/$pdfRef#page=2", maxWidth = 800)
            val docScope = artifactDocumentImageScope("doc-1")
            val docPdf = MessageCoverRequest(docScope, "/artifacts/$pdfRef", maxWidth = 640)
            val csvA =
                MessageCoverRequest(
                    "chat-a",
                    "/artifacts/$csvRef",
                    hasPicture = false,
                    maxWidth = 0,
                )
            val unrelatedA = MessageCoverRequest("chat-a", "/artifacts/$otherRef", maxWidth = 640)

            val observedPdf = watch(covers, activePdfA)
            val readyPdf = observedPdf.awaitResult()
            assertEquals(MessageCoverStatus.Ready, readyPdf.status)
            assertEquals("brief.pdf", readyPdf.filename)
            assertEquals(245_760L, readyPdf.sizeBytes)
            assertNotNull(readyPdf.bitmap)

            val observedDocPdf = watch(covers, docPdf)
            val pausedPdf =
                covers
                    .observeCached(inactivePdfA)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(inactivePdfA))

            assertNotNull(observedDocPdf.awaitResult().bitmap)
            val readyInactive = covers.observe(inactivePdfA).awaitResult()
            assertNotNull(readyInactive.bitmap)
            testScheduler.runCurrent()
            assertEquals(readyInactive, pausedPdf.value)

            val readyCsv = covers.observe(csvA).awaitResult()
            assertEquals(MessageCoverStatus.Missing, readyCsv.status)
            assertEquals("ledger.csv", readyCsv.filename)
            assertEquals(245_760L, readyCsv.sizeBytes)

            val readyOther = covers.observe(unrelatedA).awaitResult()
            assertNotNull(readyOther.bitmap)

            val pdfBefore = pdfLookups.get()
            val csvBefore = csvLookups.get()
            rejectStatus.set(httpCode)
            images.revoke("/artifacts/$pdfRef")
            images.revoke("/artifacts/$csvRef")
            images.invalidate(setOf(docScope))

            testScheduler.runCurrent()
            val cleared = MessageArtifactCover(MessageCoverStatus.Unavailable)
            assertEquals(cleared, observedPdf.value)
            assertEquals(cleared, observedDocPdf.value)
            assertEquals(cleared, pausedPdf.value)
            assertEquals(cleared, covers.get(csvA))
            assertEquals(pdfBefore, pdfLookups.get())
            assertEquals(csvBefore, csvLookups.get())

            images.revisit("chat-a")
            // Revocation and 404 both yield Unavailable. Watch the new read without starting one.
            assertEquals(MessageCoverStatus.Loading, covers.get(activePdfA).status)
            val rejected = MessageArtifactCover(expectedStatus)
            assertEquals(rejected, covers.observeCached(activePdfA).awaitResult())
            testScheduler.runCurrent()
            assertEquals(rejected, observedPdf.value)
            assertTrue(pdfLookups.get() > pdfBefore)

            assertEquals(rejected, covers.observe(csvA).awaitResult())
            assertTrue(csvLookups.get() > csvBefore)

            // A lookup without the CSV extension would also get the server's default 404.
            val requestsAfterRecheck = api.server.requestCount
            val chatBPdf =
                MessageCoverRequest(
                    "chat-b",
                    "https://app.okou.ai/artifacts/$pdfRef#page=3",
                    maxWidth = 448,
                )
            val chatBCsv =
                MessageCoverRequest(
                    "chat-b",
                    "/artifacts/${csvRef.substringBefore('.')}",
                    hasPicture = false,
                    maxWidth = 0,
                )
            assertEquals(rejected, covers.observe(chatBPdf).awaitResult())
            assertEquals(rejected, covers.observe(chatBCsv).awaitResult())
            assertEquals(requestsAfterRecheck, api.server.requestCount)

            assertEquals(readyOther, covers.get(unrelatedA))
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun delayedCoverReadsCannotRestoreRevokedDataAfterOriginalOrThumbnailRevocation() =
        withApi { api ->
            val infoRef = "delayinfo1.pdf"
            val thumbRef = "delaythmb1.pdf"
            val infoCoverUrl = api.server.url("/covers/delay-info.png").toString()
            val thumbCoverUrl = api.server.url("/covers/delay-thumb.png").toString()
            val fileUrl = api.server.url("/downloads/delay.pdf").toString()
            val coverBytes = pngOf(640, 480, Color.GREEN)

            val infoGate = RequestGate()
            val thumbGate = RequestGate()
            val thumbRefCalls = AtomicInteger(0)

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$infoRef" -> {
                        infoGate.blockOnce()
                        fileResponse(
                            fileUrl,
                            "art-delay-info",
                            "stale-info.pdf",
                            245_760L,
                            infoCoverUrl,
                        )
                    }
                    "/api/artifact-references/$thumbRef" ->
                        if (thumbRefCalls.incrementAndGet() == 1) {
                            fileResponse(
                                fileUrl,
                                "art-delay-thumb",
                                "stale-thumb.pdf",
                                245_760L,
                                thumbCoverUrl,
                            )
                        } else {
                            MockResponse().setResponseCode(404)
                        }
                    "/covers/delay-info.png" -> pngResponse(coverBytes)
                    "/covers/delay-thumb.png" -> {
                        thumbGate.blockOnce()
                        pngResponse(coverBytes)
                    }
                    else -> null
                }
            }

            val thumbReqA = MessageCoverRequest("chat-a", "/artifacts/$thumbRef", maxWidth = 640)
            // Join the client reads before checking what a returning card would see.
            val settled = coroutineScope {
                val images = InlineArtifactImages(api.artifacts, this, ::artifactProblem)
                val covers = images.covers

                val infoReq = MessageCoverRequest("chat-a", "/artifacts/$infoRef", maxWidth = 640)
                val infoState = watch(covers, infoReq)
                whileBlocked(infoGate) {
                    images.revoke("/artifacts/$infoRef", ArtifactProblem.Denied)
                    infoState.first { it.status == MessageCoverStatus.Denied }
                }
                api.cancelledRequests.receive()
                val denied = MessageArtifactCover(MessageCoverStatus.Denied)
                assertEquals(denied, infoState.value)
                assertEquals(denied, covers.get(infoReq))

                val thumbReqB =
                    MessageCoverRequest("chat-b", "/artifacts/$thumbRef#page=4", maxWidth = 800)
                val thumbStateA = watch(covers, thumbReqA)
                whileBlocked(thumbGate) {
                    val missing = covers.observe(thumbReqB).awaitResult()
                    assertEquals(MessageArtifactCover(MessageCoverStatus.Unavailable), missing)
                    thumbStateA.first { it.status == MessageCoverStatus.Unavailable }
                }
                covers
            }
            assertEquals(
                MessageArtifactCover(MessageCoverStatus.Unavailable),
                settled.get(thumbReqA),
            )
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun temporaryOriginalAndThumbnailFailuresPreserveAccessAndUnrelatedCards() = withApi { api ->
        val thumbDenyRef = "thumbdeny1.pdf"
        val thumbMissRef = "thumbmiss1.pdf"
        val thumbTmpRef = "thumbtmp01.pdf"
        val tempInfoRef = "tempinfo01.pdf"
        val fileUrl = api.server.url("/downloads/doc.pdf").toString()
        val coverBytes = pngOf(640, 480, Color.RED)
        val thumbTmpStatus = AtomicInteger(500)
        val stableLookups = AtomicInteger()

        api.commandResponse = { req ->
            when (req.requestUrl?.encodedPath) {
                "/api/artifact-references/$thumbDenyRef" ->
                    fileResponse(
                        fileUrl,
                        "art-thumb-403",
                        "thumb-403.pdf",
                        524_288L,
                        api.server.url("/covers/thumb-403.png").toString(),
                    )
                "/api/artifact-references/$thumbMissRef" ->
                    fileResponse(
                        fileUrl,
                        "art-thumb-404",
                        "thumb-404.pdf",
                        312_000L,
                        api.server.url("/covers/thumb-404.png").toString(),
                    )
                "/api/artifact-references/$thumbTmpRef" ->
                    fileResponse(
                        fileUrl,
                        "art-thumb-500",
                        "thumb-500.pdf",
                        400_000L,
                        api.server.url("/covers/thumb-500.png").toString(),
                    )
                "/api/artifact-references/$tempInfoRef" ->
                    if (stableLookups.incrementAndGet() > 1)
                        MockResponse().setResponseCode(500).addHeader("Retry-After", "0")
                    else
                        fileResponse(
                            fileUrl,
                            "art-temp-info",
                            "stable.pdf",
                            600_000L,
                            api.server.url("/covers/stable.png").toString(),
                        )
                "/covers/thumb-403.png" -> MockResponse().setResponseCode(403)
                "/covers/thumb-404.png" -> MockResponse().setResponseCode(404)
                "/covers/thumb-500.png" ->
                    if (thumbTmpStatus.get() == 200) pngResponse(coverBytes)
                    else MockResponse().setResponseCode(thumbTmpStatus.get())
                "/covers/stable.png" -> pngResponse(coverBytes)
                else -> null
            }
        }

        val stableReq = MessageCoverRequest("chat-b", "/artifacts/$tempInfoRef", maxWidth = 640)
        // A failed refresh keeps the same value, so wait for the read itself to finish.
        val (settled, original) =
            coroutineScope {
                val images = InlineArtifactImages(api.artifacts, this, ::artifactProblem)
                val covers = images.covers

                val deniedThumb = covers.awaitCover(thumbDenyRef, threadId = "chat-a")
                assertEquals(MessageCoverStatus.Missing, deniedThumb.status)
                assertEquals("thumb-403.pdf", deniedThumb.filename)
                assertEquals(524_288L, deniedThumb.sizeBytes)
                assertNull(deniedThumb.bitmap)
                assertEquals(emptySet<String>(), images.unavailableSources("chat-a"))

                val missingThumb = covers.awaitCover(thumbMissRef, threadId = "chat-a")
                assertEquals(MessageCoverStatus.Missing, missingThumb.status)
                assertEquals("thumb-404.pdf", missingThumb.filename)
                assertEquals(312_000L, missingThumb.sizeBytes)
                assertNull(missingThumb.bitmap)

                val tmpReq =
                    MessageCoverRequest("chat-a", "/artifacts/$thumbTmpRef", maxWidth = 640)
                val tmpState = watch(covers, tmpReq)
                val failedThumb = tmpState.first { it.status == MessageCoverStatus.Failed }
                assertEquals("thumb-500.pdf", failedThumb.filename)
                assertEquals(400_000L, failedThumb.sizeBytes)
                assertNull(failedThumb.bitmap)

                thumbTmpStatus.set(200)
                covers.retry(tmpReq)
                val recoveredThumb = tmpState.first { it.status == MessageCoverStatus.Ready }
                assertNotNull(recoveredThumb.bitmap)
                assertEquals("thumb-500.pdf", recoveredThumb.filename)

                val stableState = watch(covers, stableReq)
                val firstStable = stableState.first { it.status == MessageCoverStatus.Ready }
                assertNotNull(firstStable.bitmap)
                covers.invalidate(setOf(stableReq.threadId), discard = false)
                covers to firstStable
            }
        assertTrue(stableLookups.get() > 1)
        assertEquals("stable.pdf", original.filename)
        assertEquals(original, settled.get(stableReq))
    }

    @Test
    fun firstDenialIsSharedAcrossChatsWithoutAnotherLookup() = withApi { api ->
        val lookups = AtomicInteger()
        api.onPath("/api/artifact-references/reauthpdf1.pdf") {
            lookups.incrementAndGet()
            MockResponse().setResponseCode(403)
        }
        val covers = InlineArtifactImages(api.artifacts, backgroundScope, ::artifactProblem).covers
        for (chat in listOf("chat-a", "chat-b")) {
            val request = MessageCoverRequest(chat, "/artifacts/reauthpdf1.pdf", maxWidth = 640)
            assertEquals(
                MessageArtifactCover(MessageCoverStatus.Denied),
                covers.observe(request).awaitResult(),
            )
        }
        assertEquals(1, lookups.get())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hostedSitePreviewRevocationClearsCardsAcrossPathsAndChats() =
        withArtifactCatalogModel { api, model, _ ->
            val root = "https://lumina.okou.app/"
            val subpage = "https://lumina.okou.app/page-2#top"
            val coverUrl = api.server.url("/covers/lumina.png").toString()
            val coverBytes = pngOf(800, 450, Color.CYAN)
            val previewDenied = AtomicInteger(0)

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/host/sites/lumina/preview" ->
                        if (previewDenied.get() != 0)
                            MockResponse().setResponseCode(previewDenied.get())
                        else sitePreviewResponse(url = root, previewImageUrl = coverUrl)
                    "/covers/lumina.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            val covers = model.inlineImages.covers
            val reqA = MessageCoverRequest("chat-a", root, maxWidth = 800)
            val reqB = MessageCoverRequest("chat-b", subpage, maxWidth = 640)
            val activeA = watch(covers, reqA)
            assertNotNull(activeA.first { it.status == MessageCoverStatus.Ready }.bitmap)
            val readyB = covers.observe(reqB).first { it.status == MessageCoverStatus.Ready }
            assertNotNull(readyB.bitmap)

            previewDenied.set(403)
            model.setActive(visible = true, showCatalog = false)
            model.select(subpage)
            val preview = model.observePreview(subpage)
            preview.first { it?.problem == ArtifactProblem.Denied }
            val denied = MessageArtifactCover(MessageCoverStatus.Denied)
            assertEquals(denied, activeA.first { it.status == MessageCoverStatus.Denied })
            assertEquals(denied, covers.get(reqB))

            previewDenied.set(0)
            model.inlineImages.revisit("chat-a")
            assertNotNull(activeA.first { it.status == MessageCoverStatus.Ready }.bitmap)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun artifactEvictionDiscardsCachedCoversAndCancelsInFlightSiblings() = withApi { api ->
        val ref = "evictpdf01.pdf"
        val coverUrl = api.server.url("/covers/evict.png").toString()
        val fileUrl = api.server.url("/downloads/evict.pdf").toString()
        val coverBytes = pngOf(640, 480, Color.YELLOW)
        val lookups = AtomicInteger(0)
        val siblingGate = RequestGate()

        api.commandResponse = { req ->
            when (req.requestUrl?.encodedPath) {
                "/api/artifact-references/$ref" ->
                    when (lookups.incrementAndGet()) {
                        1 -> fileResponse(fileUrl, "art-evict-1", "v1.pdf", 100_000L, coverUrl)
                        2 -> {
                            siblingGate.blockOnce()
                            fileResponse(
                                fileUrl,
                                "art-evict-1",
                                "stale-sibling.pdf",
                                100_000L,
                                coverUrl,
                            )
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                "/covers/evict.png" -> pngResponse(coverBytes)
                else -> null
            }
        }

        val covers = MessageArtifactCovers(api.artifacts, backgroundScope, ::artifactProblem)
        val reqA = MessageCoverRequest("chat-a", "/artifacts/$ref", maxWidth = 640)
        val reqB = MessageCoverRequest("chat-b", "/artifacts/$ref#page=2", maxWidth = 800)
        val stateA = watch(covers, reqA)
        val first = stateA.first { it.status == MessageCoverStatus.Ready }
        assertEquals("v1.pdf", first.filename)
        assertNotNull(first.bitmap)

        val stateB = watch(covers, reqB)
        whileBlocked(siblingGate) { covers.evictArtifacts(setOf("art-evict-1")) }
        api.cancelledRequests.receive()
        val cleared = MessageArtifactCover(MessageCoverStatus.Unavailable)
        assertEquals(cleared, stateA.first { it.status == MessageCoverStatus.Unavailable })
        assertEquals(cleared, stateB.first { it.status == MessageCoverStatus.Unavailable })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun previewAuthorizationClearsRevokedResultCardsWithoutRevisit() =
        withArtifactCatalogModel { api, model, _ ->
            val ref = "reauthdoc1.md"
            val link = "/artifacts/$ref"
            val siteRoot = "https://reauth-site.okou.app/"
            val coverUrl = api.server.url("/covers/reauth-doc.png").toString()
            val siteCoverUrl = api.server.url("/covers/reauth-site.png").toString()
            val fileUrl = api.server.url("/downloads/reauth-doc.md").toString()
            val coverBytes = pngOf(640, 480, Color.BLUE)
            val docStatus = AtomicInteger(200)
            val siteStatus = AtomicInteger(200)

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$ref" ->
                        if (docStatus.get() != 200) MockResponse().setResponseCode(docStatus.get())
                        else
                            fileResponse(
                                fileUrl,
                                "art-preview-reauth",
                                "brief.md",
                                12_345L,
                                coverUrl,
                                contentType = "text/markdown",
                            )
                    "/downloads/reauth-doc.md" ->
                        MockResponse()
                            .setHeader("Content-Type", "text/markdown")
                            .setBody("# Restored brief")
                    "/api/host/sites/reauth-site/preview" ->
                        if (siteStatus.get() != 200)
                            MockResponse().setResponseCode(siteStatus.get())
                        else sitePreviewResponse(url = siteRoot, previewImageUrl = siteCoverUrl)
                    "/covers/reauth-doc.png",
                    "/covers/reauth-site.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            val covers = model.inlineImages.covers
            val activeDocReq = MessageCoverRequest("chat-a", link, maxWidth = 640)
            val pausedDocReq = MessageCoverRequest("chat-a", "$link#section", maxWidth = 800)
            val siteReq = MessageCoverRequest("chat-a", siteRoot, maxWidth = 800)

            val activeDoc = watch(covers, activeDocReq)
            val pausedDoc =
                covers
                    .observeCached(pausedDocReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(pausedDocReq))
            val activeSite = watch(covers, siteReq)

            assertNotNull(activeDoc.first { it.status == MessageCoverStatus.Ready }.bitmap)
            assertNotNull(
                covers.observe(pausedDocReq).first { it.status == MessageCoverStatus.Ready }.bitmap,
            )
            assertNotNull(activeSite.first { it.status == MessageCoverStatus.Ready }.bitmap)

            docStatus.set(403)
            siteStatus.set(403)
            model.setActive(visible = true, showCatalog = false)
            model.select(link)
            model.observePreview(link).first { it?.problem == ArtifactProblem.Denied }
            val denied = MessageArtifactCover(MessageCoverStatus.Denied)
            assertEquals(denied, activeDoc.first { it.status == MessageCoverStatus.Denied })
            assertEquals(denied, pausedDoc.first { it.status == MessageCoverStatus.Denied })

            model.select(siteRoot)
            model.observePreview(siteRoot).first { it?.problem == ArtifactProblem.Denied }
            assertEquals(denied, activeSite.first { it.status == MessageCoverStatus.Denied })

            // Restore backend access and open previews again without calling revisit().
            docStatus.set(200)
            siteStatus.set(200)
            model.select(null)
            model.select(link)
            model.observePreview(link).first { it?.content is ArtifactContent.Text }
            val restoredDoc = activeDoc.first { it.status == MessageCoverStatus.Ready }
            assertEquals("brief.md", restoredDoc.filename)
            assertEquals(12_345L, restoredDoc.sizeBytes)
            assertNotNull(restoredDoc.bitmap)
            val restoredPausedDoc =
                covers.observe(pausedDocReq).first { it.status == MessageCoverStatus.Ready }
            assertEquals("brief.md", restoredPausedDoc.filename)
            assertNotNull(restoredPausedDoc.bitmap)

            model.select(null)
            model.select(siteRoot)
            model.observePreview(siteRoot).first { it?.content is ArtifactContent.HostedWeb }
            assertNotNull(activeSite.first { it.status == MessageCoverStatus.Ready }.bitmap)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun catalogPreviewRevocationClearsMatchingChatResultCards() =
        withArtifactCatalogModel { api, model, _ ->
            val pdfRef = "catrevpdf1.pdf"
            val pdfLink = "/artifacts/$pdfRef"
            val audioRef = "catrevaud1.mp3"
            val audioLink = "/artifacts/$audioRef"
            val siteRoot = "https://catrev-site.okou.app/"
            val coverUrl = api.server.url("/covers/catrev-pdf.png").toString()
            val siteCoverUrl = api.server.url("/covers/catrev-site.png").toString()
            val fileUrl = api.server.url("/downloads/catrev.pdf").toString()
            val audioUrl = api.server.url("/downloads/catrev.mp3").toString()
            val coverBytes = pngOf(640, 480, Color.MAGENTA)
            val pdfLookups = AtomicInteger(0)
            val sitePreviewStatus = AtomicInteger(200)
            val audioCatalogStatus = AtomicInteger(200)

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$pdfRef" -> {
                        pdfLookups.incrementAndGet()
                        fileResponse(fileUrl, "art-cat-pdf", "catalog.pdf", 200_000L, coverUrl)
                    }
                    "/api/artifact-references/$audioRef" ->
                        fileResponse(
                            audioUrl,
                            "art-cat-audio",
                            "briefing.mp3",
                            512_000L,
                            contentType = "audio/mpeg",
                        )
                    "/api/artifacts/catalog/art-cat-pdf" -> MockResponse().setResponseCode(403)
                    "/api/artifacts/catalog/art-cat-audio" ->
                        if (audioCatalogStatus.get() != 200) {
                            MockResponse().setResponseCode(audioCatalogStatus.get())
                        } else {
                            """{"id":"art-cat-audio","title":"Briefing Audio","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":null,"file":{"id":"77777777-7777-4777-8777-777777777702","filename":"briefing.mp3","contentType":"audio/mpeg","size":512000,"url":"$audioUrl","previewImageUrl":null}}"""
                                .toJsonResponse()
                        }
                    "/api/artifacts/catalog/art-cat-site" ->
                        websiteDetail("art-cat-site", "Catalog Site", "catrev-site")
                    "/api/host/sites/catrev-site/preview" ->
                        if (sitePreviewStatus.get() != 200)
                            MockResponse().setResponseCode(sitePreviewStatus.get())
                        else sitePreviewResponse(url = siteRoot, previewImageUrl = siteCoverUrl)
                    "/covers/catrev-pdf.png",
                    "/covers/catrev-site.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            val covers = model.inlineImages.covers
            val chatPdfReq = MessageCoverRequest("chat-a", pdfLink, maxWidth = 640)
            val chatAudioReq =
                MessageCoverRequest("chat-a", audioLink, hasPicture = false, maxWidth = 0)
            val chatSiteReq = MessageCoverRequest("chat-a", siteRoot, maxWidth = 800)
            val activePdf = watch(covers, chatPdfReq)
            val activeAudio = watch(covers, chatAudioReq)
            val activeSite = watch(covers, chatSiteReq)
            assertNotNull(activePdf.first { it.status == MessageCoverStatus.Ready }.bitmap)
            assertEquals(
                "briefing.mp3",
                activeAudio.first { it.status == MessageCoverStatus.Missing }.filename,
            )
            assertNotNull(activeSite.first { it.status == MessageCoverStatus.Ready }.bitmap)

            val lookupsBefore = pdfLookups.get()
            model.setActive(visible = true, showCatalog = false)
            model.select("art-cat-pdf")
            model.observePreview("art-cat-pdf").first { it?.problem == ArtifactProblem.Denied }
            val denied = MessageArtifactCover(MessageCoverStatus.Denied)
            assertEquals(denied, activePdf.first { it.status == MessageCoverStatus.Denied })
            val chatBPdf = MessageCoverRequest("chat-b", "$pdfLink#page=2", maxWidth = 800)
            assertEquals(denied, covers.observe(chatBPdf).awaitResult())
            assertEquals(lookupsBefore, pdfLookups.get())

            model.select("art-cat-audio")
            model.observePreview("art-cat-audio").first { it?.content is ArtifactContent.Media }
            audioCatalogStatus.set(403)
            assertNull(model.previewStore.renewMediaAccess("art-cat-audio"))
            assertEquals(denied, activeAudio.first { it.status == MessageCoverStatus.Denied })

            sitePreviewStatus.set(404)
            model.select("art-cat-site")
            model.observePreview("art-cat-site").first { it?.problem == ArtifactProblem.Missing }
            assertEquals(
                MessageArtifactCover(MessageCoverStatus.Unavailable),
                activeSite.first { it.status == MessageCoverStatus.Unavailable },
            )
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstCoverDirectoryDeletionClearsPendingThumbnailAndRevisitsFreshly() =
        checkPendingCover(delete = true)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstCoverCatalogRemovalRevokesPendingThumbnailAndRecoversOnRevisit() =
        checkPendingCover(delete = false)

    private fun checkPendingCover(delete: Boolean) = withArtifactCatalogModel { api, chat, owners ->
        val targetId = "art-first-del-1"
        val targetRef = "firstdel01.pdf"
        val otherRef = "keepdel001.pdf"
        val targetLink = "/artifacts/$targetRef"
        val otherLink = "/artifacts/$otherRef"
        val targetCoverUrl = api.server.url("/covers/first-del.png").toString()
        val otherCoverUrl = api.server.url("/covers/keep-del.png").toString()
        val fileUrl = api.server.url("/downloads/first-del.pdf").toString()
        val coverBytes = pngOf(640, 480, Color.YELLOW)
        val targetStatus = AtomicInteger(200)
        val targetLookups = AtomicInteger(0)
        val thumbGate = RequestGate()
        val catalogSummary =
            """{"id":"$targetId","kind":"file","title":"chart.pdf","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}"""

        api.commandResponse = { req ->
            when (req.requestUrl?.encodedPath) {
                "/api/artifact-references/$targetRef" -> {
                    val attempt = targetLookups.incrementAndGet()
                    val code = targetStatus.get()
                    if (code != 200) MockResponse().setResponseCode(code)
                    else {
                        val filename = if (attempt == 1) "original.pdf" else "chart.pdf"
                        fileResponse(fileUrl, targetId, filename, 245_760L, targetCoverUrl)
                    }
                }
                "/api/artifact-references/$otherRef" ->
                    fileResponse(fileUrl, "art-first-del-keep", "keep.pdf", 128_000L, otherCoverUrl)
                "/covers/first-del.png" -> {
                    thumbGate.blockOnce()
                    pngResponse(coverBytes)
                }
                "/covers/keep-del.png" -> pngResponse(coverBytes)
                "/api/artifacts/catalog" ->
                    """{"artifacts":[$catalogSummary],"nextCursor":null}""".toJsonResponse()
                "/api/artifact-favorites/status" -> """{"favorites":{}}""".toJsonResponse()
                "/api/artifacts/catalog/$targetId" ->
                    if (req.method == "DELETE") """{"deleted":true}""".toJsonResponse()
                    else MockResponse().setResponseCode(404)
                else -> null
            }
        }

        val covers = chat.inlineImages.covers
        val otherReq = MessageCoverRequest("chat-a", otherLink, maxWidth = 640)
        val readyOther = covers.observe(otherReq).first { it.status == MessageCoverStatus.Ready }
        assertEquals("keep.pdf", readyOther.filename)
        assertNotNull(readyOther.bitmap)

        val invalidate: suspend () -> Unit
        if (delete) {
            val directory = chat.directory().also { owners.put("directory", it) }
            directory.setActive(true)
            val catalog = directory.observeCatalog(ArtifactQuery())
            val item = checkNotNull(catalog.first { it.page != null }.page).items.single()
            assertEquals(targetId, item.id)
            invalidate = {
                directory.actions.delete(item) { error("Delete failed") }
                catalog.first { it.page?.items?.isEmpty() == true }
            }
        } else {
            invalidate = {
                chat.setActive(visible = true, showCatalog = false)
                chat.select(targetId)
                chat.observePreview(targetId).first { it?.problem == ArtifactProblem.Missing }
            }
        }
        val cleared =
            MessageArtifactCover(
                if (delete) MessageCoverStatus.Loading else MessageCoverStatus.Unavailable,
            )

        val targetReq = MessageCoverRequest("chat-a", targetLink, maxWidth = 640)
        val paused =
            covers
                .observeCached(targetReq)
                .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(targetReq))
        val activeJob = backgroundScope.launch { covers.observe(targetReq).collect {} }
        whileBlocked(thumbGate) {
            activeJob.cancelAndJoin()
            assertEquals(1, targetLookups.get())
            invalidate()
            if (!delete)
                assertEquals(cleared, paused.first { it.status == MessageCoverStatus.Unavailable })
            assertEquals(cleared, paused.value)
            assertEquals(cleared, covers.get(targetReq))
            if (!delete) assertEquals(cleared, covers.observe(targetReq).awaitResult())
            assertEquals(1, targetLookups.get())

            // A fresh lookup must finish without waiting for the discarded thumbnail.
            targetStatus.set(404)
            chat.inlineImages.revisit("chat-a")
            assertEquals(
                MessageArtifactCover(MessageCoverStatus.Unavailable),
                covers.observe(targetReq).awaitResult(),
            )
            assertEquals(2, targetLookups.get())
        }

        targetStatus.set(200)
        chat.inlineImages.revisit("chat-a")
        val recovered = covers.observe(targetReq).first { it.status == MessageCoverStatus.Ready }
        assertEquals(3, targetLookups.get())
        assertEquals("chart.pdf", recovered.filename)
        assertEquals(245_760L, recovered.sizeBytes)
        assertNotNull(recovered.bitmap)

        val kept = covers.get(otherReq)
        assertEquals(MessageCoverStatus.Ready, kept.status)
        assertEquals("keep.pdf", kept.filename)
        assertNotNull(kept.bitmap)
    }
}
