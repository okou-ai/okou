package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.isAttachmentArchive
import ai.okou.android.chat.localFilePreviewKind
import ai.okou.android.chat.normalizeAttachmentFilename
import ai.okou.android.jsonResponse
import ai.okou.android.testPngBytes
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class InlineArtifactImagesTest {
    @get:Rule val temporary = TemporaryFolder()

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
        block: suspend TestScope.(ChatListApiFixture, ArtifactCatalogModel) -> Unit,
    ) =
        withArtifactCatalog(
            timeout = 15.seconds,
            activate = false,
            onSessionFailure = onSessionFailure,
            block = block,
        )

    private fun withInlineImages(
        block:
            suspend TestScope.(
                ChatListApiFixture,
                InlineImageFixture,
                InlineArtifactImages,
            ) -> Unit,
    ) =
        runTest(timeout = 15.seconds) {
            ChatListApiFixture().use { api ->
                val fixture = InlineImageFixture(api).also { it.install(earlier = false) }
                val images =
                    InlineArtifactImages(api.service.artifacts, backgroundScope) { throw it }
                block(api, fixture, images)
            }
        }

    private fun TestScope.observeEagerly(
        images: InlineArtifactImages,
        request: InlineImageRequest,
    ) = images.observe(request).stateIn(backgroundScope, SharingStarted.Eagerly, null)

    private fun TestScope.observeCachedEagerly(
        images: InlineArtifactImages,
        request: InlineImageRequest,
    ) = images.observeCached(request).stateIn(backgroundScope, SharingStarted.Eagerly, null)

    private suspend fun TestScope.whileBlocked(gate: RequestGate, block: suspend () -> Unit) {
        try {
            testScheduler.runCurrent()
            gate.started.await()
            block()
        } finally {
            gate.release.countDown()
        }
    }

    private suspend fun ChatListApiFixture.cacheUploadedPng(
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

    private suspend fun TestScope.awaitOriginalPreview(
        model: ArtifactCatalogModel,
        previewId: String,
        filename: String,
    ): ByteArray {
        model.setActive(visible = true, showCatalog = false)
        model.select(previewId, ArtifactItem(previewId, filename, ArtifactKind.Image, null))
        testScheduler.runCurrent()
        val preview =
            model.observePreview(previewId).first { it?.content is ArtifactContent.OriginalImage }
        return (preview?.content as ArtifactContent.OriginalImage).source.file.readBytes()
    }

    private fun stagedPngAttachment(
        id: String,
        filename: String,
        bytes: ByteArray = onePixelPng,
    ): Pair<ChatAttachmentReference, File> =
        ChatAttachmentReference(
            id = id,
            filename = filename,
            contentType = "image/png",
            size = bytes.size.toLong(),
        ) to File(temporary.root, "staged-$filename").apply { writeBytes(bytes) }

    private fun ChatListApiFixture.stubUploadResolver(
        attachmentId: String,
        uploadPath: String? = null,
        denied: AtomicBoolean = AtomicBoolean(false),
        resolveCount: AtomicInteger? = null,
        downloadCount: AtomicInteger? = null,
        beforeResolve: () -> Unit = {},
    ) {
        val previous = commandResponse
        commandResponse = { request ->
            val url = checkNotNull(request.requestUrl)
            when {
                url.encodedPath == "/api/web/file-url" &&
                    url.queryParameter("file_id") == attachmentId -> {
                    resolveCount?.incrementAndGet()
                    beforeResolve()
                    if (denied.get()) {
                        MockResponse().setResponseCode(403)
                    } else {
                        val fileUrl = server.url("${checkNotNull(uploadPath)}?X-Amz-Signature=s1")
                        jsonResponse(
                            """{"url":"$fileUrl","downloadUrl":"$fileUrl","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                        )
                    }
                }
                uploadPath != null && url.encodedPath == uploadPath -> {
                    downloadCount?.incrementAndGet()
                    MockResponse().setResponseCode(500)
                }
                else -> previous(request)
            }
        }
    }

    @Test
    fun reopeningADocumentRechecksAnImageDeniedInAnotherChat() = withCatalogFixture { api, model ->
        val fixture = InlineImageFixture(api).apply { readyReferenceDenied = true }
        fixture.install(earlier = false)
        val images = model.inlineImages
        val source = "/artifacts/${fixture.readyReference}"
        val chat = InlineImageRequest(CHAT_PERSONAL, source, 80)
        val document = chat.copy(threadId = artifactDocumentImageScope("document"))

        images.observe(chat).first { it?.status == InlineImageStatus.Unavailable }
        assertEquals(setOf(source), images.unavailableSources(document.threadId))
        images.observe(document).first { it?.status == InlineImageStatus.Unavailable }
        assertEquals(listOf(fixture.readyReference), fixture.references.toList())

        fixture.readyReferenceDenied = false
        images.revisit(document.threadId)
        val resized = document.copy(width = 160)
        val restored = images.observe(resized).first { it?.bitmap != null }
        assertEquals(fixture.filename, restored?.grant?.filename)
        assertEquals(emptySet<String>(), images.unavailableSources(document.threadId))
        assertEquals(emptySet<String>(), images.unavailableSources(chat.threadId))
        assertEquals(2, fixture.references.size)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
    }

    @Test
    fun aRestoredGrantKeepsAnInFlightLookupForAnotherWidth() =
        withInlineImages { _, fixture, images ->
            val narrow =
                InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.readyReference}", 80)
            images.revoke(narrow.source)
            val visible = observeEagerly(images, narrow)
            visible.first { it?.status == InlineImageStatus.Unavailable }

            val gate = RequestGate()
            fixture.beforeReadyReference = gate::blockOnce
            try {
                images.revisit(narrow.threadId)
                gate.started.await()
                images.observe(narrow.copy(width = 160)).first { it?.bitmap != null }
                assertEquals(emptySet<String>(), images.unavailableSources(narrow.threadId))
            } finally {
                gate.release.countDown()
            }
            visible.first { it?.bitmap != null }
            assertEquals(2, fixture.references.size)
            assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        }

    @Test
    fun aDocumentChangeLeavesAnInFlightChatImageReadAlone() =
        withInlineImages { _, fixture, images ->
            val document =
                InlineImageRequest(
                    artifactDocumentImageScope("document"),
                    "/artifacts/${fixture.earlierReference}",
                    80,
                )
            val documentState = observeEagerly(images, document)
            documentState.first { it?.bitmap != null }

            val gate = RequestGate()
            fixture.beforeReadyReference = gate::blockOnce
            val chat = InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.readyReference}", 80)
            val chatState = observeEagerly(images, chat)
            try {
                gate.started.await()
                images.invalidate(setOf(document.threadId))
                testScheduler.runCurrent()
                documentState.first { it?.bitmap != null }
            } finally {
                gate.release.countDown()
            }
            chatState.first { it?.bitmap != null }
            assertEquals(2, fixture.references.count { it == fixture.earlierReference })
            assertEquals(1, fixture.references.count { it == fixture.readyReference })

            fixture.filename = "renamed.png"
            images.revisit(CHAT_PERSONAL)
            chatState.first { it?.grant?.filename == "renamed.png" }
            assertEquals(2, fixture.references.count { it == fixture.earlierReference })

            fixture.filename = "after-reconnect.png"
            val changed = setOf(document.threadId)
            images.invalidate(changed)
            images.revalidate(excluding = changed)
            testScheduler.runCurrent()
            documentState.first { it?.bitmap != null }
            chatState.first { it?.grant?.filename == "after-reconnect.png" }
            assertEquals(3, fixture.references.count { it == fixture.earlierReference })
            assertEquals(3, fixture.references.count { it == fixture.readyReference })
        }

    @Test
    fun metadataPressureKeepsVisibleCoversAndAllowsEvictedDenialsToBeRechecked() =
        withCatalogFixture { api, model ->
            val fixture = InlineImageFixture(api)
            fixture.install(earlier = false)
            val images = model.inlineImages
            val visible =
                InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.readyReference}", 80)
            val denied =
                InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.deniedReference}", 80)
            observeEagerly(images, visible).first { it?.bitmap != null }
            images.observe(denied).first { it?.status == InlineImageStatus.Unavailable }

            // Fill the metadata cache while reusing a single set of image bytes.
            val url = api.server.url("/inline-thumbnail/other.png")
            val other = checkNotNull(inlineImageSource(url.toString()))
            repeat(256) { index ->
                images.observe(InlineImageRequest("thread-$index", other, 80)).first {
                    it?.bitmap != null
                }
            }
            assertNotNull(images.thumbnail(CHAT_PERSONAL, visible.source))
            assertEquals(
                listOf(fixture.readyReference, fixture.deniedReference),
                fixture.references.toList(),
            )

            images.revisit(CHAT_PERSONAL)
            images.observe(denied).first { it?.status == InlineImageStatus.Unavailable }
            assertEquals(2, fixture.references.count { it == fixture.deniedReference })
        }

    @Test
    fun uploadedChatImageHandsOffToAuthorizedStateWithoutBlankingOrDownloading() =
        withCatalogFixture { api, model ->
            val attachment = api.cacheUploadedPng("uploaded-img-1", "photo.png")
            val gate = RequestGate()
            val resolveCount = AtomicInteger()
            val downloadCount = AtomicInteger()
            val denied = AtomicBoolean(false)
            api.stubUploadResolver(
                attachment.id,
                uploadPath = "/chat-upload/photo.png",
                denied = denied,
                resolveCount = resolveCount,
                downloadCount = downloadCount,
                beforeResolve = gate::blockOnce,
            )

            val images = model.inlineImages
            val request = InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
            // Available synchronously on frame 0 before resolveChatUpload finishes.
            assertNotNull(images.get(request)?.bitmap)
            assertNotNull(images.thumbnail(CHAT_PERSONAL, request.source))

            val emissions = mutableListOf<InlineImageState?>()
            val collector = backgroundScope.launch {
                images.observe(request).collect { emissions.add(it) }
            }
            val observed = observeEagerly(images, request)
            whileBlocked(gate) {
                assertNotNull(observed.first { it?.bitmap != null })
                assertTrue(emissions.none { it == null || it.bitmap == null })
            }

            val ready = observed.first { it?.status == InlineImageStatus.Ready }
            assertNotNull(ready?.bitmap)
            assertEquals(1, resolveCount.get())
            assertEquals(0, downloadCount.get())
            assertTrue(emissions.none { it == null || it.bitmap == null })

            // Revocation hides the image immediately and blocks local preview on retry.
            denied.set(true)
            images.revisit(CHAT_PERSONAL)
            testScheduler.runCurrent()
            val revoked = observed.first { it?.status == InlineImageStatus.Unavailable }
            assertNull(revoked?.bitmap)
            assertNull(images.thumbnail(CHAT_PERSONAL, request.source))

            // Even after invalidation clears denied, a previously revoked upload must wait
            // for fresh server authorization before displaying any cached bytes again.
            val retryGate = RequestGate()
            val previousAfter = api.commandResponse
            api.commandResponse = { req ->
                val url = checkNotNull(req.requestUrl)
                if (
                    url.encodedPath == "/api/web/file-url" &&
                        url.queryParameter("file_id") == attachment.id
                ) {
                    retryGate.blockOnce()
                }
                previousAfter(req)
            }
            denied.set(false)
            images.invalidate(setOf(CHAT_PERSONAL), discardActive = false)
            whileBlocked(retryGate) { assertNull(images.get(request)?.bitmap) }
            val restored = observed.first { it?.status == InlineImageStatus.Ready }
            assertNotNull(restored?.bitmap)
            assertEquals(0, downloadCount.get())
            collector.cancel()
        }

    @Test
    fun freshSessionRequiresAuthorizationBeforeReadingRetainedUploadedBytes() =
        withCatalogFixture { api, model ->
            val (attachment, staged) = stagedPngAttachment("uploaded-restart-1", "restart.png")
            val gate = RequestGate()
            val downloadCount = AtomicInteger()
            val denied = AtomicBoolean(true)
            api.stubUploadResolver(
                attachment.id,
                uploadPath = "/chat-upload/restart.png",
                denied = denied,
                downloadCount = downloadCount,
                beforeResolve = gate::blockOnce,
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
            val request = InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
            assertNull(images.get(request))
            assertNull(images.thumbnail(CHAT_PERSONAL, request.source))

            val emissions = mutableListOf<InlineImageState?>()
            val collector = backgroundScope.launch {
                images.observe(request).collect { emissions.add(it) }
            }
            val observed = observeEagerly(images, request)
            whileBlocked(gate) {
                assertNull(images.get(request)?.bitmap)
                assertTrue(emissions.none { it?.bitmap != null })
            }

            val unavailable = observed.first { it?.status == InlineImageStatus.Unavailable }
            assertNull(unavailable?.bitmap)
            assertTrue(emissions.none { it?.bitmap != null })

            // Once the server grants access, persistent disk bytes are still reused without
            // downloading over the network.
            denied.set(false)
            images.revisit(CHAT_PERSONAL)
            testScheduler.runCurrent()
            val ready = observed.first { it?.status == InlineImageStatus.Ready }
            assertNotNull(ready?.bitmap)
            assertEquals(0, downloadCount.get())
            collector.cancel()
        }

    @Test
    fun hardInvalidationClearsObserveCachedUploadedPreviewsWithoutExistingEntries() =
        withCatalogFixture { api, model ->
            val attachment = api.cacheUploadedPng("uploaded-denied-1", "pending.png")
            val gate = RequestGate()
            api.stubUploadResolver(
                attachment.id,
                denied = AtomicBoolean(true),
                beforeResolve = gate::blockOnce,
            )

            val images = model.inlineImages
            val request = InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
            // Pending attachment observes cache only (no slot in entries yet).
            val cached = observeCachedEagerly(images, request)
            assertNotNull(cached.first { it?.bitmap != null }?.bitmap)

            // Workspace denial / evictDeniedCatalogs calls invalidate() with no entries.
            images.invalidate()
            testScheduler.runCurrent()
            assertNull(cached.first { it == null })
            assertNull(images.get(request))
            assertNull(images.thumbnail(CHAT_PERSONAL, request.source))

            // Subsequent active observation must not display local bytes before
            // authorization.
            val observed = observeEagerly(images, request)
            whileBlocked(gate) { assertNull(images.get(request)?.bitmap) }
            assertEquals(
                InlineImageStatus.Unavailable,
                observed.first { it?.status == InlineImageStatus.Unavailable }?.status,
            )
        }

    @Test
    fun revokingAuthenticatedFileLinkClearsMatchingSessionUploadedPreview() =
        withCatalogFixture { api, model ->
            val attachment = api.cacheUploadedPng("uploaded-auth-link-1", "shared.png")

            val images = model.inlineImages
            val request = InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
            val cached = observeCachedEagerly(images, request)
            assertNotNull(cached.first { it?.bitmap != null }?.bitmap)

            images.revoke(attachment.authenticatedLink())
            testScheduler.runCurrent()

            assertNull(cached.first { it == null })
            assertNull(images.get(request))
            assertNull(images.thumbnail(CHAT_PERSONAL, request.source))
        }

    @Test
    fun revokingAuthenticatedFileLinkClearsDiskDecodedSessionPreviewAndActiveObserver() =
        withCatalogFixture { api, model ->
            val attachment =
                api.cacheUploadedPng("uploaded-disk-preview-revoke-1", "disk-preview.png")
            val gate = RequestGate()
            api.stubUploadResolver(
                attachment.id,
                denied = AtomicBoolean(true),
                beforeResolve = gate::blockOnce,
            )

            val uploadedKey = uploadedAttachmentImageKey(attachment.id)
            // Simulate memory pressure evicting the warmed upload key before observe()
            // falls back to readCachedUploadedVisual() from disk.
            api.service.artifacts.images.removeMemoryPreview(uploadedKey)

            val images = model.inlineImages
            val request = InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
            val observed = observeEagerly(images, request)
            whileBlocked(gate) {
                assertNotNull(observed.first { it?.bitmap != null }?.bitmap)
                assertNotNull(api.service.artifacts.images.cachedBitmap(uploadedKey, 240))

                images.revoke(attachment.authenticatedLink())
                testScheduler.runCurrent()

                assertNull(observed.first { it != null && it.bitmap == null }?.bitmap)
                assertNull(images.get(request)?.bitmap)
                assertNull(images.thumbnail(CHAT_PERSONAL, request.source))
                assertNull(api.service.artifacts.images.cachedBitmap(uploadedKey, 240))
            }
            assertEquals(
                InlineImageStatus.Unavailable,
                observed.first { it?.status == InlineImageStatus.Unavailable }?.status,
            )
        }

    @Test
    fun softCatalogInvalidationKeepsVisibleBitmapWhileRefreshingAndEvictsInactiveNames() =
        withCatalogFixture { api, model ->
            val fixture = InlineImageFixture(api)
            fixture.install(earlier = false)
            val images = model.inlineImages
            val visible =
                InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.readyReference}", 80)
            val inactive =
                InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.earlierReference}", 80)

            val inactiveState = images.observe(inactive).first { it?.bitmap != null }
            assertNotNull(inactiveState?.bitmap)
            assertEquals(
                "staging-baseline.png",
                images.authorizedNames(CHAT_PERSONAL)[inactive.source],
            )

            val emissions = mutableListOf<InlineImageState?>()
            val observed = observeEagerly(images, visible)
            val firstReady = observed.first { it?.bitmap != null }
            assertNotNull(firstReady?.bitmap)
            val collector = backgroundScope.launch {
                images.observe(visible).collect { emissions.add(it) }
            }

            val gate = RequestGate()
            fixture.filename = "updated-name.png"
            fixture.beforeReadyReference = gate::blockOnce
            images.invalidate(setOf(CHAT_PERSONAL), discardActive = false)
            whileBlocked(gate) {
                // Inactive slot was removed immediately so Find does not retain stale names.
                assertFalse(inactive.source in images.authorizedNames(CHAT_PERSONAL))
                // Active visible slot stayed non-null throughout re-authorization.
                assertNotNull(images.get(visible)?.bitmap)
                assertTrue(emissions.filterNotNull().all { it.bitmap != null })
            }

            val refreshed = observed.first { it?.grant?.filename == "updated-name.png" }
            assertNotNull(refreshed?.bitmap)
            assertTrue(emissions.filterNotNull().all { it.bitmap != null })
            assertEquals(2, fixture.references.count { it == fixture.readyReference })

            // A confirmed version replacement clears the stale bitmap and loads the new one.
            fixture.beforeReadyReference = {}
            fixture.revisedImage = "revised0001.png"
            images.invalidate(setOf(CHAT_PERSONAL), discardActive = false)
            testScheduler.runCurrent()
            val replaced = observed.first {
                it?.status == InlineImageStatus.Ready &&
                    it.grant?.version != firstReady?.grant?.version
            }
            assertNotNull(replaced?.bitmap)
            assertEquals(3, fixture.references.count { it == fixture.readyReference })
            collector.cancel()
        }

    @Test
    fun artifactImageViewerReusesRetainedUploadedOriginalWithoutDownloading() =
        withCatalogFixture { api, model ->
            val attachment = api.cacheUploadedPng("viewer-img-1", "fullsize.png")
            val resolveCalls = AtomicInteger()
            val imageDownloads = AtomicInteger()
            api.stubUploadResolver(
                attachment.id,
                uploadPath = "/uploaded/fullsize.png",
                resolveCount = resolveCalls,
                downloadCount = imageDownloads,
            )

            val bytes =
                awaitOriginalPreview(
                    model,
                    attachment.attachmentPreviewId(),
                    attachment.filename,
                )
            assertArrayEquals(onePixelPng, bytes)
            assertEquals(1, resolveCalls.get())
            assertEquals(0, imageDownloads.get())
        }

    @Test
    fun liveArtifactReferenceReplacementDownloadsRevisedImageInsteadOfStaleUploadCache() =
        withCatalogFixture { api, model ->
            val revisedPng = onePixelPng + byteArrayOf(0x00)
            val originalFileId = "10000000-1000-4000-8000-000000000901"
            val reference = "10000000100040008000000000000901.png"
            api.cacheUploadedPng(originalFileId, "edited.png")
            val imageDownloads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                when (url.encodedPath) {
                    "/api/artifact-references/$reference" -> {
                        // Live references follow in-place edits to a new object key while
                        // keeping target.id pinned to the original file ID.
                        val revisedUrl =
                            api.server.url("/uploaded/edited-v2.png?X-Amz-Signature=sig2")
                        jsonResponse(
                            """{"url":"$revisedUrl","downloadUrl":"$revisedUrl","filename":"edited.png","contentType":"image/png","expiresAt":"2099-01-01T00:00:00Z","target":{"kind":"file","id":"$originalFileId"}}""",
                        )
                    }
                    "/uploaded/edited-v2.png" -> {
                        imageDownloads.incrementAndGet()
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(revisedPng))
                    }
                    else -> previous(request)
                }
            }

            val bytes = awaitOriginalPreview(model, "/artifacts/$reference", "edited.png")
            assertArrayEquals(revisedPng, bytes)
            assertEquals(1, imageDownloads.get())
        }

    @Test
    fun cachedObservationAndUnchangedRevisitClearNewlyLoaded() =
        withInlineImages { _, fixture, images ->
            val request =
                InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.readyReference}", 80)

            val first = observeEagerly(images, request)
            val initial = first.first { it?.bitmap != null }
            assertTrue(checkNotNull(initial).newlyLoaded)

            val cached = images.observe(request).first { it?.bitmap != null }
            assertFalse(checkNotNull(cached).newlyLoaded)
            assertTrue(checkNotNull(first.value).newlyLoaded)

            fixture.filename = "renamed.png"
            images.revisit(CHAT_PERSONAL)
            val revisited = first.first { it?.grant?.filename == "renamed.png" }
            assertFalse(checkNotNull(revisited).newlyLoaded)
            assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        }

    @Test
    fun inlineImageSessionFailuresRevokeCachedAccessAndReportWorkspaceFailures() {
        val failures = mutableListOf<Exception>()
        withCatalogFixture(onSessionFailure = failures::add) { api, model ->
            val fixture = InlineImageFixture(api).also { it.install(earlier = false) }
            val images = model.inlineImages
            val first =
                InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.readyReference}", 80)
            val second =
                InlineImageRequest(
                    artifactDocumentImageScope("document"),
                    "/artifacts/${fixture.earlierReference}",
                    80,
                )
            val firstState = observeEagerly(images, first)
            val secondState = observeEagerly(images, second)
            assertNotNull(firstState.first { it?.bitmap != null }?.bitmap)
            assertNotNull(secondState.first { it?.bitmap != null }?.bitmap)

            val responseStatus = AtomicInteger(401)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                val path = checkNotNull(request.requestUrl).encodedPath
                when (path) {
                    "/api/artifact-references/${fixture.readyReference}" ->
                        if (responseStatus.get() == 401) MockResponse().setResponseCode(401)
                        else previous(request)
                    "/api/artifact-references/${fixture.earlierReference}" ->
                        if (responseStatus.get() == 426) {
                            jsonResponse(
                                    """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update required"},"minimumSupportedVersion":"0.3.0"}""",
                                )
                                .setResponseCode(426)
                        } else previous(request)
                    else -> previous(request)
                }
            }

            images.revisit(first.threadId)
            testScheduler.runCurrent()
            val revoked401 = firstState.first { it?.status == InlineImageStatus.Unavailable }
            assertNull(revoked401?.bitmap)
            assertTrue(first.source in images.unavailableSources(first.threadId))
            assertEquals(401, (failures.single() as ApiFailure.Http).status)

            responseStatus.set(426)
            images.revisit(second.threadId)
            testScheduler.runCurrent()
            val revoked426 = secondState.first { it?.status == InlineImageStatus.Unavailable }
            assertNull(revoked426?.bitmap)
            assertTrue(second.source in images.unavailableSources(second.threadId))
            assertEquals(2, failures.size)
            val updateFailure = failures.last() as ApiFailure.UpdateRequired
            assertEquals("0.3.0", updateFailure.requirement.minimumSupportedVersion)
        }
    }

    private fun tarHeader(name: String, size: Long): ByteArray {
        val header = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        nameBytes.copyInto(header, 0, 0, minOf(nameBytes.size, 100))
        "0000644\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 100)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 108)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 116)
        (size.toString(8).padStart(11, '0') + "\u0000")
            .toByteArray(Charsets.US_ASCII)
            .copyInto(header, 124)
        "00000000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 136)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = '0'.code.toByte()
        "ustar\u000000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
        var sum = 0L
        for (b in header) sum += (b.toInt() and 0xFF).toLong()
        (sum.toString(8).padStart(6, '0') + "\u0000 ")
            .toByteArray(Charsets.US_ASCII)
            .copyInto(header, 148)
        return header
    }

    private fun buildTarBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, payload) in entries) {
            out.write(tarHeader(name, payload.size.toLong()))
            if (payload.isNotEmpty()) {
                out.write(payload)
                val rem = payload.size % 512
                if (rem != 0) out.write(ByteArray(512 - rem))
            }
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun buildZipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun ByteArray.gzip(): ByteArray =
        ByteArrayOutputStream()
            .also { GZIPOutputStream(it).use { gz -> gz.write(this) } }
            .toByteArray()

    private class ArchiveRoutes {
        private val handlers = LinkedHashMap<String, ChatListApiFixture.() -> MockResponse>()

        fun file(
            id: String,
            fileId: String,
            filename: String,
            contentType: String,
            ref: String,
            bytes: ByteArray,
            downloads: AtomicInteger? = null,
        ) {
            handlers["/api/artifacts/catalog/$id"] = {
                jsonResponse(
                    """{"id":"$id","title":"$filename","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"$fileId","filename":"$filename","contentType":"$contentType","size":${bytes.size},"url":"/artifacts/$ref","previewImageUrl":null}}""",
                )
            }
            handlers["/api/artifact-references/$ref"] = {
                val url = server.url("/bytes/$filename")
                jsonResponse(
                    """{"artifactId":"$id","url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","downloadAllowed":true,"filename":"$filename","contentType":"$contentType","target":{"kind":"file","id":"$fileId"}}""",
                )
            }
            handlers["/bytes/$filename"] = {
                downloads?.incrementAndGet()
                MockResponse().setBody(Buffer().write(bytes))
            }
        }

        fun respond(api: ChatListApiFixture, path: String?): MockResponse? =
            handlers[path]?.invoke(api)
    }

    private fun withArchiveCatalog(
        routes: ArchiveRoutes.() -> Unit,
        block: suspend TestScope.(ArtifactCatalogModel) -> Unit,
    ) {
        val archiveRoutes = ArchiveRoutes().apply(routes)
        withArtifactCatalogFixture(
            configure = { api, _ ->
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    archiveRoutes.respond(api, request.requestUrl?.encodedPath) ?: previous(request)
                }
            },
            block = { _, _, model -> block(model) },
        )
    }

    private suspend fun ArtifactCatalogModel.awaitArchive(
        id: String,
        title: String,
        expectedFormat: ArchiveFormat,
        expectedPaths: List<String>,
    ) {
        select(id, ArtifactItem(id, title, ArtifactKind.File, null))
        val state = checkNotNull(observePreview(id).first { it?.content is ArtifactContent.Zip })
        val index = (state.content as ArtifactContent.Zip).index
        assertEquals(expectedFormat, index.format)
        assertEquals(expectedPaths, index.entries.map { it.normalizedPath })
    }

    private suspend fun ArtifactCatalogModel.awaitUnsupported(id: String, title: String) {
        select(id, ArtifactItem(id, title, ArtifactKind.File, null))
        val state =
            checkNotNull(observePreview(id).first { it?.content == ArtifactContent.Unsupported })
        assertEquals(ArtifactKind.File, state.item?.kind)
        assertFalse(state.isZip)
    }

    @Test
    fun loadsRemoteTarGzPlainTarStandaloneGzAndJarWhileExcludingApkAndDocx() {
        val tarGzId = "20000000-1000-4000-8000-000000000001"
        val tarId = "20000000-1000-4000-8000-000000000002"
        val plainGzId = "20000000-1000-4000-8000-000000000003"
        val jarId = "20000000-1000-4000-8000-000000000005"
        val apkId = "20000000-1000-4000-8000-000000000006"
        val docxId = "20000000-1000-4000-8000-000000000007"
        val excludedDownloads = AtomicInteger()
        val tarGzBytes = buildTarBytes(listOf("./README.md" to "Hello TarGz".toByteArray())).gzip()
        val tarBytes = buildTarBytes(listOf("docs/info.txt" to "Hello Tar".toByteArray()))
        val plainGzBytes = "plain log\n".toByteArray().gzip()
        val jarBytes =
            buildZipBytes(listOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".toByteArray()))

        withArchiveCatalog(
            routes = {
                file(
                    tarGzId,
                    "file-tgz-1",
                    "release.tar.gz",
                    "application/gzip",
                    "tgz0000001.gz",
                    tarGzBytes,
                )
                file(
                    tarId,
                    "file-tar-1",
                    "bundle.tar",
                    "application/x-tar",
                    "tar0000001.tar",
                    tarBytes,
                )
                file(
                    plainGzId,
                    "file-gz-1",
                    "server.log.gz",
                    "application/gzip",
                    "loggz00001.gz",
                    plainGzBytes,
                )
                file(
                    jarId,
                    "file-jar-1",
                    "lib.jar",
                    "application/java-archive",
                    "lib0000001.jar",
                    jarBytes,
                )
                file(
                    apkId,
                    "file-apk-1",
                    "app-release.apk",
                    "application/zip",
                    "apk0000001.apk",
                    jarBytes,
                    excludedDownloads,
                )
                file(
                    docxId,
                    "file-docx-1",
                    "report.docx",
                    "application/zip",
                    "docx000001.docx",
                    jarBytes,
                    excludedDownloads,
                )
            },
        ) { model ->
            model.awaitArchive(tarGzId, "release.tar.gz", ArchiveFormat.TarGz, listOf("README.md"))
            model.awaitArchive(tarId, "bundle.tar", ArchiveFormat.Tar, listOf("docs/info.txt"))
            model.awaitArchive(plainGzId, "server.log.gz", ArchiveFormat.Gzip, listOf("server.log"))
            model.awaitArchive(jarId, "lib.jar", ArchiveFormat.Zip, listOf("META-INF/MANIFEST.MF"))
            model.awaitUnsupported(apkId, "app-release.apk")
            model.awaitUnsupported(docxId, "report.docx")
            assertEquals(0, excludedDownloads.get())
        }
    }

    @Test
    fun preservesArchiveDraftFilenamesAndClassifiesLocalArchivePreviews() {
        listOf(
                "bundle.tgz" to "application/gzip",
                "bundle.tar.gz" to "application/gzip",
                "bundle.tar.gz" to "application/x-compressed-tar",
                "backup.tar" to "application/x-tar",
                "app.log.gz" to "application/gzip",
                "lib.jar" to "application/zip",
                "pkg.whl" to "application/zip",
                "comic.cbz" to "application/zip",
            )
            .forEach { (name, mime) -> assertEquals(name, normalizeAttachmentFilename(name, mime)) }

        assertTrue(isAttachmentArchive("application/gzip", "bundle.tar.gz"))
        assertFalse(isAttachmentArchive("application/zip", "app.apk"))
        assertEquals(
            LocalFilePreviewKind.Zip,
            localFilePreviewKind("application/gzip", "bundle.tar.gz"),
        )
        assertNull(localFilePreviewKind("application/octet-stream", ".tar.gz"))
        assertEquals(ArtifactKind.Zip, fileArtifactKind("application/gzip", "bundle.tar.gz"))
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", ".tar.gz"))
    }

    @Test
    fun marksDeclaredGzipBombTarArchiveAsUnsafeAndEvictsCachedFile() {
        val bombId = "20000000-1000-4000-8000-000000000004"
        // Single TAR header declaring a 200 MiB entry inside a tiny gzip stream triggers the
        // pre-skip bomb classification (>128 MiB ceiling and >100x ratio) without large test RAM.
        val bombTarGz = tarHeader("bomb.bin", 200L * 1024 * 1024).gzip()
        val downloads = AtomicInteger()

        withArchiveCatalog(
            routes = {
                file(
                    bombId,
                    "file-bomb-1",
                    "bomb.tar.gz",
                    "application/gzip",
                    "bomb000001.gz",
                    bombTarGz,
                    downloads,
                )
            },
        ) { model ->
            model.select(bombId, ArtifactItem(bombId, "bomb.tar.gz", ArtifactKind.File, null))
            val preview =
                model.observePreview(bombId).first { it?.content == ArtifactContent.ZipUnsafe }
            assertEquals(ArtifactKind.Zip, checkNotNull(preview).item?.kind)
            assertEquals(1, downloads.get())
        }
    }

    @Test
    fun previewTargetParsesChatAttachmentsExternalMediaMessageLinksAndArtifacts() {
        fun check(
            id: String,
            kind: ArtifactKind?,
            video: Boolean,
            visual: Boolean? = null,
            expect: (PreviewTarget) -> Unit = {},
        ) {
            val t = parsePreviewTarget(id)
            expect(t)
            assertEquals(kind, t.directKind)
            assertEquals(video, t.isVideo)
            if (visual != null) assertEquals(visual, t.isVisualChatAttachment)
        }

        val imgRef = ChatAttachmentReference("att/1", "team photo (final).png", "image/png")
        val imgId = imgRef.attachmentPreviewId()
        check(imgId, ArtifactKind.Image, video = false, visual = true) {
            assertEquals(imgRef, (it as PreviewTarget.ChatAttachment).attachment)
            assertEquals(imgId, it.inlineRevokeSource)
        }
        val vidId = ChatAttachmentReference("att-2", "clip.mp4", "video/mp4").attachmentPreviewId()
        check(vidId, ArtifactKind.Video, video = true, visual = true)
        val pdfId =
            ChatAttachmentReference("att-3", "spec.pdf", "application/pdf").attachmentPreviewId()
        check(pdfId, ArtifactKind.Pdf, video = false, visual = false)

        val photoId = externalMediaPreviewId("https://cdn.example.test/photo.jpg")
        check(photoId, ArtifactKind.Image, video = false) {
            assertTrue(it is PreviewTarget.ExternalMedia)
            assertEquals(photoId, it.inlineRevokeSource)
        }
        val clipId = externalMediaPreviewId("https://cdn.example.test/demo.mp4".toHttpUrl())
        check(clipId, ArtifactKind.Video, video = true) {
            assertTrue(it is PreviewTarget.ExternalMedia)
        }

        val link = "https://a.okou.io/abc1234567.png"
        check(link, null, video = false) {
            assertTrue(it is PreviewTarget.MessageLink)
            assertEquals(externalMediaPreviewId(link), it.inlineRevokeSource)
        }
        check("https://a.okou.io/abc1234567.mp4", null, video = true) {
            assertTrue(it is PreviewTarget.MessageLink)
        }

        val artifactId = "10000000-1000-4000-8000-000000000001"
        check(artifactId, null, video = false) {
            assertEquals(PreviewTarget.Artifact(artifactId), it)
            assertNull(it.inlineRevokeSource)
        }
    }

    @Test
    fun copyLocalFileToOutputHandlesSuccessSecurityAndProviderExceptions() = runBlocking {
        val payload = byteArrayOf(7, 8, 9)
        val existing = temporary.newFile("export.bin").apply { writeBytes(payload) }
        val output = ByteArrayOutputStream()
        assertEquals(ArtifactSaveResult.Saved, copyLocalFileToOutput(existing) { output })
        assertTrue(payload.contentEquals(output.toByteArray()))
        assertEquals(
            ArtifactSaveResult.Denied,
            copyLocalFileToOutput(existing) { throw SecurityException("denied") },
        )
        assertEquals(
            ArtifactSaveResult.Failed,
            copyLocalFileToOutput(existing) { throw IllegalArgumentException("broken provider") },
        )
        assertEquals(ArtifactSaveResult.Failed, copyLocalFileToOutput(existing) { null })
    }

    @Test
    fun resolveArtifactPreviewModeUsesDirectTargetKindBeforePreviewLoads() {
        fun attachId(id: String, name: String, mime: String) =
            ChatAttachmentReference(id, name, mime).attachmentPreviewId()
        val id = "10000000-1000-4000-8000-000000000001"
        val std = ArtifactPreviewMode.Standard
        val img = ArtifactPreviewMode.Image
        val vid = ArtifactPreviewMode.Video
        val pres = ArtifactPreviewMode.Presentation
        fun check(
            expected: ArtifactPreviewMode,
            preview: ArtifactPreviewState?,
            fallback: ArtifactPreviewMode,
            selectedId: String? = preview?.id,
        ) = assertEquals(expected, resolveArtifactPreviewMode(preview, fallback, selectedId))

        check(
            ArtifactPreviewMode.Pdf,
            null,
            std,
            attachId("att-pdf", "spec.pdf", "application/pdf"),
        )
        check(img, null, std, attachId("att-img", "photo.png", "image/png"))
        check(vid, null, std, attachId("att-vid", "clip.mp4", "video/mp4"))
        check(img, null, std, externalMediaPreviewId("https://cdn.example.test/photo.jpg"))
        check(vid, null, std, externalMediaPreviewId("https://cdn.example.test/demo.mp4"))
        check(std, null, std, attachId("att-aud", "note.mp3", "audio/mpeg"))
        check(pres, null, pres, id)
        check(vid, null, vid)
        check(
            std,
            ArtifactPreviewState(id, ArtifactItem(id, "Notes", ArtifactKind.File, null)),
            img,
        )
        check(
            pres,
            ArtifactPreviewState(id, ArtifactItem(id, "Deck", ArtifactKind.Presentation, null)),
            std,
        )
    }
}
