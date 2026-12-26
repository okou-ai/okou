package ai.okou.android.artifacts

import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.releaseLatches
import ai.okou.android.toJsonResponse
import android.graphics.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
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

    private fun fileRefJson(
        fileUrl: String,
        filename: String,
        contentType: String,
        sizeBytes: Long,
        targetId: String,
        artifactId: String,
        previewImageUrl: String? = null,
    ): String {
        val preview = previewImageUrl?.let { ""","previewImageUrl":"$it"""" }.orEmpty()
        return """{"url":"$fileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$fileUrl","downloadAllowed":true,"filename":"$filename","contentType":"$contentType","sizeBytes":$sizeBytes,"artifactId":"$artifactId"$preview,"target":{"kind":"file","id":"$targetId"}}"""
    }

    @Test
    fun coverWidthBucketQuantizesAndBoundsRenderedCardWidths() {
        assertEquals(256, MessageCoverRequest.coverWidthBucket(0))
        assertEquals(256, MessageCoverRequest.coverWidthBucket(100))
        assertEquals(448, MessageCoverRequest.coverWidthBucket(432))
        assertEquals(704, MessageCoverRequest.coverWidthBucket(656))
        assertEquals(800, MessageCoverRequest.coverWidthBucket(769))
        assertEquals(800, MessageCoverRequest.coverWidthBucket(1140))
        assertEquals(800, MessageCoverRequest.coverWidthBucket(Int.MAX_VALUE))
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
        val covers =
            MessageArtifactCovers(
                api.artifacts,
                backgroundScope,
                onFailure = { ArtifactProblem.Temporary },
            )
        val sized = covers.awaitCover(refWithSize, withPicture = false)
        assertEquals(MessageCoverStatus.Missing, sized.status)
        assertEquals("report.csv", sized.filename)
        assertEquals(245760L, sized.sizeBytes)

        val legacy = covers.awaitCover(refLegacy, withPicture = false)
        assertEquals(MessageCoverStatus.Missing, legacy.status)
        assertEquals("legacy.csv", legacy.filename)
        assertNull(legacy.sizeBytes)

        assertFalse(seen.any { it.startsWith("/api/artifacts/catalog/") })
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
        val covers =
            MessageArtifactCovers(
                api.artifacts,
                backgroundScope,
                onFailure = { ArtifactProblem.Temporary },
            )
        val slide = covers.awaitCover(slideRef, maxHeight = 360)
        assertEquals(MessageCoverStatus.Ready, slide.status)
        assertEquals(1048576L, slide.sizeBytes)
        val slideBitmap = checkNotNull(slide.bitmap)
        assertEquals(480, slideBitmap.width)
        assertEquals(360, slideBitmap.height)

        val doc = covers.awaitCover(docRef, maxHeight = null)
        assertEquals(MessageCoverStatus.Ready, doc.status)
        assertEquals(524288L, doc.sizeBytes)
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
    fun revokingClearsActiveInactiveAndMetadataOnlyCardsAcrossChatsFragmentsAndSizes() =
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
            val recheckPdfHit = AtomicReference<CompletableDeferred<Unit>?>(null)

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$pdfRef" -> {
                        pdfLookups.incrementAndGet()
                        val code = rejectStatus.get()
                        if (code != 0) {
                            recheckPdfHit.get()?.complete(Unit)
                            MockResponse().setResponseCode(code)
                        } else
                            fileRefJson(
                                    fileUrl,
                                    "brief.pdf",
                                    "application/pdf",
                                    245_760L,
                                    "11111111-1111-4111-8111-111111111121",
                                    "art-pdf-revoke",
                                    pdfCoverUrl,
                                )
                                .toJsonResponse()
                    }
                    "/api/artifact-references/$csvRef" -> {
                        csvLookups.incrementAndGet()
                        val code = rejectStatus.get()
                        if (code != 0) MockResponse().setResponseCode(code)
                        else
                            fileRefJson(
                                    fileUrl,
                                    "ledger.csv",
                                    "text/csv",
                                    245_760L,
                                    "11111111-1111-4111-8111-111111111122",
                                    "art-csv-revoke",
                                )
                                .toJsonResponse()
                    }
                    "/api/artifact-references/$otherRef" ->
                        fileRefJson(
                                fileUrl,
                                "unrelated.pdf",
                                "application/pdf",
                                128_000L,
                                "11111111-1111-4111-8111-111111111123",
                                "art-other-keep",
                                otherCoverUrl,
                            )
                            .toJsonResponse()
                    "/covers/revoke-pdf.png",
                    "/covers/keep-pdf.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            for ((httpCode, expectedStatus) in
                listOf(403 to MessageCoverStatus.Denied, 404 to MessageCoverStatus.Unavailable)) {
                rejectStatus.set(0)
                pdfLookups.set(0)
                csvLookups.set(0)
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
                val unrelatedA =
                    MessageCoverRequest("chat-a", "/artifacts/$otherRef", maxWidth = 640)

                val observedPdf =
                    covers
                        .observe(activePdfA)
                        .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(activePdfA))
                val observedDocPdf =
                    covers
                        .observe(docPdf)
                        .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(docPdf))
                val pausedPdf =
                    covers
                        .observeCached(inactivePdfA)
                        .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(inactivePdfA))

                val readyPdf = observedPdf.first { it.status == MessageCoverStatus.Ready }
                assertEquals("brief.pdf", readyPdf.filename)
                assertEquals(245_760L, readyPdf.sizeBytes)
                assertNotNull(readyPdf.bitmap)
                assertNotNull(observedDocPdf.first { it.status == MessageCoverStatus.Ready }.bitmap)

                val readyInactive =
                    covers.observe(inactivePdfA).first { it.status == MessageCoverStatus.Ready }
                assertNotNull(readyInactive.bitmap)
                assertEquals(
                    MessageCoverStatus.Ready,
                    pausedPdf.first { it.status == MessageCoverStatus.Ready }.status,
                )

                val readyCsv =
                    covers.observe(csvA).first { it.status == MessageCoverStatus.Missing }
                assertEquals("ledger.csv", readyCsv.filename)
                assertEquals(245_760L, readyCsv.sizeBytes)

                val readyOther =
                    covers.observe(unrelatedA).first { it.status == MessageCoverStatus.Ready }
                assertNotNull(readyOther.bitmap)

                val pdfBefore = pdfLookups.get()
                val csvBefore = csvLookups.get()
                rejectStatus.set(httpCode)
                images.revoke("/artifacts/$pdfRef")
                images.revoke("/artifacts/$csvRef")
                images.invalidate(setOf(docScope))

                val clearedActive = observedPdf.first {
                    it.status == MessageCoverStatus.Unavailable
                }
                assertNull(clearedActive.bitmap)
                assertNull(clearedActive.filename)
                assertNull(clearedActive.contentType)
                assertNull(clearedActive.sizeBytes)
                assertEquals(
                    MessageCoverStatus.Unavailable,
                    observedDocPdf.first { it.status == MessageCoverStatus.Unavailable }.status,
                )
                testScheduler.advanceUntilIdle()
                assertEquals(pdfBefore, pdfLookups.get())

                val clearedPaused = pausedPdf.first { it.status == MessageCoverStatus.Unavailable }
                assertNull(clearedPaused.bitmap)
                assertNull(clearedPaused.filename)
                assertNull(clearedPaused.sizeBytes)
                assertEquals(MessageCoverStatus.Unavailable, covers.get(csvA).status)
                assertNull(covers.get(csvA).filename)
                assertNull(covers.get(csvA).sizeBytes)

                val pdfRecheck = CompletableDeferred<Unit>()
                recheckPdfHit.set(pdfRecheck)
                images.revisit("chat-a")
                pdfRecheck.await()
                val recheckedPdf = observedPdf.first { it.status == expectedStatus }
                assertNull(recheckedPdf.bitmap)
                assertNull(recheckedPdf.filename)
                assertNull(recheckedPdf.sizeBytes)
                assertTrue(pdfLookups.get() > pdfBefore)
                recheckPdfHit.set(null)

                val recheckedCsv = covers.observe(csvA).first { it.status == expectedStatus }
                assertNull(recheckedCsv.filename)
                assertNull(recheckedCsv.sizeBytes)
                assertTrue(csvLookups.get() > csvBefore)

                val pdfAfterRecheck = pdfLookups.get()
                val csvAfterRecheck = csvLookups.get()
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
                val deniedB = covers.observe(chatBPdf).first { it.status == expectedStatus }
                assertNull(deniedB.bitmap)
                assertNull(deniedB.filename)
                assertNull(deniedB.sizeBytes)
                val deniedCsvB = covers.observe(chatBCsv).first { it.status == expectedStatus }
                assertNull(deniedCsvB.filename)
                assertNull(deniedCsvB.sizeBytes)
                assertEquals(pdfAfterRecheck, pdfLookups.get())
                assertEquals(csvAfterRecheck, csvLookups.get())

                val kept = covers.get(unrelatedA)
                assertEquals(MessageCoverStatus.Ready, kept.status)
                assertEquals("unrelated.pdf", kept.filename)
                assertNotNull(kept.bitmap)
            }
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
            val thumbSent = CompletableDeferred<Unit>()
            val thumbRefCalls = AtomicInteger(0)

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$infoRef" -> {
                        infoGate.blockOnce()
                        fileRefJson(
                                fileUrl,
                                "stale-info.pdf",
                                "application/pdf",
                                245_760L,
                                "22222222-2222-4222-8222-222222222201",
                                "art-delay-info",
                                infoCoverUrl,
                            )
                            .toJsonResponse()
                    }
                    "/api/artifact-references/$thumbRef" ->
                        if (thumbRefCalls.incrementAndGet() == 1) {
                            fileRefJson(
                                    fileUrl,
                                    "stale-thumb.pdf",
                                    "application/pdf",
                                    245_760L,
                                    "22222222-2222-4222-8222-222222222202",
                                    "art-delay-thumb",
                                    thumbCoverUrl,
                                )
                                .toJsonResponse()
                        } else {
                            MockResponse().setResponseCode(404)
                        }
                    "/covers/delay-info.png" -> pngResponse(coverBytes)
                    "/covers/delay-thumb.png" -> {
                        thumbGate.blockOnce()
                        thumbSent.complete(Unit)
                        pngResponse(coverBytes)
                    }
                    else -> null
                }
            }

            val images = InlineArtifactImages(api.artifacts, backgroundScope, ::artifactProblem)
            val covers = images.covers

            val infoReq = MessageCoverRequest("chat-a", "/artifacts/$infoRef", maxWidth = 640)
            val infoState =
                covers
                    .observe(infoReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(infoReq))
            whileBlocked(infoGate) {
                images.revoke("/artifacts/$infoRef", ArtifactProblem.Denied)
                assertEquals(
                    MessageCoverStatus.Denied,
                    infoState.first { it.status == MessageCoverStatus.Denied }.status,
                )
            }
            api.cancelledRequests.receive()
            testScheduler.advanceUntilIdle()
            assertEquals(MessageCoverStatus.Denied, infoState.value.status)
            assertNull(infoState.value.bitmap)
            assertNull(infoState.value.filename)
            assertNull(infoState.value.sizeBytes)
            assertEquals(MessageCoverStatus.Denied, covers.get(infoReq).status)

            val thumbReqA = MessageCoverRequest("chat-a", "/artifacts/$thumbRef", maxWidth = 640)
            val thumbReqB =
                MessageCoverRequest("chat-b", "/artifacts/$thumbRef#page=4", maxWidth = 800)
            val thumbStateA =
                covers
                    .observe(thumbReqA)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(thumbReqA))
            whileBlocked(thumbGate) {
                val missingB =
                    covers.observe(thumbReqB).first { it.status == MessageCoverStatus.Unavailable }
                assertNull(missingB.bitmap)
                assertEquals(
                    MessageCoverStatus.Unavailable,
                    thumbStateA.first { it.status == MessageCoverStatus.Unavailable }.status,
                )
            }
            thumbSent.await()
            testScheduler.advanceUntilIdle()
            assertEquals(MessageCoverStatus.Unavailable, thumbStateA.value.status)
            assertNull(thumbStateA.value.bitmap)
            assertNull(thumbStateA.value.filename)
            assertNull(thumbStateA.value.sizeBytes)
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
        val tempInfoStatus = AtomicInteger(200)

        api.commandResponse = { req ->
            when (req.requestUrl?.encodedPath) {
                "/api/artifact-references/$thumbDenyRef" ->
                    fileRefJson(
                            fileUrl,
                            "thumb-403.pdf",
                            "application/pdf",
                            524_288L,
                            "33333333-3333-4333-8333-333333333301",
                            "art-thumb-403",
                            api.server.url("/covers/thumb-403.png").toString(),
                        )
                        .toJsonResponse()
                "/api/artifact-references/$thumbMissRef" ->
                    fileRefJson(
                            fileUrl,
                            "thumb-404.pdf",
                            "application/pdf",
                            312_000L,
                            "33333333-3333-4333-8333-333333333302",
                            "art-thumb-404",
                            api.server.url("/covers/thumb-404.png").toString(),
                        )
                        .toJsonResponse()
                "/api/artifact-references/$thumbTmpRef" ->
                    fileRefJson(
                            fileUrl,
                            "thumb-500.pdf",
                            "application/pdf",
                            400_000L,
                            "33333333-3333-4333-8333-333333333303",
                            "art-thumb-500",
                            api.server.url("/covers/thumb-500.png").toString(),
                        )
                        .toJsonResponse()
                "/api/artifact-references/$tempInfoRef" ->
                    if (tempInfoStatus.get() != 200)
                        MockResponse().setResponseCode(tempInfoStatus.get())
                    else
                        fileRefJson(
                                fileUrl,
                                "stable.pdf",
                                "application/pdf",
                                600_000L,
                                "33333333-3333-4333-8333-333333333304",
                                "art-temp-info",
                                api.server.url("/covers/stable.png").toString(),
                            )
                            .toJsonResponse()
                "/covers/thumb-403.png" -> MockResponse().setResponseCode(403)
                "/covers/thumb-404.png" -> MockResponse().setResponseCode(404)
                "/covers/thumb-500.png" ->
                    if (thumbTmpStatus.get() == 200) pngResponse(coverBytes)
                    else MockResponse().setResponseCode(thumbTmpStatus.get())
                "/covers/stable.png" -> pngResponse(coverBytes)
                else -> null
            }
        }

        val images = InlineArtifactImages(api.artifacts, backgroundScope, ::artifactProblem)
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

        val tmpReq = MessageCoverRequest("chat-a", "/artifacts/$thumbTmpRef", maxWidth = 640)
        val tmpState =
            covers
                .observe(tmpReq)
                .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(tmpReq))
        val failedThumb = tmpState.first { it.status == MessageCoverStatus.Failed }
        assertEquals("thumb-500.pdf", failedThumb.filename)
        assertEquals(400_000L, failedThumb.sizeBytes)
        assertNull(failedThumb.bitmap)

        thumbTmpStatus.set(200)
        covers.retry(tmpReq)
        val recoveredThumb = tmpState.first { it.status == MessageCoverStatus.Ready }
        assertNotNull(recoveredThumb.bitmap)
        assertEquals("thumb-500.pdf", recoveredThumb.filename)

        val stableReq = MessageCoverRequest("chat-a", "/artifacts/$tempInfoRef", maxWidth = 640)
        val stableState =
            covers
                .observe(stableReq)
                .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(stableReq))
        val firstStable = stableState.first { it.status == MessageCoverStatus.Ready }
        assertNotNull(firstStable.bitmap)

        tempInfoStatus.set(500)
        covers.invalidate(setOf("chat-a"), discard = false)
        testScheduler.advanceUntilIdle()
        assertEquals(MessageCoverStatus.Ready, stableState.value.status)
        assertEquals("stable.pdf", stableState.value.filename)
        assertNotNull(stableState.value.bitmap)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reauthorizationRestoresRevokedCardsAcrossChatsAndKeepsInFlightSizeLookup() =
        withApi { api ->
            val ref = "reauthpdf1.pdf"
            val coverUrl = api.server.url("/covers/reauth.png").toString()
            val fileUrl = api.server.url("/downloads/reauth.pdf").toString()
            val coverBytes = pngOf(800, 600, Color.MAGENTA)
            val denied = AtomicInteger(403)
            val lookups = AtomicInteger(0)
            val beforeLookup = AtomicReference<() -> Unit> {}

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$ref" -> {
                        lookups.incrementAndGet()
                        beforeLookup.get().invoke()
                        val code = denied.get()
                        if (code != 0) MockResponse().setResponseCode(code)
                        else
                            fileRefJson(
                                    fileUrl,
                                    "restored.pdf",
                                    "application/pdf",
                                    900_000L,
                                    "44444444-4444-4444-8444-444444444401",
                                    "art-reauth",
                                    coverUrl,
                                )
                                .toJsonResponse()
                    }
                    "/covers/reauth.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            val images = InlineArtifactImages(api.artifacts, backgroundScope, ::artifactProblem)
            val covers = images.covers
            val chatA = MessageCoverRequest("chat-a", "/artifacts/$ref", maxWidth = 640)
            val chatB = MessageCoverRequest("chat-b", "/artifacts/$ref", maxWidth = 640)
            val chatBWide = chatB.copy(maxWidth = 800)

            val activeA =
                covers
                    .observe(chatA)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(chatA))
            assertEquals(
                MessageCoverStatus.Denied,
                activeA.first { it.status == MessageCoverStatus.Denied }.status,
            )
            val activeB =
                covers.observe(chatB).stateIn(backgroundScope, SharingStarted.Eagerly, null)
            assertEquals(
                MessageCoverStatus.Denied,
                activeB.first { it?.status == MessageCoverStatus.Denied }?.status,
            )
            assertEquals(1, lookups.get())

            denied.set(0)
            val gate = RequestGate()
            beforeLookup.set(gate::blockOnce)
            images.revisit("chat-b")
            whileBlocked(gate) {
                val wide = covers.observe(chatBWide).first { it.status == MessageCoverStatus.Ready }
                assertEquals("restored.pdf", wide.filename)
                assertEquals(900_000L, wide.sizeBytes)
                assertNotNull(wide.bitmap)
            }
            val restoredB = activeB.first { it?.status == MessageCoverStatus.Ready }
            assertEquals("restored.pdf", restoredB?.filename)
            assertNotNull(restoredB?.bitmap)

            val restoredA = activeA.first { it.status == MessageCoverStatus.Ready }
            assertEquals("restored.pdf", restoredA.filename)
            assertEquals(900_000L, restoredA.sizeBytes)
            assertNotNull(restoredA.bitmap)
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
            val activeA =
                covers
                    .observe(reqA)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(reqA))
            assertNotNull(activeA.first { it.status == MessageCoverStatus.Ready }.bitmap)
            val readyB = covers.observe(reqB).first { it.status == MessageCoverStatus.Ready }
            assertNotNull(readyB.bitmap)

            previewDenied.set(403)
            model.setActive(visible = true, showCatalog = false)
            model.select(subpage)
            val preview = model.observePreview(subpage)
            assertEquals(
                ArtifactProblem.Denied,
                preview.first { it?.problem == ArtifactProblem.Denied }?.problem,
            )

            val revokedA = activeA.first { it.status == MessageCoverStatus.Denied }
            assertNull(revokedA.bitmap)
            assertEquals(MessageCoverStatus.Denied, covers.get(reqB).status)
            assertNull(covers.get(reqB).bitmap)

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
                        1 ->
                            fileRefJson(
                                    fileUrl,
                                    "v1.pdf",
                                    "application/pdf",
                                    100_000L,
                                    "55555555-5555-4555-8555-555555555501",
                                    "art-evict-1",
                                    coverUrl,
                                )
                                .toJsonResponse()
                        2 -> {
                            siblingGate.blockOnce()
                            fileRefJson(
                                    fileUrl,
                                    "stale-sibling.pdf",
                                    "application/pdf",
                                    100_000L,
                                    "55555555-5555-4555-8555-555555555501",
                                    "art-evict-1",
                                    coverUrl,
                                )
                                .toJsonResponse()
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
        val stateA =
            covers.observe(reqA).stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(reqA))
        val first = stateA.first { it.status == MessageCoverStatus.Ready }
        assertEquals("v1.pdf", first.filename)
        assertNotNull(first.bitmap)

        val stateB =
            covers.observe(reqB).stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(reqB))
        whileBlocked(siblingGate) { covers.evictArtifacts(setOf("art-evict-1")) }
        api.cancelledRequests.receive()
        val afterEvictA = stateA.first { it.status == MessageCoverStatus.Unavailable }
        val afterEvictB = stateB.first { it.status == MessageCoverStatus.Unavailable }
        assertNull(afterEvictA.bitmap)
        assertNull(afterEvictA.filename)
        assertNull(afterEvictA.sizeBytes)
        assertNull(afterEvictB.bitmap)
        assertNull(afterEvictB.filename)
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
                            fileRefJson(
                                    fileUrl,
                                    "brief.md",
                                    "text/markdown",
                                    12_345L,
                                    "66666666-6666-4666-8666-666666666611",
                                    "art-preview-reauth",
                                    coverUrl,
                                )
                                .toJsonResponse()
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

            val activeDoc =
                covers
                    .observe(activeDocReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(activeDocReq))
            val pausedDoc =
                covers
                    .observeCached(pausedDocReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(pausedDocReq))
            val activeSite =
                covers
                    .observe(siteReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(siteReq))

            assertNotNull(activeDoc.first { it.status == MessageCoverStatus.Ready }.bitmap)
            assertNotNull(
                covers.observe(pausedDocReq).first { it.status == MessageCoverStatus.Ready }.bitmap,
            )
            assertNotNull(activeSite.first { it.status == MessageCoverStatus.Ready }.bitmap)

            docStatus.set(403)
            siteStatus.set(403)
            model.setActive(visible = true, showCatalog = false)
            model.select(link)
            assertEquals(
                ArtifactProblem.Denied,
                model.observePreview(link).first { it?.problem == ArtifactProblem.Denied }?.problem,
            )
            assertEquals(
                MessageCoverStatus.Denied,
                activeDoc.first { it.status == MessageCoverStatus.Denied }.status,
            )
            assertEquals(
                MessageCoverStatus.Denied,
                pausedDoc.first { it.status == MessageCoverStatus.Denied }.status,
            )

            model.select(siteRoot)
            assertEquals(
                ArtifactProblem.Denied,
                model
                    .observePreview(siteRoot)
                    .first { it?.problem == ArtifactProblem.Denied }
                    ?.problem,
            )
            assertEquals(
                MessageCoverStatus.Denied,
                activeSite.first { it.status == MessageCoverStatus.Denied }.status,
            )

            // Restore backend access and open previews again without calling revisit().
            docStatus.set(200)
            siteStatus.set(200)
            model.select(null)
            model.select(link)
            assertNotNull(
                model.observePreview(link).first { it?.content is ArtifactContent.Text }?.content,
            )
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
            assertNotNull(
                model
                    .observePreview(siteRoot)
                    .first { it?.content is ArtifactContent.HostedWeb }
                    ?.content,
            )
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
                        fileRefJson(
                                fileUrl,
                                "catalog.pdf",
                                "application/pdf",
                                200_000L,
                                "77777777-7777-4777-8777-777777777701",
                                "art-cat-pdf",
                                coverUrl,
                            )
                            .toJsonResponse()
                    }
                    "/api/artifact-references/$audioRef" ->
                        fileRefJson(
                                audioUrl,
                                "briefing.mp3",
                                "audio/mpeg",
                                512_000L,
                                "77777777-7777-4777-8777-777777777702",
                                "art-cat-audio",
                            )
                            .toJsonResponse()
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
            val activePdf =
                covers
                    .observe(chatPdfReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(chatPdfReq))
            val activeAudio =
                covers
                    .observe(chatAudioReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(chatAudioReq))
            val activeSite =
                covers
                    .observe(chatSiteReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(chatSiteReq))
            assertNotNull(activePdf.first { it.status == MessageCoverStatus.Ready }.bitmap)
            assertEquals(
                "briefing.mp3",
                activeAudio.first { it.status == MessageCoverStatus.Missing }.filename,
            )
            assertNotNull(activeSite.first { it.status == MessageCoverStatus.Ready }.bitmap)

            val lookupsBefore = pdfLookups.get()
            model.setActive(visible = true, showCatalog = false)
            model.select("art-cat-pdf")
            assertEquals(
                ArtifactProblem.Denied,
                model
                    .observePreview("art-cat-pdf")
                    .first { it?.problem == ArtifactProblem.Denied }
                    ?.problem,
            )
            val deniedPdf = activePdf.first { it.status == MessageCoverStatus.Denied }
            assertNull(deniedPdf.bitmap)
            assertNull(deniedPdf.filename)
            assertNull(deniedPdf.sizeBytes)
            val chatBPdf = MessageCoverRequest("chat-b", "$pdfLink#page=2", maxWidth = 800)
            assertEquals(
                MessageCoverStatus.Denied,
                covers.observe(chatBPdf).first { it.status == MessageCoverStatus.Denied }.status,
            )
            assertEquals(lookupsBefore, pdfLookups.get())

            model.select("art-cat-audio")
            assertNotNull(
                model
                    .observePreview("art-cat-audio")
                    .first { it?.content is ArtifactContent.Media }
                    ?.content,
            )
            audioCatalogStatus.set(403)
            assertNull(model.previewStore.renewMediaAccess("art-cat-audio"))
            val deniedAudio = activeAudio.first { it.status == MessageCoverStatus.Denied }
            assertNull(deniedAudio.filename)
            assertNull(deniedAudio.sizeBytes)

            sitePreviewStatus.set(404)
            model.select("art-cat-site")
            assertEquals(
                ArtifactProblem.Missing,
                model
                    .observePreview("art-cat-site")
                    .first { it?.problem == ArtifactProblem.Missing }
                    ?.problem,
            )
            val unavailableSite = activeSite.first { it.status == MessageCoverStatus.Unavailable }
            assertNull(unavailableSite.bitmap)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstCoverDirectoryDeletionClearsPendingThumbnailAndRevisitsFreshly() =
        withArtifactCatalogModel { api, chat, owners ->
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
            val thumbSent = CompletableDeferred<Unit>()
            val catalogSummary =
                """{"id":"$targetId","kind":"file","title":"chart.pdf","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}"""

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$targetRef" -> {
                        targetLookups.incrementAndGet()
                        val code = targetStatus.get()
                        if (code != 200) MockResponse().setResponseCode(code)
                        else
                            fileRefJson(
                                    fileUrl,
                                    "chart.pdf",
                                    "application/pdf",
                                    245_760L,
                                    "88888888-8888-4888-8888-888888888801",
                                    targetId,
                                    targetCoverUrl,
                                )
                                .toJsonResponse()
                    }
                    "/api/artifact-references/$otherRef" ->
                        fileRefJson(
                                fileUrl,
                                "keep.pdf",
                                "application/pdf",
                                128_000L,
                                "88888888-8888-4888-8888-888888888802",
                                "art-first-del-keep",
                                otherCoverUrl,
                            )
                            .toJsonResponse()
                    "/covers/first-del.png" -> {
                        thumbGate.blockOnce()
                        thumbSent.complete(Unit)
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
            val readyOther =
                covers.observe(otherReq).first { it.status == MessageCoverStatus.Ready }
            assertEquals("keep.pdf", readyOther.filename)
            assertNotNull(readyOther.bitmap)

            val directory =
                ArtifactCatalogModel(
                        api.artifacts,
                        sharedInlineImages = chat.inlineImages,
                        sharedLinkEditors = chat.linkEditors,
                        sharedActions = chat.actions,
                    ) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                    .also { owners.put("directory", it) }
            directory.setActive(true)
            val catalog = directory.observeCatalog(ArtifactQuery())
            val item = checkNotNull(catalog.first { it.page != null }.page).items.single()
            assertEquals(targetId, item.id)

            val targetReq = MessageCoverRequest("chat-a", targetLink, maxWidth = 640)
            val paused =
                covers
                    .observeCached(targetReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(targetReq))
            val activeJob = backgroundScope.launch { covers.observe(targetReq).collect {} }
            whileBlocked(thumbGate) {
                activeJob.cancelAndJoin()
                assertEquals(1, targetLookups.get())
                directory.actions.delete(item) { error("Delete failed") }
                catalog.first { it.page?.items?.isEmpty() == true }
            }
            thumbSent.await()
            testScheduler.advanceUntilIdle()

            assertEquals(MessageCoverStatus.Loading, paused.value.status)
            assertNull(paused.value.bitmap)
            assertNull(paused.value.filename)
            assertNull(paused.value.contentType)
            assertNull(paused.value.sizeBytes)
            assertEquals(MessageCoverStatus.Loading, covers.get(targetReq).status)
            assertNull(covers.get(targetReq).bitmap)
            assertNull(covers.get(targetReq).filename)
            assertNull(covers.get(targetReq).sizeBytes)
            assertEquals(1, targetLookups.get())

            targetStatus.set(404)
            chat.inlineImages.revisit("chat-a")
            val afterRevisit =
                covers.observe(targetReq).first { it.status != MessageCoverStatus.Loading }
            assertEquals(MessageCoverStatus.Unavailable, afterRevisit.status)
            assertEquals(2, targetLookups.get())
            assertNull(afterRevisit.bitmap)
            assertNull(afterRevisit.filename)
            assertNull(afterRevisit.contentType)
            assertNull(afterRevisit.sizeBytes)

            targetStatus.set(200)
            chat.inlineImages.revisit("chat-a")
            val recovered =
                covers.observe(targetReq).first { it.status == MessageCoverStatus.Ready }
            assertEquals(3, targetLookups.get())
            assertEquals("chart.pdf", recovered.filename)
            assertEquals(245_760L, recovered.sizeBytes)
            assertNotNull(recovered.bitmap)

            val kept = covers.get(otherReq)
            assertEquals(MessageCoverStatus.Ready, kept.status)
            assertEquals("keep.pdf", kept.filename)
            assertNotNull(kept.bitmap)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstCoverCatalogRemovalRevokesPendingThumbnailAndRecoversOnRevisit() =
        withArtifactCatalogModel { api, model, _ ->
            val targetId = "art-first-rev-1"
            val targetRef = "firstrev01.pdf"
            val otherRef = "keeprev001.pdf"
            val targetLink = "/artifacts/$targetRef"
            val otherLink = "/artifacts/$otherRef"
            val targetCoverUrl = api.server.url("/covers/first-rev.png").toString()
            val otherCoverUrl = api.server.url("/covers/keep-rev.png").toString()
            val fileUrl = api.server.url("/downloads/first-rev.pdf").toString()
            val coverBytes = pngOf(640, 480, Color.MAGENTA)
            val targetStatus = AtomicInteger(200)
            val targetLookups = AtomicInteger(0)
            val thumbGate = RequestGate()
            val thumbSent = CompletableDeferred<Unit>()

            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifact-references/$targetRef" -> {
                        targetLookups.incrementAndGet()
                        val code = targetStatus.get()
                        if (code != 200) MockResponse().setResponseCode(code)
                        else
                            fileRefJson(
                                    fileUrl,
                                    "chart.pdf",
                                    "application/pdf",
                                    245_760L,
                                    "99999999-9999-4999-8999-999999999901",
                                    targetId,
                                    targetCoverUrl,
                                )
                                .toJsonResponse()
                    }
                    "/api/artifact-references/$otherRef" ->
                        fileRefJson(
                                fileUrl,
                                "keep.pdf",
                                "application/pdf",
                                128_000L,
                                "99999999-9999-4999-8999-999999999902",
                                "art-first-rev-keep",
                                otherCoverUrl,
                            )
                            .toJsonResponse()
                    "/api/artifacts/catalog/$targetId" -> MockResponse().setResponseCode(404)
                    "/covers/first-rev.png" -> {
                        thumbGate.blockOnce()
                        thumbSent.complete(Unit)
                        pngResponse(coverBytes)
                    }
                    "/covers/keep-rev.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            val covers = model.inlineImages.covers
            val otherReq = MessageCoverRequest("chat-a", otherLink, maxWidth = 640)
            val readyOther =
                covers.observe(otherReq).first { it.status == MessageCoverStatus.Ready }
            assertEquals("keep.pdf", readyOther.filename)
            assertNotNull(readyOther.bitmap)

            val targetReq = MessageCoverRequest("chat-a", targetLink, maxWidth = 640)
            val paused =
                covers
                    .observeCached(targetReq)
                    .stateIn(backgroundScope, SharingStarted.Eagerly, covers.get(targetReq))
            val activeJob = backgroundScope.launch { covers.observe(targetReq).collect {} }
            whileBlocked(thumbGate) {
                activeJob.cancelAndJoin()
                assertEquals(1, targetLookups.get())
                model.setActive(visible = true, showCatalog = false)
                model.select(targetId)
                assertEquals(
                    ArtifactProblem.Missing,
                    model
                        .observePreview(targetId)
                        .first { it?.problem == ArtifactProblem.Missing }
                        ?.problem,
                )
                val revokedPaused = paused.first { it.status == MessageCoverStatus.Unavailable }
                assertNull(revokedPaused.bitmap)
                assertNull(revokedPaused.filename)
                assertNull(revokedPaused.contentType)
                assertNull(revokedPaused.sizeBytes)
            }
            thumbSent.await()
            testScheduler.advanceUntilIdle()

            assertEquals(MessageCoverStatus.Unavailable, paused.value.status)
            assertNull(paused.value.bitmap)
            assertNull(paused.value.filename)
            assertNull(paused.value.contentType)
            assertNull(paused.value.sizeBytes)
            assertEquals(MessageCoverStatus.Unavailable, covers.get(targetReq).status)
            assertNull(covers.get(targetReq).bitmap)
            assertNull(covers.get(targetReq).filename)
            assertNull(covers.get(targetReq).sizeBytes)

            val beforeRevisit =
                covers.observe(targetReq).first { it.status == MessageCoverStatus.Unavailable }
            assertNull(beforeRevisit.bitmap)
            assertNull(beforeRevisit.filename)
            assertNull(beforeRevisit.sizeBytes)
            assertEquals(1, targetLookups.get())

            targetStatus.set(404)
            model.inlineImages.revisit("chat-a")
            val afterRevisit =
                covers.observe(targetReq).first { it.status == MessageCoverStatus.Unavailable }
            assertEquals(2, targetLookups.get())
            assertNull(afterRevisit.bitmap)
            assertNull(afterRevisit.filename)
            assertNull(afterRevisit.contentType)
            assertNull(afterRevisit.sizeBytes)

            targetStatus.set(200)
            model.inlineImages.revisit("chat-a")
            val recovered =
                covers.observe(targetReq).first { it.status == MessageCoverStatus.Ready }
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
