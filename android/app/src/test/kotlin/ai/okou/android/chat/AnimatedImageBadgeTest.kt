package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.state.ArtifactImageViewerState
import android.graphics.Bitmap
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import coil3.*
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.*
import coil3.svg.SvgDecoder
import coil3.video.VideoFrameDecoder
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.File
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

internal fun testAnimatedGifBytes(): ByteArray =
    Base64.decode(
        "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7",
        Base64.DEFAULT,
    )

@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AnimatedImageBadgeTest : ActivityFileFixture() {
    @Composable
    private fun Attachment(
        file: ChatAttachmentReference,
        images: InlineArtifactImages?,
        local: File? = null,
    ) =
        ChatAttachmentImage(
            file,
            images?.let { WorkspaceAttachmentVisualSource(it, CHAT_PERSONAL) },
            local,
            Modifier.size(180.dp),
        )

    private fun b64(value: String): ByteArray = Base64.decode(value, Base64.DEFAULT)

    private val animatedGif = testAnimatedGifBytes()
    private val staticGif = b64("R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAOw==")
    private val animatedWebP =
        b64(
            "UklGRsAAAABXRUJQVlA4WAoAAAACAAAAAQAAAQAAQU5JTQYAAAD/////AABBTk1GSAAAAAAAAAAAAAEAAAEAAGQAAAJWUDggMAAAANABAJ0BKgIAAgACADQloAJ0ugH4AAOwAP7w6Pf/ILlhdcjX/yA/5Af8gP/48gAAAEFOTUZEAAAAAAAAAAAAAQAAAQAAZAAAAFZQOCAsAAAAlAEAnQEqAgACAAAANCWgAnS6AAOYAP75k2//kB//kB//kB//ID/iF3sgMAA=",
        )

    private class InlineSpecimen(
        id: Int,
        val reference: String,
        val alt: String,
        val filename: String,
        val bytes: ByteArray,
    ) {
        val contentType = if (filename.endsWith(".webp")) "image/webp" else "image/gif"
        val fileId = "20000000-1000-4000-8000-${id.toString().padStart(12, '0')}"
    }

    @Test
    fun applicationLoaderDecodesAnimatedOriginalsAfterStaticPreviews() = runBlocking {
        val context = compose.activity
        val app = context.application as TestOkouApplication
        val loader = context.imageLoader
        val probes = AtomicInteger()
        app.onAnimatedImageSourceProbe = { probes.incrementAndGet() }
        try {
            for ((format, bytes) in listOf("gif" to animatedGif, "webp" to animatedWebP)) {
                probes.set(0)
                val file = temporary.newFile("animation.$format").apply { writeBytes(bytes) }
                val request = ImageRequest.Builder(context).data(file).build()
                val preview = loader.execute(request)
                val diagnostic = "Expected a static $format preview, got $preview"
                assertTrue(diagnostic, preview is SuccessResult && preview.image is BitmapImage)
                assertEquals(0, probes.get())

                val unclassified = loader.execute(request.newBuilder().allowAnimatedImage().build())
                assertTrue(
                    "Expected an unclassified playable $format original, got $unclassified",
                    unclassified is SuccessResult &&
                        (unclassified.image as? DrawableImage)?.drawable is Animatable,
                )
                assertEquals(1, probes.get())

                val verified = checkNotNull(verifyAnimatedImage(file))
                val original =
                    loader.execute(request.newBuilder().allowAnimatedImage(verified).build())
                assertTrue(
                    "Expected a verified playable $format original, got $original",
                    original is SuccessResult &&
                        (original.image as? DrawableImage)?.drawable is Animatable,
                )
                assertEquals(1, probes.get())
                val unclassifiedDrawable =
                    ((unclassified as SuccessResult).image as DrawableImage).drawable
                val verifiedDrawable = ((original as SuccessResult).image as DrawableImage).drawable
                assertEquals(
                    (unclassifiedDrawable as? AnimatedImageDrawable)?.repeatCount,
                    (verifiedDrawable as? AnimatedImageDrawable)?.repeatCount,
                )
            }
        } finally {
            app.onAnimatedImageSourceProbe = null
        }
    }

    @Test
    fun applicationLoaderReprobesStaleOrMismatchedSourcesAndPreservesStaticSvgVideoRouting() =
        runBlocking {
            val context = compose.activity
            val app = context.application as TestOkouApplication
            val loader = context.imageLoader
            val probes = AtomicInteger()
            app.onAnimatedImageSourceProbe = { probes.incrementAndGet() }
            try {
                val gifFile = temporary.newFile("source.gif").apply { writeBytes(animatedGif) }
                val pngFile = temporary.newFile("still.png").apply { writeBytes(testPngBytes()) }
                val svgBytes =
                    """<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><rect/></svg>"""
                        .toByteArray()
                val svgFile = temporary.newFile("icon.svg").apply { writeBytes(svgBytes) }
                val videoFile =
                    temporary.newFile("clip.mp4").apply {
                        writeBytes(
                            byteArrayOf(
                                0,
                                0,
                                0,
                                20,
                                'f'.code.toByte(),
                                't'.code.toByte(),
                                'y'.code.toByte(),
                                'p'.code.toByte(),
                            ),
                        )
                    }
                val verifiedGif = checkNotNull(verifyAnimatedImage(gifFile))
                val verifiedRequest =
                    ImageRequest.Builder(context)
                        .data(gifFile)
                        .allowAnimatedImage(verifiedGif)
                        .build()

                val pngResult = loader.execute(verifiedRequest.newBuilder().data(pngFile).build())
                assertTrue(
                    "Expected static PNG decode, got $pngResult",
                    pngResult is SuccessResult && pngResult.image is BitmapImage,
                )
                assertEquals(1, probes.get())

                val svgResult = loader.execute(verifiedRequest.newBuilder().data(svgFile).build())
                assertTrue(
                    "Expected SVG decode without animatable interception, got $svgResult",
                    svgResult is SuccessResult &&
                        (svgResult.image as? DrawableImage)?.drawable !is Animatable,
                )
                assertEquals(2, probes.get())

                val svgFetch =
                    SourceFetchResult(
                        source = ImageSource(svgFile.toOkioPath(), FileSystem.SYSTEM),
                        mimeType = "image/svg+xml",
                        dataSource = DataSource.DISK,
                    )
                val svgOptions = Options(context = context, extras = verifiedRequest.extras)
                val svgDecoder =
                    checkNotNull(loader.components.newDecoder(svgFetch, svgOptions, loader)).first
                assertTrue(svgDecoder is SvgDecoder)
                assertEquals(3, probes.get())

                val videoFetch =
                    SourceFetchResult(
                        source = ImageSource(videoFile.toOkioPath(), FileSystem.SYSTEM),
                        mimeType = "video/mp4",
                        dataSource = DataSource.DISK,
                    )
                val unclassifiedVideoOptions =
                    Options(
                        context = context,
                        extras =
                            ImageRequest.Builder(context)
                                .data(videoFile)
                                .allowAnimatedImage()
                                .build()
                                .extras,
                    )
                val unclassifiedVideoDecoder =
                    checkNotNull(
                            loader.components.newDecoder(
                                videoFetch,
                                unclassifiedVideoOptions,
                                loader,
                            ),
                        )
                        .first
                assertTrue(unclassifiedVideoDecoder is VideoFrameDecoder)
                assertEquals(4, probes.get())

                val mismatchedVideoDecoder =
                    checkNotNull(
                            loader.components.newDecoder(
                                videoFetch,
                                Options(context = context, extras = verifiedRequest.extras),
                                loader,
                            ),
                        )
                        .first
                assertTrue(mismatchedVideoDecoder is VideoFrameDecoder)
                assertEquals(5, probes.get())

                gifFile.writeBytes(testPngBytes())
                val replacedPng = loader.execute(verifiedRequest)
                assertTrue(
                    "Expected replaced PNG to decode statically, got $replacedPng",
                    replacedPng is SuccessResult && replacedPng.image is BitmapImage,
                )
                assertEquals(6, probes.get())

                gifFile.writeBytes(svgBytes)
                val replacedSvg = loader.execute(verifiedRequest)
                assertTrue(
                    "Expected replaced SVG to bypass animated decoder, got $replacedSvg",
                    replacedSvg is SuccessResult &&
                        (replacedSvg.image as? DrawableImage)?.drawable !is Animatable,
                )
                assertEquals(7, probes.get())

                assertTrue(gifFile.delete())
                val deletedResult = loader.execute(verifiedRequest)
                assertTrue(
                    "Expected deleted file decode to fail, got $deletedResult",
                    deletedResult is ErrorResult,
                )
                assertEquals(8, probes.get())
            } finally {
                app.onAnimatedImageSourceProbe = null
            }
        }

    @Test
    fun activeViewerOpenedFromThumbnailPlaysAnimatedGifWithoutReprobingInApplicationLoader() {
        val context = compose.activity
        val app = context.application as TestOkouApplication
        val probes = AtomicInteger()
        val animatedDecoded = AtomicReference<DrawableImage?>()
        val file = temporary.newFile("viewer-loop.gif").apply { writeBytes(animatedGif) }
        app.onAnimatedImageSourceProbe = { probes.incrementAndGet() }
        app.onImageRequestSuccess = { request, result ->
            if (request.data == file && (result.image as? DrawableImage)?.drawable is Animatable) {
                animatedDecoded.set(result.image as DrawableImage)
            }
        }
        try {
            val preview = runBlocking {
                context.imageLoader.execute(ImageRequest.Builder(context).data(file).build())
            }
            val thumbnail = ((preview as? SuccessResult)?.image as? BitmapImage)?.bitmap
            assertNotNull("Expected static thumbnail bitmap", thumbnail)
            assertEquals(0, probes.get())

            val sourceFile =
                PinnedDiskFile(file, "viewer-loop-gif", pin = { null }, discardUnreadable = {})
            var capturedZoom: ZoomState? = null
            setInteractiveContent {
                Box(Modifier.size(320.dp, 240.dp)) {
                    val zoom = rememberZoomState().also { capturedZoom = it }
                    ImageViewerPage(
                        source = MediaImageSource(sourceFile = sourceFile, thumbnail = thumbnail),
                        description = "Animated GIF",
                        zoom = zoom,
                        viewer = remember { ArtifactImageViewerState() },
                        modifier = Modifier,
                        animationScale = 1f,
                    )
                }
            }
            waitIdle("active viewer animated GIF decode", 5_000) { animatedDecoded.get() != null }
            compose.waitForIdle()
            assertNotNull(animatedDecoded.get())
            assertNull(checkNotNull(capturedZoom).subsampling.subsamplingImage)
            assertEquals(0, probes.get())
        } finally {
            app.onAnimatedImageSourceProbe = null
            app.onImageRequestSuccess = null
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun conversationInlineImagesShowUnifiedGifBadgeAndHideOnStaticImages() {
        val specimens =
            listOf(
                InlineSpecimen(1, "animgif001.gif", "Animated GIF", "anim.gif", animatedGif),
                InlineSpecimen(
                    2,
                    "trnsgif002.gif",
                    "Transcoded GIF",
                    "transcoded.gif",
                    animatedWebP,
                ),
                InlineSpecimen(3, "animwbp003.webp", "Animated WebP", "sticker.webp", animatedWebP),
                InlineSpecimen(4, "statgif004.gif", "Static GIF", "still.gif", staticGif),
            )
        val byRef = specimens.associateBy { it.reference }
        withInlineImages { api, images ->
            api.interceptCommand { request ->
                val path = checkNotNull(request.requestUrl).encodedPath
                val name = path.substringAfterLast('/')
                val specimen = byRef[name]
                when {
                    path.startsWith("/api/artifact-references/") && specimen != null -> {
                        val original = api.server.url("/inline-orig/${specimen.reference}")
                        val thumb = api.server.url("/inline-thumb/${specimen.reference}")
                        """{"url":"$original","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$original","filename":"${specimen.filename}","contentType":"${specimen.contentType}","downloadAllowed":false,"target":{"kind":"file","id":"${specimen.fileId}"},"previewImageUrl":"$thumb"}"""
                            .toJsonResponse()
                    }
                    path.startsWith("/inline-thumb/") && specimen != null ->
                        MockResponse()
                            .setHeader("Content-Type", specimen.contentType)
                            .setBody(Buffer().write(specimen.bytes))
                    else -> null
                }
            }
            val artifacts = artifactActions(images = images)
            val active = mutableStateOf(specimens.first())
            setInteractiveContent {
                Box(Modifier.width(240.dp)) {
                    ConversationInlineImage(
                        alt = active.value.alt,
                        source = "/artifacts/${active.value.reference}",
                        outerLink = null,
                        focusKey = active.value.reference,
                        artifacts = artifacts,
                        links = null,
                        find = null,
                    )
                }
            }
            fun assertAnimated(specimen: InlineSpecimen) {
                compose.runOnIdle { active.value = specimen }
                waitExists(animatedImageMatcher(specimen.alt), 5_000)
                assertDisplayed(unmergedTag("inline_image_animated_badge"), unmergedText("GIF"))
                text("GIF").assertDoesNotExist()
            }
            specimens.take(3).forEach(::assertAnimated)
            val staticSpecimen = specimens[3]
            compose.runOnIdle { active.value = staticSpecimen }
            val matcher =
                hasContentDescription(staticSpecimen.alt) and
                    SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
            compose.waitUntilExactlyOneExists(matcher, 5_000)
            allUnmergedTags("inline_image_animated_badge").assertCountEquals(0)
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun chatMessageAttachmentsShowLocalAnimatedBadgesAndMergeStateDescription() {
        val gifFile = File(temporary.root, "loop.gif").apply { writeBytes(animatedGif) }
        val webpFile = File(temporary.root, "dance.webp").apply { writeBytes(animatedWebP) }
        val staticFile = File(temporary.root, "still.gif").apply { writeBytes(staticGif) }
        val gifAttachment =
            ChatAttachmentReference("att-gif", "loop.gif", "image/gif", animatedGif.size.toLong())
        val webpAttachment =
            ChatAttachmentReference(
                id = "att-webp",
                filename = "dance.webp",
                contentType = "image/webp",
                size = animatedWebP.size.toLong(),
            )
        val staticAttachment =
            ChatAttachmentReference("att-static", "still.gif", "image/gif", staticGif.size.toLong())
        setInteractiveContent {
            Box(Modifier.width(320.dp).padding(16.dp)) {
                // Neighbouring pictures of one message stack, so each is its own here.
                Column {
                    listOf(
                            gifAttachment to gifFile,
                            webpAttachment to webpFile,
                            staticAttachment to staticFile,
                        )
                        .forEach { (attachment, file) ->
                            ChatMessageAttachments(
                                messageId = "msg-${attachment.id}",
                                attachments = listOf(attachment),
                                artifacts = artifactActions().toConversationPresentation(),
                                localFiles = mapOf(attachment.id to file),
                            )
                        }
                }
            }
        }
        waitExists(animatedImageMatcher("loop.gif"), 5_000)
        waitExists(animatedImageMatcher("dance.webp"), 5_000)
        allUnmergedTags("chat_attachment_animated_badge").assertCountEquals(2)
        compose.onAllNodesWithText("GIF", useUnmergedTree = true).assertCountEquals(2)
        desc("still.gif")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun chatAttachmentImageShowsRemoteAnimatedBadgeAndMergesStateDescription() =
        withInlineImages { api, images ->
            val attachment = imageRef("att-remote-webp", "remote.webp", "image/webp", animatedWebP)
            api.stubFileUrl(
                fileId = attachment.id,
                uploadPath = "/remote-files/remote.webp",
                query = "?X-Amz-Signature=s1",
            ) {
                MockResponse()
                    .setHeader("Content-Type", "image/webp")
                    .setBody(Buffer().write(animatedWebP))
            }
            setInteractiveContent { Attachment(attachment, images) }
            waitExists(animatedImageMatcher("remote.webp"), 5_000)
            assertDisplayed(unmergedTag("chat_attachment_animated_badge"), unmergedText("GIF"))
        }

    @Test
    fun draftImageAttachmentShowsAnimatedBadgeOnlyAfterUploadCompletes() {
        val animatedDraft = draftAttachment("party.gif", animatedGif)
        val reference = imageRef("uploaded-static", "still.gif", "image/gif", staticGif)
        val staticDraft = draftAttachment("still.gif", staticGif, reference = reference)
        val displayed = mutableStateOf(listOf(animatedDraft, staticDraft))
        withDraftComposer(EditableComposerDraft(attachments = displayed.value)) { model ->
            model.writeStagedBytes(animatedDraft.key, animatedGif)
            model.writeStagedBytes(staticDraft.key, staticGif)
            setInteractiveContent {
                DraftAttachmentPreviewHost(
                    model = model,
                    attachments = displayed.value,
                    progress = mapOf(animatedDraft.key to 45),
                    threadId = CHAT_PERSONAL,
                    openUploaded = {},
                )
            }
            compose.waitForIdle()
            allUnmergedTags("chat_draft_animated_badge").assertCountEquals(0)
            val newReference = imageRef("uploaded-anim", "party.gif", "image/gif", animatedGif)
            val uploadedAnimated = animatedDraft.copy(reference = newReference)
            compose.runOnIdle { displayed.value = listOf(uploadedAnimated, staticDraft) }
            compose.waitUntil(5_000) {
                allUnmergedTags("chat_draft_animated_badge").fetchSemanticsNodes().size == 1
            }
            unmergedText("GIF").assertIsDisplayed()
        }
    }

    @Test
    fun sentImageNeverShowsPlaceholderAcrossSettleDeletionAndNewChatRemount() =
        withInlineImages { api, images ->
            val png = testPngBytes()
            val attachment = imageRef("sent-img-1", "snapshot.png", "image/png", png)
            val staged = File(temporary.root, "staged-snapshot.png").apply { writeBytes(png) }
            val releaseResolve = CountDownLatch(1)
            val resolveCalls = AtomicInteger()
            val imageDownloads = AtomicInteger()
            api.stubFileUrl(
                fileId = attachment.id,
                uploadPath = "/uploaded/snapshot.png",
                query = "?X-Amz-Signature=sig1",
                onFileUrl = {
                    resolveCalls.incrementAndGet()
                    check(releaseResolve.await(10, TimeUnit.SECONDS))
                    null
                },
            ) {
                imageDownloads.incrementAndGet()
                MockResponse().setResponseCode(500)
            }
            releaseLatches(releaseResolve) {
                runBlocking { api.service.artifacts.cacheUploadedVisual(attachment, staged) }
                val expectedRequest =
                    InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 180)
                var localFile by mutableStateOf<File?>(staged)
                var routeEpoch by mutableIntStateOf(0)
                setInteractiveContent {
                    key(routeEpoch) { Attachment(attachment, images, localFile) }
                }
                // Frame 0 while sending: image renders immediately with zero placeholder and
                // without hitting /api/web/file-url before settle.
                assertNoPlaceholder()
                assertEquals(0, resolveCalls.get())
                // Settle clears localFile, deletes staged file, remounts route (NewChat -> Chat),
                // and calls revisit(); image stays displayed while resolveChatUpload is in flight.
                assertTrue(staged.delete())
                compose.runOnUiThread {
                    localFile = null
                    routeEpoch++
                    images.revisit(CHAT_PERSONAL)
                }
                waitIdle("image resolution to start", 5_000) { resolveCalls.get() > 0 }
                assertNoPlaceholder()
                releaseResolve.countDown()
                waitIdle(5_000) { images.get(expectedRequest)?.status == InlineImageStatus.Ready }
                compose.expectAfterIdle { assertNoPlaceholder() }
                assertTrue(resolveCalls.get() >= 1)
                assertEquals(0, imageDownloads.get())
            }
        }

    @Test
    fun sentVideoRetainsCachedPosterAfterSettleAndHidesItWhenRevoked() =
        withInlineImages { api, images ->
            val video = ChatAttachmentReference("sent-video-1", "demo.mp4", "video/mp4", 4096L)
            val posterFile = File(temporary.root, "poster.png").apply { writeBytes(testPngBytes()) }
            val videoDownloads = AtomicInteger()
            val denied = AtomicBoolean(false)
            api.stubFileUrl(
                fileId = video.id,
                uploadPath = "/uploaded/demo.mp4",
                query = "?X-Amz-Signature=sig1",
                onFileUrl = { if (denied.get()) MockResponse().setResponseCode(403) else null },
            ) {
                videoDownloads.incrementAndGet()
                MockResponse().setResponseCode(500)
            }
            // Seed the shared poster cache entry as upload poster extraction does on device.
            runBlocking {
                val retained =
                    api.service.artifacts.images.retainLocalFile(
                        uploadedAttachmentVideoPosterKey(video.id),
                        posterFile,
                    )
                assertTrue(retained)
            }
            setInteractiveContent { Attachment(video, images) }
            val contentMatcher = hasTestTag("chat_attachment_image_content")
            waitAny(contentMatcher, 5_000)
            tag("chat_attachment_image_content").assertIsDisplayed()
            tag("chat_attachment_video_play_badge").assertIsDisplayed()
            assertEquals(0, videoDownloads.get())
            denied.set(true)
            compose.runOnUiThread { images.revisit(CHAT_PERSONAL) }
            compose.waitUntil(5_000) { !hasAny(contentMatcher) }
            tag("chat_attachment_video_play_badge").assertIsDisplayed()
            assertEquals(0, videoDownloads.get())
        }

    @Test
    fun draftImageStaysOnLocalComposableAfterUploadAndFallsBackToRemoteWhenLocalMissing() =
        withInlineImages { api, images ->
            val png = testPngBytes()
            val reference = imageRef("draft-img-1", "sketch.png", "image/png", png)
            val resolveCalls = AtomicInteger()
            api.stubFileUrl(
                fileId = reference.id,
                uploadPath = "/uploaded/sketch.png",
                onFileUrl = {
                    resolveCalls.incrementAndGet()
                    null
                },
            ) {
                MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png))
            }
            val initial =
                draftAttachment(
                    reference.filename,
                    png,
                    reference.contentType,
                    "10000000-1000-4000-8000-000000000201",
                )
            withDraftComposer(EditableComposerDraft(attachments = listOf(initial))) { model ->
                model.writeStagedBytes(initial.key, png)
                var currentAttachment by mutableStateOf(initial)
                setInteractiveContent {
                    val previews =
                        rememberWorkspaceComposerAttachmentPreviews(
                            model = model,
                            target = ComposerTarget(CHAT_PERSONAL),
                            threadId = CHAT_PERSONAL,
                            inlineImages = images,
                            openUploadedAttachment = {},
                        )
                    ChatDraftAttachments(
                        model,
                        listOf(currentAttachment),
                        emptyMap(),
                        reselect = {},
                        previews = previews,
                        openLocalPreview = {},
                        restoreImage = null,
                        onImageFocusRestored = {},
                    )
                }
                // Before upload completion: local AsyncImage is rendered.
                unmergedTag("chat-draft-local-image").assertExists()
                // Upload completes (reference arrives while local staged file still exists):
                // stays on the same local composable without switching to ChatAttachmentImage.
                compose.runOnUiThread { currentAttachment = initial.copy(reference = reference) }
                compose.expectAfterIdle { unmergedTag("chat-draft-local-image").assertExists() }
                assertEquals(0, resolveCalls.get())
                // Restored cross-device draft (staged == false -> local == null):
                // falls back to remote ChatAttachmentImage and loads from server.
                compose.runOnUiThread { currentAttachment = reference.restoredAttachment() }
                compose.waitUntil(5_000) {
                    allUnmergedTags("chat_attachment_image_content")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                assertEquals(1, resolveCalls.get())
            }
        }

    @Test
    fun keyboardFocusDrawsInsetOutlineOnImageAndFileAttachments() = withNonTouchAttachments {
        assertFocusOutlineOn(
            desc("photo.png"),
            "Expected keyboard focus outline pixels on sent image attachment",
        )
        assertFocusOutlineOn(
            text("notes.txt"),
            "Expected keyboard focus outline pixels on sent file attachment row",
        )
    }

    @Test
    fun nonInteractiveDestinationSuppressesAttachmentFocusRestorationAndClicks() {
        val opened = mutableListOf<String>()
        var restored = 0
        var interactive by mutableStateOf(false)
        withNonTouchAttachments(
            interactive = { interactive },
            actions =
                artifactActions(
                    restoreKey = "chat-attachment/msg-1/0",
                    restored = { restored++ },
                    open = { id, _ -> opened += id },
                ),
        ) {
            val imageNode = desc("photo.png")
            val fileNode = text("notes.txt")
            imageNode.performSemanticsAction(SemanticsActions.RequestFocus) { assertFalse(it()) }
            imageNode.assertIsNotFocused()
            fileNode.performSemanticsAction(SemanticsActions.RequestFocus) { assertFalse(it()) }
            fileNode.assertIsNotFocused()
            clickThrough(imageNode, fileNode)
            assertEquals(0, restored)
            assertTrue(opened.isEmpty())
            compose.runOnIdle { interactive = true }
            desc("photo.png").assertIsFocused()
            assertEquals(1, restored)
            text("notes.txt").clickAndExpect { assertEquals(1, opened.size) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun oneSentImageKeepsTheTranscriptTileAtTheTrailingEdgeAcrossWidths() {
        val width = mutableStateOf(400.dp)
        val image = ChatAttachmentReference("image", "Rollout diagram.png", "image/png")
        val historyMessage =
            HistoryMessage("message", null, HistoryRole.User, listOf(image.historyBlock()))
        val entry = ConversationMessage(historyMessage)
        compose.setSystemThemedContent {
            Box(Modifier.width(width.value)) { ConversationMessageRow(entry) }
        }
        val attachment = desc(image.filename)
        val group = tag("chat-message-attachments")
        fun assertTile() {
            attachment
                .assertWidthIsEqualTo(OkouControl.mediaTileWidth)
                .assertHeightIsEqualTo(OkouControl.cardMediaHeight)
            assertEquals(group.bounds().right, attachment.bounds().right)
        }
        assertTile()
        compose.runOnIdle { width.value = 240.dp }
        assertTile()
    }

    private fun artifactActions(
        images: InlineArtifactImages? = null,
        restoreKey: String? = null,
        restored: () -> Unit = {},
        open: (String, String) -> Unit = { _, _ -> },
    ) = ChatArtifactActions(open, restoreKey, restored, images, CHAT_PERSONAL)

    private fun draftAttachment(
        filename: String,
        bytes: ByteArray,
        contentType: String = "image/gif",
        key: String = UUID.randomUUID().toString(),
        reference: ChatAttachmentReference? = null,
    ) = DraftChatAttachment(key, filename, contentType, bytes.size.toLong(), true, reference)

    private fun allUnmergedTags(name: String) =
        compose.onAllNodesWithTag(name, useUnmergedTree = true)

    private fun setInteractiveContent(
        interactive: () -> Boolean = { true },
        content: @Composable () -> Unit,
    ) = compose.setOkouContent {
        CompositionLocalProvider(LocalDestinationInteractive provides interactive()) { content() }
    }

    private fun imageRef(id: String, filename: String, contentType: String, bytes: ByteArray) =
        ChatAttachmentReference(id, filename, contentType, bytes.size.toLong())

    private fun animatedImageMatcher(description: String) =
        hasContentDescription(description) and stateDesc("Animated image")

    private fun assertFocusOutlineOn(node: SemanticsNodeInteraction, message: String) {
        val unfocused = node.captureToImage().asAndroidBitmap()
        node.focus()
        node.assertIsFocused()
        val focused = node.captureToImage().asAndroidBitmap()
        assertTrue(message, hasBorderPixelDelta(unfocused, focused))
    }

    private fun withInlineImages(
        block: (api: ChatListApiFixture, images: InlineArtifactImages) -> Unit,
    ): Unit =
        ChatListApiFixture().use { api ->
            compose.withViewModel(
                "inline images",
                { ArtifactCatalogModel(api.service.artifacts) { throw it } },
            ) {
                block(api, it.inlineImages)
            }
        }

    private fun ChatListApiFixture.stubFileUrl(
        fileId: String,
        uploadPath: String,
        query: String = "",
        onFileUrl: () -> MockResponse? = { null },
        onUpload: () -> MockResponse,
    ): Unit = interceptCommand { request ->
        val url = checkNotNull(request.requestUrl)
        when {
            url.encodedPath == "/api/web/file-url" && url.queryParameter("file_id") == fileId ->
                onFileUrl()
                    ?: run {
                        val signed = server.url("$uploadPath$query")
                        """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}"""
                            .toJsonResponse()
                    }
            url.encodedPath == uploadPath -> onUpload()
            else -> null
        }
    }

    private fun assertNoPlaceholder() {
        tag("chat_attachment_image_content").assertIsDisplayed()
        compose.onAllNodesWithTag("chat_attachment_image_placeholder").assertCountEquals(0)
    }

    private fun withNonTouchAttachments(
        interactive: () -> Boolean = { true },
        actions: ChatArtifactActions = artifactActions(),
        block: () -> Unit,
    ) = compose.withKeyboardInput {
        val png = testPngBytes()
        val imageFile = File(temporary.root, "photo.png").apply { writeBytes(png) }
        val imageAttachment = imageRef("img-1", "photo.png", "image/png", png)
        val docAttachment = ChatAttachmentReference("doc-1", "notes.txt", "text/plain", 128)
        setInteractiveContent(interactive) {
            Box(Modifier.width(320.dp).padding(16.dp)) {
                ChatMessageAttachments(
                    messageId = "msg-1",
                    attachments = listOf(imageAttachment, docAttachment),
                    artifacts = actions.toConversationPresentation(),
                    localFiles = mapOf(imageAttachment.id to imageFile),
                )
            }
        }
        block()
    }

    private fun hasBorderPixelDelta(before: Bitmap, after: Bitmap): Boolean {
        assertEquals(before.width, after.width)
        assertEquals(before.height, after.height)
        val band = 6.coerceAtMost(minOf(before.width, before.height) / 2)
        for (y in 0 until before.height) for (x in 0 until before.width) {
            val nearEdge =
                x < band || x >= before.width - band || y < band || y >= before.height - band
            if (nearEdge && before.getPixel(x, y) != after.getPixel(x, y)) return true
        }
        return false
    }
}
