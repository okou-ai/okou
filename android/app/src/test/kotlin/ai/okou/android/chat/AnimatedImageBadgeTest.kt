package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.allowAnimatedImage
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.uploadedAttachmentVideoPosterKey
import ai.okou.android.desc
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.hasAny
import ai.okou.android.jsonResponse
import ai.okou.android.releaseLatches
import ai.okou.android.tag
import ai.okou.android.testPngBytes
import ai.okou.android.text
import ai.okou.android.waitIdle
import ai.okou.android.withKeyboardInput
import ai.okou.android.withViewModel
import android.graphics.Bitmap
import android.graphics.drawable.Animatable
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import coil3.BitmapImage
import coil3.DrawableImage
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AnimatedImageBadgeTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun b64(value: String): ByteArray = Base64.decode(value, Base64.DEFAULT)

    private val animatedGif =
        b64(
            "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7",
        )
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
        val loader = context.imageLoader
        for ((format, bytes) in listOf("gif" to animatedGif, "webp" to animatedWebP)) {
            val file = temporary.newFile("animation.$format").apply { writeBytes(bytes) }
            val request = ImageRequest.Builder(context).data(file).build()
            val preview = loader.execute(request)
            assertTrue(
                "Expected a static $format preview, got $preview",
                preview is SuccessResult && preview.image is BitmapImage,
            )
            val original = loader.execute(request.newBuilder().allowAnimatedImage().build())
            assertTrue(
                "Expected a playable $format original, got $original",
                original is SuccessResult &&
                    (original.image as? DrawableImage)?.drawable is Animatable,
            )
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
                        jsonResponse(
                            """{"url":"$original","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$original","filename":"${specimen.filename}","contentType":"${specimen.contentType}","downloadAllowed":false,"target":{"kind":"file","id":"${specimen.fileId}"},"previewImageUrl":"$thumb"}""",
                        )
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
                compose.waitUntilExactlyOneExists(animatedImageMatcher(specimen.alt), 5_000)
                tag("inline_image_animated_badge", useUnmergedTree = true).assertIsDisplayed()
                text("GIF", useUnmergedTree = true).assertIsDisplayed()
                text("GIF").assertDoesNotExist()
            }
            specimens.take(3).forEach(::assertAnimated)
            val staticSpecimen = specimens[3]
            compose.runOnIdle { active.value = staticSpecimen }
            compose.waitUntilExactlyOneExists(
                hasContentDescription(staticSpecimen.alt) and
                    SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription),
                5_000,
            )
            unmergedTag("inline_image_animated_badge").assertCountEquals(0)
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun chatMessageAttachmentsShowLocalAnimatedBadgesAndMergeStateDescription() {
        val gifFile = File(temporary.root, "loop.gif").apply { writeBytes(animatedGif) }
        val webpFile = File(temporary.root, "dance.webp").apply { writeBytes(animatedWebP) }
        val staticFile = File(temporary.root, "still.gif").apply { writeBytes(staticGif) }
        val gifAttachment =
            ChatAttachmentReference(
                id = "att-gif",
                filename = "loop.gif",
                contentType = "image/gif",
                size = animatedGif.size.toLong(),
            )
        val webpAttachment =
            ChatAttachmentReference(
                id = "att-webp",
                filename = "dance.webp",
                contentType = "image/webp",
                size = animatedWebP.size.toLong(),
            )
        val staticAttachment =
            ChatAttachmentReference(
                id = "att-static",
                filename = "still.gif",
                contentType = "image/gif",
                size = staticGif.size.toLong(),
            )
        val actions =
            ChatArtifactActions(
                open = { _, _ -> },
                restoreKey = null,
                restored = {},
                threadId = CHAT_PERSONAL,
            )
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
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
                                        actions = artifactActions(),
                                        localFiles = mapOf(attachment.id to file),
                                    )
                                }
                        }
                    }
                }
            }
        }
        compose.waitUntilExactlyOneExists(
            hasContentDescription("loop.gif") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Animated image",
                ),
            5_000,
        )
        compose.waitUntilExactlyOneExists(
            hasContentDescription("dance.webp") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Animated image",
                ),
            5_000,
        )
        unmergedTag("chat_attachment_animated_badge").assertCountEquals(2)
        compose.onAllNodesWithText("GIF", useUnmergedTree = true).assertCountEquals(2)
        compose
            .onNodeWithContentDescription("still.gif")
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
                onUpload = {
                    MockResponse()
                        .setHeader("Content-Type", "image/webp")
                        .setBody(Buffer().write(animatedWebP))
                },
            )
            setInteractiveContent {
                ChatAttachmentImage(
                    file = attachment,
                    images = images,
                    threadId = CHAT_PERSONAL,
                    localFile = null,
                    modifier = Modifier.size(180.dp),
                )
            }
            compose.waitUntilExactlyOneExists(animatedImageMatcher("remote.webp"), 5_000)
            tag("chat_attachment_animated_badge", useUnmergedTree = true).assertIsDisplayed()
            text("GIF", useUnmergedTree = true).assertIsDisplayed()
        }

    @Test
    fun draftImageAttachmentShowsAnimatedBadgeOnlyAfterUploadCompletes() {
        val animatedDraft = draftAttachment("party.gif", animatedGif)
        val staticDraft =
            draftAttachment(
                "still.gif",
                staticGif,
                reference = imageRef("uploaded-static", "still.gif", "image/gif", staticGif),
            )
        val displayed = mutableStateOf(listOf(animatedDraft, staticDraft))
        withDraftComposer(
            compose.activity,
            temporary.root,
            EditableComposerDraft(attachments = displayed.value),
        ) { model ->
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
            unmergedTag("chat_draft_animated_badge").assertCountEquals(0)
            val uploadedAnimated =
                animatedDraft.copy(
                    reference = imageRef("uploaded-anim", "party.gif", "image/gif", animatedGif),
                )
            compose.runOnIdle { displayed.value = listOf(uploadedAnimated, staticDraft) }
            compose.waitUntil(5_000) {
                unmergedTag("chat_draft_animated_badge").fetchSemanticsNodes().size == 1
            }
            text("GIF", useUnmergedTree = true).assertIsDisplayed()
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
                onUpload = {
                    imageDownloads.incrementAndGet()
                    MockResponse().setResponseCode(500)
                },
            )
            releaseLatches(releaseResolve) {
                runBlocking { api.service.artifacts.cacheUploadedVisual(attachment, staged) }
                val expectedRequest =
                    InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 180)
                var localFile by mutableStateOf<File?>(staged)
                var routeEpoch by mutableIntStateOf(0)
                setInteractiveContent {
                    key(routeEpoch) {
                        ChatAttachmentImage(
                            file = attachment,
                            images = images,
                            threadId = CHAT_PERSONAL,
                            localFile = localFile,
                            modifier = Modifier.size(180.dp),
                        )
                    }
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
                waitIdle(5_000) {
                    images.get(expectedRequest)?.status == InlineImageStatus.Ready
                }
                compose.waitForIdle()
                assertNoPlaceholder()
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
                onUpload = {
                    videoDownloads.incrementAndGet()
                    MockResponse().setResponseCode(500)
                },
            )
            // Seed the shared poster cache entry as upload poster extraction does on device.
            runBlocking {
                assertTrue(
                    api.service.artifacts.images.retainLocalFile(
                        uploadedAttachmentVideoPosterKey(video.id),
                        posterFile,
                    ),
                )
            }
            setInteractiveContent {
                ChatAttachmentImage(
                    file = video,
                    images = images,
                    threadId = CHAT_PERSONAL,
                    localFile = null,
                    modifier = Modifier.size(180.dp),
                )
            }
            val contentMatcher = hasTestTag("chat_attachment_image_content")
            compose.waitUntil(5_000) { hasAny(contentMatcher) }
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
                onUpload = {
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(png))
                },
            )
            val initial =
                draftAttachment(
                    reference.filename,
                    png,
                    reference.contentType,
                    "10000000-1000-4000-8000-000000000201",
                )
            withDraftComposer(
                compose.activity,
                temporary.root,
                EditableComposerDraft(attachments = listOf(initial)),
            ) { model ->
                model.writeStagedBytes(initial.key, png)
                var currentAttachment by mutableStateOf(initial)
                setInteractiveContent {
                    ChatDraftAttachments(
                        model,
                        listOf(currentAttachment),
                        emptyMap(),
                        reselect = {},
                        openUploaded = {},
                        remoteImages = images,
                        threadId = CHAT_PERSONAL,
                        openLocalPreview = {},
                        restoreImage = null,
                        onImageFocusRestored = {},
                    )
                }
                // Before upload completion: local AsyncImage is rendered.
                tag("chat-draft-local-image", useUnmergedTree = true).assertExists()
                // Upload completes (reference arrives while local staged file still exists):
                // stays on the same local composable without switching to ChatAttachmentImage.
                compose.runOnUiThread { currentAttachment = initial.copy(reference = reference) }
                compose.waitForIdle()
                tag("chat-draft-local-image", useUnmergedTree = true).assertExists()
                assertEquals(0, resolveCalls.get())
                // Restored cross-device draft (staged == false -> local == null):
                // falls back to remote ChatAttachmentImage and loads from server.
                compose.runOnUiThread { currentAttachment = reference.restoredAttachment() }
                compose.waitUntil(5_000) {
                    unmergedTag("chat_attachment_image_content").fetchSemanticsNodes().isNotEmpty()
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
            imageNode.performClick()
            fileNode.performClick()
            assertEquals(0, restored)
            assertTrue(opened.isEmpty())
            compose.runOnIdle { interactive = true }
            desc("photo.png").assertIsFocused()
            assertEquals(1, restored)
            text("notes.txt").performClick()
            assertEquals(1, opened.size)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun oneSentImageKeepsTheTranscriptTileAtTheTrailingEdgeAcrossWidths() {
        val width = mutableStateOf(400.dp)
        val image = ChatAttachmentReference("image", "Rollout diagram.png", "image/png")
        val entry =
            ConversationMessage(
                HistoryMessage("message", null, HistoryRole.User, listOf(image.historyBlock())),
            )
        compose.setContent {
            OkouTheme { Box(Modifier.width(width.value)) { ConversationMessageRow(entry) } }
        }
        val attachment = compose.onNodeWithContentDescription(image.filename)
        val group = compose.onNodeWithTag("chat-message-attachments")
        fun assertTile() {
            attachment
                .assertWidthIsEqualTo(OkouControl.mediaTileWidth)
                .assertHeightIsEqualTo(OkouControl.cardMediaHeight)
            assertEquals(
                group.getUnclippedBoundsInRoot().right,
                attachment.getUnclippedBoundsInRoot().right,
            )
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

    private fun unmergedTag(name: String) = compose.onAllNodesWithTag(name, useUnmergedTree = true)

    private fun setInteractiveContent(
        interactive: () -> Boolean = { true },
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive()) {
                    content()
                }
            }
        }
    }

    private fun imageRef(id: String, filename: String, contentType: String, bytes: ByteArray) =
        ChatAttachmentReference(id, filename, contentType, bytes.size.toLong())

    private fun animatedImageMatcher(description: String) =
        hasContentDescription(description) and
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Animated image")

    private fun assertFocusOutlineOn(node: SemanticsNodeInteraction, message: String) {
        val unfocused = node.captureToImage().asAndroidBitmap()
        node.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        node.assertIsFocused()
        val focused = node.captureToImage().asAndroidBitmap()
        assertTrue(message, hasBorderPixelDelta(unfocused, focused))
    }

    private fun withInlineImages(
        block: (api: ChatListApiFixture, images: InlineArtifactImages) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            compose.withViewModel(
                "inline images",
                { ArtifactCatalogModel(api.service.artifacts) { throw it } },
            ) { catalog ->
                block(api, catalog.inlineImages)
            }
        }
    }

    private fun ChatListApiFixture.stubFileUrl(
        fileId: String,
        uploadPath: String,
        query: String = "",
        onFileUrl: () -> MockResponse? = { null },
        onUpload: () -> MockResponse,
    ) {
        interceptCommand { request ->
            val url = checkNotNull(request.requestUrl)
            when {
                url.encodedPath == "/api/web/file-url" && url.queryParameter("file_id") == fileId ->
                    onFileUrl()
                        ?: run {
                            val signed = server.url("$uploadPath$query")
                            jsonResponse(
                                """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                            )
                        }
                url.encodedPath == uploadPath -> onUpload()
                else -> null
            }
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
                    actions = actions,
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
        for (y in 0 until before.height) {
            for (x in 0 until before.width) {
                val nearEdge =
                    x < band || x >= before.width - band || y < band || y >= before.height - band
                if (nearEdge && before.getPixel(x, y) != after.getPixel(x, y)) return true
            }
        }
        return false
    }
}
