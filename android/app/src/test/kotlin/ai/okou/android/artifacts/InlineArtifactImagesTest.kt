package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.TestOkouApplication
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

    @Test
    fun reopeningADocumentRechecksAnImageDeniedInAnotherChat() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = InlineImageFixture(api).apply { readyReferenceDenied = true }
                    fixture.install(earlier = false)
                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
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
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun aRestoredGrantKeepsAnInFlightLookupForAnotherWidth() =
        runTest(timeout = 15.seconds) {
            ChatListApiFixture().use { api ->
                val fixture = InlineImageFixture(api)
                fixture.install(earlier = false)
                val images =
                    InlineArtifactImages(api.service.artifacts, backgroundScope) { throw it }
                val narrow =
                    InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.readyReference}", 80)
                images.revoke(narrow.source)
                val visible =
                    images.observe(narrow).stateIn(backgroundScope, SharingStarted.Eagerly, null)
                visible.first { it?.status == InlineImageStatus.Unavailable }

                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                fixture.beforeReadyReference = {
                    if (started.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
                }
                try {
                    images.revisit(narrow.threadId)
                    started.await()
                    images.observe(narrow.copy(width = 160)).first { it?.bitmap != null }
                    assertEquals(emptySet<String>(), images.unavailableSources(narrow.threadId))
                } finally {
                    release.countDown()
                }
                visible.first { it?.bitmap != null }
                assertEquals(2, fixture.references.size)
                assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
            }
        }

    @Test
    fun aDocumentChangeLeavesAnInFlightChatImageReadAlone() =
        runTest(timeout = 15.seconds) {
            ChatListApiFixture().use { api ->
                val fixture = InlineImageFixture(api)
                fixture.install(earlier = false)
                val images =
                    InlineArtifactImages(api.service.artifacts, backgroundScope) { throw it }
                val document =
                    InlineImageRequest(
                        artifactDocumentImageScope("document"),
                        "/artifacts/${fixture.earlierReference}",
                        80,
                    )
                val documentState =
                    images.observe(document).stateIn(backgroundScope, SharingStarted.Eagerly, null)
                documentState.first { it?.bitmap != null }

                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                fixture.beforeReadyReference = {
                    started.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
                val chat =
                    InlineImageRequest(
                        CHAT_PERSONAL,
                        "/artifacts/${fixture.readyReference}",
                        80,
                    )
                val chatState =
                    images.observe(chat).stateIn(backgroundScope, SharingStarted.Eagerly, null)
                try {
                    started.await()
                    images.invalidate(setOf(document.threadId))
                    testScheduler.runCurrent()
                    documentState.first { it?.bitmap != null }
                } finally {
                    release.countDown()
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
        }

    @Test
    fun metadataPressureKeepsVisibleCoversAndAllowsEvictedDenialsToBeRechecked() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = InlineImageFixture(api)
                    fixture.install(earlier = false)
                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val visible =
                        InlineImageRequest(
                            CHAT_PERSONAL,
                            "/artifacts/${fixture.readyReference}",
                            80,
                        )
                    val denied =
                        InlineImageRequest(
                            CHAT_PERSONAL,
                            "/artifacts/${fixture.deniedReference}",
                            80,
                        )
                    val watched =
                        images
                            .observe(visible)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    watched.first { it?.bitmap != null }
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
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun uploadedChatImageHandsOffToAuthorizedStateWithoutBlankingOrDownloading() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val png =
                        Base64.decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                            Base64.DEFAULT,
                        )
                    val attachment =
                        ChatAttachmentReference(
                            id = "uploaded-img-1",
                            filename = "photo.png",
                            contentType = "image/png",
                            size = png.size.toLong(),
                        )
                    val staged = File(temporary.root, "staged-photo.png").apply { writeBytes(png) }
                    val resolveStarted = CompletableDeferred<Unit>()
                    val releaseResolve = CountDownLatch(1)
                    val resolveCount = AtomicInteger()
                    val downloadCount = AtomicInteger()
                    val denied = AtomicBoolean(false)
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when {
                            url.encodedPath == "/api/web/file-url" &&
                                url.queryParameter("file_id") == attachment.id -> {
                                resolveCount.incrementAndGet()
                                if (resolveStarted.complete(Unit)) {
                                    check(releaseResolve.await(10, TimeUnit.SECONDS))
                                }
                                if (denied.get()) {
                                    MockResponse().setResponseCode(403)
                                } else {
                                    val fileUrl =
                                        api.server.url("/chat-upload/photo.png?X-Amz-Signature=s1")
                                    jsonResponse(
                                        """{"url":"$fileUrl","downloadUrl":"$fileUrl","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                                    )
                                }
                            }
                            url.encodedPath == "/chat-upload/photo.png" -> {
                                downloadCount.incrementAndGet()
                                MockResponse().setResponseCode(500)
                            }
                            else -> previous(request)
                        }
                    }

                    api.service.artifacts.cacheUploadedVisual(attachment, staged)
                    assertTrue(staged.delete())

                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val request =
                        InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
                    // Available synchronously on frame 0 before resolveChatUpload finishes.
                    assertNotNull(images.get(request)?.bitmap)
                    assertNotNull(images.thumbnail(CHAT_PERSONAL, request.source))

                    val emissions = mutableListOf<InlineImageState?>()
                    val collector = backgroundScope.launch {
                        images.observe(request).collect { emissions.add(it) }
                    }
                    val observed =
                        images
                            .observe(request)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    try {
                        testScheduler.runCurrent()
                        resolveStarted.await()
                        assertNotNull(observed.first { it?.bitmap != null })
                        assertTrue(emissions.none { it == null || it.bitmap == null })
                    } finally {
                        releaseResolve.countDown()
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
                    val retryStarted = CompletableDeferred<Unit>()
                    val releaseRetry = CountDownLatch(1)
                    val previousAfter = api.commandResponse
                    api.commandResponse = { req ->
                        val url = checkNotNull(req.requestUrl)
                        if (
                            url.encodedPath == "/api/web/file-url" &&
                                url.queryParameter("file_id") == attachment.id
                        ) {
                            if (retryStarted.complete(Unit)) {
                                check(releaseRetry.await(10, TimeUnit.SECONDS))
                            }
                        }
                        previousAfter(req)
                    }
                    denied.set(false)
                    try {
                        images.invalidate(setOf(CHAT_PERSONAL), discardActive = false)
                        testScheduler.runCurrent()
                        retryStarted.await()
                        assertNull(images.get(request)?.bitmap)
                    } finally {
                        releaseRetry.countDown()
                    }
                    val restored = observed.first { it?.status == InlineImageStatus.Ready }
                    assertNotNull(restored?.bitmap)
                    assertEquals(0, downloadCount.get())
                    collector.cancel()
                }
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun freshSessionRequiresAuthorizationBeforeReadingRetainedUploadedBytes() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val png =
                        Base64.decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                            Base64.DEFAULT,
                        )
                    val attachment =
                        ChatAttachmentReference(
                            id = "uploaded-restart-1",
                            filename = "restart.png",
                            contentType = "image/png",
                            size = png.size.toLong(),
                        )
                    val staged =
                        File(temporary.root, "staged-restart.png").apply { writeBytes(png) }
                    val resolveStarted = CompletableDeferred<Unit>()
                    val releaseResolve = CountDownLatch(1)
                    val downloadCount = AtomicInteger()
                    val denied = AtomicBoolean(true)
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when {
                            url.encodedPath == "/api/web/file-url" &&
                                url.queryParameter("file_id") == attachment.id -> {
                                if (resolveStarted.complete(Unit)) {
                                    check(releaseResolve.await(10, TimeUnit.SECONDS))
                                }
                                if (denied.get()) {
                                    MockResponse().setResponseCode(403)
                                } else {
                                    val fileUrl =
                                        api.server.url(
                                            "/chat-upload/restart.png?X-Amz-Signature=s1",
                                        )
                                    jsonResponse(
                                        """{"url":"$fileUrl","downloadUrl":"$fileUrl","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                                    )
                                }
                            }
                            url.encodedPath == "/chat-upload/restart.png" -> {
                                downloadCount.incrementAndGet()
                                MockResponse().setResponseCode(500)
                            }
                            else -> previous(request)
                        }
                    }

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

                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val request =
                        InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
                    assertNull(images.get(request))
                    assertNull(images.thumbnail(CHAT_PERSONAL, request.source))

                    val emissions = mutableListOf<InlineImageState?>()
                    val collector = backgroundScope.launch {
                        images.observe(request).collect { emissions.add(it) }
                    }
                    val observed =
                        images
                            .observe(request)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    try {
                        testScheduler.runCurrent()
                        resolveStarted.await()
                        assertNull(images.get(request)?.bitmap)
                        assertTrue(emissions.none { it?.bitmap != null })
                    } finally {
                        releaseResolve.countDown()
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
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun hardInvalidationClearsObserveCachedUploadedPreviewsWithoutExistingEntries() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val png =
                        Base64.decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                            Base64.DEFAULT,
                        )
                    val attachment =
                        ChatAttachmentReference(
                            id = "uploaded-denied-1",
                            filename = "pending.png",
                            contentType = "image/png",
                            size = png.size.toLong(),
                        )
                    val staged =
                        File(temporary.root, "staged-pending.png").apply { writeBytes(png) }
                    val resolveStarted = CompletableDeferred<Unit>()
                    val releaseResolve = CountDownLatch(1)
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        if (
                            url.encodedPath == "/api/web/file-url" &&
                                url.queryParameter("file_id") == attachment.id
                        ) {
                            if (resolveStarted.complete(Unit)) {
                                check(releaseResolve.await(10, TimeUnit.SECONDS))
                            }
                            MockResponse().setResponseCode(403)
                        } else {
                            previous(request)
                        }
                    }

                    api.service.artifacts.cacheUploadedVisual(attachment, staged)
                    assertTrue(staged.delete())

                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val request =
                        InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
                    // Pending attachment observes cache only (no slot in entries yet).
                    val cached =
                        images
                            .observeCached(request)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    assertNotNull(cached.first { it?.bitmap != null }?.bitmap)

                    // Workspace denial / evictDeniedCatalogs calls invalidate() with no entries.
                    images.invalidate()
                    testScheduler.runCurrent()
                    assertNull(cached.first { it == null })
                    assertNull(images.get(request))
                    assertNull(images.thumbnail(CHAT_PERSONAL, request.source))

                    // Subsequent active observation must not display local bytes before
                    // authorization.
                    val observed =
                        images
                            .observe(request)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    try {
                        testScheduler.runCurrent()
                        resolveStarted.await()
                        assertNull(images.get(request)?.bitmap)
                    } finally {
                        releaseResolve.countDown()
                    }
                    assertEquals(
                        InlineImageStatus.Unavailable,
                        observed.first { it?.status == InlineImageStatus.Unavailable }?.status,
                    )
                }
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun revokingAuthenticatedFileLinkClearsMatchingSessionUploadedPreview() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val png =
                        Base64.decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                            Base64.DEFAULT,
                        )
                    val attachment =
                        ChatAttachmentReference(
                            id = "uploaded-auth-link-1",
                            filename = "shared.png",
                            contentType = "image/png",
                            size = png.size.toLong(),
                        )
                    val staged = File(temporary.root, "staged-shared.png").apply { writeBytes(png) }
                    api.service.artifacts.cacheUploadedVisual(attachment, staged)
                    assertTrue(staged.delete())

                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val request =
                        InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
                    val cached =
                        images
                            .observeCached(request)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    assertNotNull(cached.first { it?.bitmap != null }?.bitmap)

                    val authenticatedLink =
                        checkNotNull(
                            inlineImageSource(
                                "/api/web/file-url?file_id=${attachment.id}&filename=${attachment.filename}",
                            ),
                        )
                    images.revoke(authenticatedLink)
                    testScheduler.runCurrent()

                    assertNull(cached.first { it == null })
                    assertNull(images.get(request))
                    assertNull(images.thumbnail(CHAT_PERSONAL, request.source))
                }
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun revokingAuthenticatedFileLinkClearsDiskDecodedSessionPreviewAndActiveObserver() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val png =
                        Base64.decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                            Base64.DEFAULT,
                        )
                    val attachment =
                        ChatAttachmentReference(
                            id = "uploaded-disk-preview-revoke-1",
                            filename = "disk-preview.png",
                            contentType = "image/png",
                            size = png.size.toLong(),
                        )
                    val staged =
                        File(temporary.root, "staged-disk-preview.png").apply { writeBytes(png) }
                    val resolveStarted = CompletableDeferred<Unit>()
                    val releaseResolve = CountDownLatch(1)
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        if (
                            url.encodedPath == "/api/web/file-url" &&
                                url.queryParameter("file_id") == attachment.id
                        ) {
                            if (resolveStarted.complete(Unit)) {
                                check(releaseResolve.await(10, TimeUnit.SECONDS))
                            }
                            MockResponse().setResponseCode(403)
                        } else {
                            previous(request)
                        }
                    }

                    api.service.artifacts.cacheUploadedVisual(attachment, staged)
                    assertTrue(staged.delete())
                    val uploadedKey = uploadedAttachmentImageKey(attachment.id)
                    // Simulate memory pressure evicting the warmed upload key before observe()
                    // falls back to readCachedUploadedVisual() from disk.
                    api.service.artifacts.images.removeMemoryPreview(uploadedKey)

                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val request =
                        InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 240)
                    val observed =
                        images
                            .observe(request)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    try {
                        testScheduler.runCurrent()
                        resolveStarted.await()
                        assertNotNull(observed.first { it?.bitmap != null }?.bitmap)
                        assertNotNull(api.service.artifacts.images.cachedBitmap(uploadedKey, 240))

                        val authenticatedLink =
                            checkNotNull(
                                inlineImageSource(
                                    "/api/web/file-url?file_id=${attachment.id}&filename=${attachment.filename}",
                                ),
                            )
                        images.revoke(authenticatedLink)
                        testScheduler.runCurrent()

                        assertNull(observed.first { it != null && it.bitmap == null }?.bitmap)
                        assertNull(images.get(request)?.bitmap)
                        assertNull(images.thumbnail(CHAT_PERSONAL, request.source))
                        assertNull(api.service.artifacts.images.cachedBitmap(uploadedKey, 240))
                    } finally {
                        releaseResolve.countDown()
                    }
                    assertEquals(
                        InlineImageStatus.Unavailable,
                        observed.first { it?.status == InlineImageStatus.Unavailable }?.status,
                    )
                }
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun softCatalogInvalidationKeepsVisibleBitmapWhileRefreshingAndEvictsInactiveNames() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = InlineImageFixture(api)
                    fixture.install(earlier = false)
                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val visible =
                        InlineImageRequest(
                            CHAT_PERSONAL,
                            "/artifacts/${fixture.readyReference}",
                            80,
                        )
                    val inactive =
                        InlineImageRequest(
                            CHAT_PERSONAL,
                            "/artifacts/${fixture.earlierReference}",
                            80,
                        )

                    val inactiveState = images.observe(inactive).first { it?.bitmap != null }
                    assertNotNull(inactiveState?.bitmap)
                    assertEquals(
                        "staging-baseline.png",
                        images.authorizedNames(CHAT_PERSONAL)[inactive.source],
                    )

                    val emissions = mutableListOf<InlineImageState?>()
                    val observed =
                        images
                            .observe(visible)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    val firstReady = observed.first { it?.bitmap != null }
                    assertNotNull(firstReady?.bitmap)
                    val collector = backgroundScope.launch {
                        images.observe(visible).collect { emissions.add(it) }
                    }

                    val refreshStarted = CompletableDeferred<Unit>()
                    val releaseRefresh = CountDownLatch(1)
                    fixture.filename = "updated-name.png"
                    fixture.beforeReadyReference = {
                        if (refreshStarted.complete(Unit)) {
                            check(releaseRefresh.await(10, TimeUnit.SECONDS))
                        }
                    }
                    try {
                        images.invalidate(setOf(CHAT_PERSONAL), discardActive = false)
                        testScheduler.runCurrent()
                        refreshStarted.await()
                        // Inactive slot was removed immediately so Find does not retain stale
                        // names.
                        assertFalse(inactive.source in images.authorizedNames(CHAT_PERSONAL))
                        // Active visible slot stayed non-null throughout re-authorization.
                        assertNotNull(images.get(visible)?.bitmap)
                        assertTrue(emissions.filterNotNull().all { it.bitmap != null })
                    } finally {
                        releaseRefresh.countDown()
                    }

                    val refreshed = observed.first { it?.grant?.filename == "updated-name.png" }
                    assertNotNull(refreshed?.bitmap)
                    assertTrue(emissions.filterNotNull().all { it.bitmap != null })
                    assertEquals(2, fixture.references.count { it == fixture.readyReference })

                    // A confirmed version replacement clears the stale bitmap and loads the new
                    // one.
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
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun artifactImageViewerReusesRetainedUploadedOriginalWithoutDownloading() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val png =
                        Base64.decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                            Base64.DEFAULT,
                        )
                    val attachment =
                        ChatAttachmentReference(
                            id = "viewer-img-1",
                            filename = "fullsize.png",
                            contentType = "image/png",
                            size = png.size.toLong(),
                        )
                    val staged =
                        File(temporary.root, "staged-fullsize.png").apply { writeBytes(png) }
                    val resolveCalls = AtomicInteger()
                    val imageDownloads = AtomicInteger()
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        val url = checkNotNull(request.requestUrl)
                        when {
                            url.encodedPath == "/api/web/file-url" &&
                                url.queryParameter("file_id") == attachment.id -> {
                                resolveCalls.incrementAndGet()
                                val signed =
                                    api.server.url("/uploaded/fullsize.png?X-Amz-Signature=sig1")
                                jsonResponse(
                                    """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                                )
                            }
                            url.encodedPath == "/uploaded/fullsize.png" -> {
                                imageDownloads.incrementAndGet()
                                MockResponse().setResponseCode(500)
                            }
                            else -> previous(request)
                        }
                    }

                    api.service.artifacts.cacheUploadedVisual(attachment, staged)
                    assertTrue(staged.delete())

                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val previewId = attachment.attachmentPreviewId()
                    model.setActive(visible = true, showCatalog = false)
                    model.select(
                        previewId,
                        ArtifactItem(previewId, attachment.filename, ArtifactKind.Image, null),
                    )
                    testScheduler.runCurrent()

                    val preview =
                        model.observePreview(previewId).first {
                            it?.content is ArtifactContent.OriginalImage
                        }
                    val original = preview?.content as ArtifactContent.OriginalImage
                    assertArrayEquals(png, original.source.file.readBytes())
                    assertEquals(1, resolveCalls.get())
                    assertEquals(0, imageDownloads.get())
                }
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun liveArtifactReferenceReplacementDownloadsRevisedImageInsteadOfStaleUploadCache() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val originalPng =
                        Base64.decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                            Base64.DEFAULT,
                        )
                    val revisedPng = originalPng + byteArrayOf(0x00)
                    val originalFileId = "10000000-1000-4000-8000-000000000901"
                    val reference = "10000000100040008000000000000901.png"
                    val attachment =
                        ChatAttachmentReference(
                            id = originalFileId,
                            filename = "edited.png",
                            contentType = "image/png",
                            size = originalPng.size.toLong(),
                        )
                    val staged =
                        File(temporary.root, "staged-edited.png").apply { writeBytes(originalPng) }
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

                    api.service.artifacts.cacheUploadedVisual(attachment, staged)
                    assertTrue(staged.delete())

                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val previewId = "/artifacts/$reference"
                    model.setActive(visible = true, showCatalog = false)
                    model.select(
                        previewId,
                        ArtifactItem(previewId, "edited.png", ArtifactKind.Image, null),
                    )
                    testScheduler.runCurrent()

                    val preview =
                        model.observePreview(previewId).first {
                            it?.content is ArtifactContent.OriginalImage
                        }
                    val original = preview?.content as ArtifactContent.OriginalImage
                    assertArrayEquals(revisedPng, original.source.file.readBytes())
                    assertEquals(1, imageDownloads.get())
                }
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }
}
