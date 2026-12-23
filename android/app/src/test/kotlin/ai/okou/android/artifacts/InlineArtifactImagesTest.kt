package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.isAttachmentArchive
import ai.okou.android.chat.normalizeAttachmentFilename
import ai.okou.android.jsonResponse
import ai.okou.android.releaseLatches
import ai.okou.android.testPngBytes
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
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
        assertNull(cached.first { it == null })
        assertNull(images.get(request))
        assertNull(images.thumbnail(CHAT_PERSONAL, request.source))
    }

    private suspend fun TestScope.whileBlocked(gate: RequestGate, block: suspend () -> Unit) {
        releaseLatches(gate.release) {
            testScheduler.runCurrent()
            gate.started.await()
            block()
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
        interceptCommand { request ->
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
    fun aRestoredGrantKeepsAnInFlightLookupForAnotherWidth() =
        withInlineImages { _, fixture, images ->
            val narrow = imageRequest("/artifacts/${fixture.readyReference}")
            images.revoke(narrow.source)
            val visible = observeEagerly(images, narrow)
            visible.awaitUnavailable()

            val gate = RequestGate()
            fixture.beforeReadyReference = gate::blockOnce
            images.revisit(narrow.threadId)
            whileBlocked(gate) {
                images.observe(narrow.copy(width = 160)).awaitBitmap()
                assertEquals(emptySet<String>(), images.unavailableSources(narrow.threadId))
            }
            visible.awaitBitmap()
            assertEquals(2, fixture.references.size)
            assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        }

    @Test
    fun aDocumentChangeLeavesAnInFlightChatImageReadAlone() =
        withInlineImages { _, fixture, images ->
            val document =
                imageRequest(
                    "/artifacts/${fixture.earlierReference}",
                    threadId = artifactDocumentImageScope("document"),
                )
            val documentState = observeEagerly(images, document)
            documentState.awaitBitmap()

            val gate = RequestGate()
            fixture.beforeReadyReference = gate::blockOnce
            val chat = imageRequest("/artifacts/${fixture.readyReference}")
            val chatState = observeEagerly(images, chat)
            whileBlocked(gate) {
                images.invalidate(setOf(document.threadId))
                testScheduler.runCurrent()
                documentState.awaitBitmap()
            }
            chatState.awaitBitmap()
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
            documentState.awaitBitmap()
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
            assertEquals(
                listOf(fixture.readyReference, fixture.deniedReference),
                fixture.references.toList(),
            )

            images.revisit(CHAT_PERSONAL)
            images.observe(denied).awaitUnavailable()
            assertEquals(2, fixture.references.count { it == fixture.deniedReference })
        }

    @Test
    fun uploadedChatImageHandsOffToAuthorizedStateWithoutBlankingOrDownloading() =
        withCatalogFixture { api, model ->
            val attachment = api.cacheUploadedPng("uploaded-img-1", "photo.png")
            val gate = RequestGate()
            val beforeResolve = AtomicReference<() -> Unit>(gate::blockOnce)
            val resolveCount = AtomicInteger()
            val downloadCount = AtomicInteger()
            val denied = AtomicBoolean(false)
            api.stubUploadResolver(
                attachment.id,
                uploadPath = "/chat-upload/photo.png",
                denied = denied,
                resolveCount = resolveCount,
                downloadCount = downloadCount,
                beforeResolve = { beforeResolve.get().invoke() },
            )

            val images = model.inlineImages
            val request = attachment.imageRequest()
            // Available synchronously on frame 0 before resolveChatUpload finishes.
            assertNotNull(images.get(request)?.bitmap)
            assertNotNull(images.thumbnail(CHAT_PERSONAL, request.source))

            val (emissions, collector) = collectEmissions(images, request)
            val observed = observeEagerly(images, request)
            whileBlocked(gate) {
                observed.awaitBitmap()
                assertTrue(emissions.none { it == null || it.bitmap == null })
            }

            assertNotNull(observed.awaitReady().bitmap)
            assertEquals(1, resolveCount.get())
            assertEquals(0, downloadCount.get())
            assertTrue(emissions.none { it == null || it.bitmap == null })

            // Revocation hides the image immediately and blocks local preview on retry.
            denied.set(true)
            images.revisit(CHAT_PERSONAL)
            testScheduler.runCurrent()
            assertNull(observed.awaitUnavailable().bitmap)
            assertNull(images.thumbnail(CHAT_PERSONAL, request.source))

            // Even after invalidation clears denied, a previously revoked upload must wait
            // for fresh server authorization before displaying any cached bytes again.
            val retryGate = RequestGate()
            beforeResolve.set(retryGate::blockOnce)
            denied.set(false)
            images.invalidate(setOf(CHAT_PERSONAL), discardActive = false)
            whileBlocked(retryGate) { assertNull(images.get(request)?.bitmap) }
            assertNotNull(observed.awaitReady().bitmap)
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
            denied.set(false)
            images.revisit(CHAT_PERSONAL)
            testScheduler.runCurrent()
            assertNotNull(observed.awaitReady().bitmap)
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
            val request = attachment.imageRequest()
            // Pending attachment observes cache only (no slot in entries yet).
            val cached = observeCachedEagerly(images, request)
            cached.awaitBitmap()

            // Workspace denial / evictDeniedCatalogs calls invalidate() with no entries.
            images.invalidate()
            testScheduler.runCurrent()
            assertUploadPreviewCleared(images, request, cached)

            // Subsequent active observation must not display local bytes before
            // authorization.
            val observed = observeEagerly(images, request)
            whileBlocked(gate) { assertNull(images.get(request)?.bitmap) }
            assertEquals(InlineImageStatus.Unavailable, observed.awaitUnavailable().status)
        }

    @Test
    fun revokingAuthenticatedFileLinkClearsMatchingSessionUploadedPreview() =
        withCatalogFixture { api, model ->
            val attachment = api.cacheUploadedPng("uploaded-auth-link-1", "shared.png")

            val images = model.inlineImages
            val request = attachment.imageRequest()
            val cached = observeCachedEagerly(images, request)
            cached.awaitBitmap()

            images.revoke(attachment.authenticatedLink())
            testScheduler.runCurrent()
            assertUploadPreviewCleared(images, request, cached)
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
            val request = attachment.imageRequest()
            val observed = observeEagerly(images, request)
            whileBlocked(gate) {
                observed.awaitBitmap()
                assertNotNull(api.service.artifacts.images.cachedBitmap(uploadedKey, 240))

                images.revoke(attachment.authenticatedLink())
                testScheduler.runCurrent()

                assertNull(observed.first { it != null && it.bitmap == null }?.bitmap)
                assertNull(images.get(request)?.bitmap)
                assertNull(images.thumbnail(CHAT_PERSONAL, request.source))
                assertNull(api.service.artifacts.images.cachedBitmap(uploadedKey, 240))
            }
            assertEquals(InlineImageStatus.Unavailable, observed.awaitUnavailable().status)
        }

    @Test
    fun softCatalogInvalidationKeepsVisibleBitmapWhileRefreshingAndEvictsInactiveNames() =
        withCatalogFixture { api, model ->
            val fixture = InlineImageFixture(api)
            fixture.install(earlier = false)
            val images = model.inlineImages
            val visible = imageRequest("/artifacts/${fixture.readyReference}")
            val inactive = imageRequest("/artifacts/${fixture.earlierReference}")

            images.observe(inactive).awaitBitmap()
            assertEquals(
                "staging-baseline.png",
                images.authorizedNames(CHAT_PERSONAL)[inactive.source],
            )

            val observed = observeEagerly(images, visible)
            val firstReady = observed.awaitBitmap()
            val (emissions, collector) = collectEmissions(images, visible)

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
                    it.grant?.version != firstReady.grant?.version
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
            api.interceptCommand { request ->
                when (checkNotNull(request.requestUrl).encodedPath) {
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
                    else -> null
                }
            }

            val bytes = awaitOriginalPreview(model, "/artifacts/$reference", "edited.png")
            assertArrayEquals(revisedPng, bytes)
            assertEquals(1, imageDownloads.get())
        }

    @Test
    fun cachedObservationAndUnchangedRevisitClearNewlyLoaded() =
        withInlineImages { _, fixture, images ->
            val request = imageRequest("/artifacts/${fixture.readyReference}")

            val first = observeEagerly(images, request)
            assertTrue(first.awaitBitmap().newlyLoaded)

            assertFalse(images.observe(request).awaitBitmap().newlyLoaded)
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
                            jsonResponse(
                                    """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update required"},"minimumSupportedVersion":"0.3.0"}""",
                                )
                                .setResponseCode(426)
                        } else null
                    else -> null
                }
            }

            images.revisit(first.threadId)
            testScheduler.runCurrent()
            assertNull(firstState.awaitUnavailable().bitmap)
            assertTrue(first.source in images.unavailableSources(first.threadId))
            assertEquals(401, (failures.single() as ApiFailure.Http).status)

            responseStatus.set(426)
            images.revisit(second.threadId)
            testScheduler.runCurrent()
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
        class ArchiveCase(
            val name: String,
            val mime: String,
            val bytes: ByteArray,
            val format: ArchiveFormat? = null,
            val expected: String? = null,
        )
        val excludedDownloads = AtomicInteger()
        val jarBytes = textZip("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n")
        val cases =
            listOf(
                ArchiveCase(
                    "release.tar.gz",
                    "application/gzip",
                    buildTarGzBytes(listOf("./README.md" to "Hello TarGz".toByteArray())),
                    ArchiveFormat.TarGz,
                    "README.md",
                ),
                ArchiveCase(
                    "bundle.tar",
                    "application/x-tar",
                    buildTarBytes(listOf("docs/info.txt" to "Hello Tar".toByteArray())),
                    ArchiveFormat.Tar,
                    "docs/info.txt",
                ),
                ArchiveCase(
                    "server.log.gz",
                    "application/gzip",
                    gzipBytes("plain log\n".toByteArray()),
                    ArchiveFormat.Gzip,
                    "server.log",
                ),
                ArchiveCase(
                    "lib.jar",
                    "application/java-archive",
                    jarBytes,
                    ArchiveFormat.Zip,
                    "META-INF/MANIFEST.MF",
                ),
                ArchiveCase("app-release.apk", "application/zip", jarBytes),
                ArchiveCase("report.docx", "application/zip", jarBytes),
            )
        val ids = mutableListOf<String>()
        withArtifactFileCatalog(
            setup = {
                cases.forEachIndexed { i, c ->
                    ids +=
                        archiveFile(
                            i + 1,
                            c.name,
                            c.mime,
                            c.bytes,
                            excludedDownloads.takeIf { c.format == null },
                        )
                }
            },
        ) { model ->
            cases.forEachIndexed { i, c ->
                if (c.format != null)
                    model.awaitArchive(ids[i], c.name, c.format, listOf(checkNotNull(c.expected)))
                else model.awaitUnsupported(ids[i], c.name)
            }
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
        // Single TAR header declaring a 200 MiB entry inside a tiny gzip stream triggers the
        // pre-skip bomb classification (>128 MiB ceiling and >100x ratio) without large test RAM.
        val downloads = AtomicInteger()
        var bombId = ""
        withArtifactFileCatalog(
            setup = {
                bombId =
                    archiveFile(
                        4,
                        "bomb.tar.gz",
                        "application/gzip",
                        buildDeclaredBombTarGzBytes(),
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
    fun resolveArtifactPreviewModeUsesDirectTargetKindBeforePreviewLoads() {
        fun attachId(id: String, name: String, mime: String) =
            ChatAttachmentReference(id, name, mime).attachmentPreviewId()
        val id = "10000000-1000-4000-8000-000000000001"
        val std = ArtifactPreviewMode.Standard
        val img = ArtifactPreviewMode.Image
        val vid = ArtifactPreviewMode.Video
        val pres = ArtifactPreviewMode.Presentation
        fun preview(name: String, kind: ArtifactKind) =
            ArtifactPreviewState(id, ArtifactItem(id, name, kind, null))
        for ((expected, target) in
            listOf(
                ArtifactPreviewMode.Pdf to attachId("att-pdf", "spec.pdf", "application/pdf"),
                img to attachId("att-img", "photo.png", "image/png"),
                vid to attachId("att-vid", "clip.mp4", "video/mp4"),
                img to externalMediaPreviewId("https://cdn.example.test/photo.jpg"),
                vid to externalMediaPreviewId("https://cdn.example.test/demo.mp4"),
                std to attachId("att-aud", "note.mp3", "audio/mpeg"),
            )) {
            assertEquals(expected, resolveArtifactPreviewMode(null, std, target))
        }
        assertEquals(pres, resolveArtifactPreviewMode(null, pres, id))
        assertEquals(vid, resolveArtifactPreviewMode(null, vid, null))
        assertEquals(std, resolveArtifactPreviewMode(preview("Notes", ArtifactKind.File), img, id))
        assertEquals(
            pres,
            resolveArtifactPreviewMode(preview("Deck", ArtifactKind.Presentation), std, id),
        )
    }
}
