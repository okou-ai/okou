package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.jsonResponse
import android.util.Base64
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

    private val onePixelPng =
        Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
            Base64.DEFAULT,
        )

    private class RequestGate {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        fun blockOnce() {
            if (started.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
        }
    }

    private fun withCatalogFixture(
        onSessionFailure: (Exception) -> Unit = { throw it },
        block: suspend TestScope.(ChatListApiFixture, () -> ArtifactCatalogModel) -> Unit,
    ) =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    block(api) {
                        ArtifactCatalogModel(
                                api.service.artifacts,
                                sessionFailure = onSessionFailure,
                            )
                            .also { owners.put("catalog", it) }
                    }
                }
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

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
    fun reopeningADocumentRechecksAnImageDeniedInAnotherChat() =
        withCatalogFixture { api, createCatalog ->
            val fixture = InlineImageFixture(api).apply { readyReferenceDenied = true }
            fixture.install(earlier = false)
            val images = createCatalog().inlineImages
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
        withCatalogFixture { api, createCatalog ->
            val fixture = InlineImageFixture(api)
            fixture.install(earlier = false)
            val images = createCatalog().inlineImages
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
        withCatalogFixture { api, createCatalog ->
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

            val images = createCatalog().inlineImages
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
        withCatalogFixture { api, createCatalog ->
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

            val images = createCatalog().inlineImages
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
        withCatalogFixture { api, createCatalog ->
            val attachment = api.cacheUploadedPng("uploaded-denied-1", "pending.png")
            val gate = RequestGate()
            api.stubUploadResolver(
                attachment.id,
                denied = AtomicBoolean(true),
                beforeResolve = gate::blockOnce,
            )

            val images = createCatalog().inlineImages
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
        withCatalogFixture { api, createCatalog ->
            val attachment = api.cacheUploadedPng("uploaded-auth-link-1", "shared.png")

            val images = createCatalog().inlineImages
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
        withCatalogFixture { api, createCatalog ->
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

            val images = createCatalog().inlineImages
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
        withCatalogFixture { api, createCatalog ->
            val fixture = InlineImageFixture(api)
            fixture.install(earlier = false)
            val images = createCatalog().inlineImages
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
        withCatalogFixture { api, createCatalog ->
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
                    createCatalog(),
                    attachment.attachmentPreviewId(),
                    attachment.filename,
                )
            assertArrayEquals(onePixelPng, bytes)
            assertEquals(1, resolveCalls.get())
            assertEquals(0, imageDownloads.get())
        }

    @Test
    fun liveArtifactReferenceReplacementDownloadsRevisedImageInsteadOfStaleUploadCache() =
        withCatalogFixture { api, createCatalog ->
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

            val bytes = awaitOriginalPreview(createCatalog(), "/artifacts/$reference", "edited.png")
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
        withCatalogFixture(onSessionFailure = failures::add) { api, createCatalog ->
            val fixture = InlineImageFixture(api).also { it.install(earlier = false) }
            val images = createCatalog().inlineImages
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
}
