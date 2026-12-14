package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposerApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.uploadedAttachmentVideoPosterKey
import ai.okou.android.jsonResponse
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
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
internal class SentAttachmentImageHandoffTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val testPng: ByteArray =
        Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
            Base64.DEFAULT,
        )

    @Test
    fun sentImageNeverShowsPlaceholderAcrossSettleDeletionAndNewChatRemount() {
        ChatListApiFixture().use { api ->
            val owners = ViewModelStore()
            val attachment =
                ChatAttachmentReference(
                    id = "sent-img-1",
                    filename = "snapshot.png",
                    contentType = "image/png",
                    size = testPng.size.toLong(),
                )
            val staged = File(temporary.root, "staged-snapshot.png").apply { writeBytes(testPng) }
            val resolveStarted = CompletableDeferred<Unit>()
            val releaseResolve = CountDownLatch(1)
            val resolveCalls = AtomicInteger()
            val imageDownloads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                when {
                    url.encodedPath == "/api/web/file-url" &&
                        url.queryParameter("file_id") == attachment.id -> {
                        resolveCalls.incrementAndGet()
                        resolveStarted.complete(Unit)
                        check(releaseResolve.await(10, TimeUnit.SECONDS))
                        val signed = api.server.url("/uploaded/snapshot.png?X-Amz-Signature=sig1")
                        jsonResponse(
                            """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                        )
                    }
                    url.encodedPath == "/uploaded/snapshot.png" -> {
                        imageDownloads.incrementAndGet()
                        MockResponse().setResponseCode(500)
                    }
                    else -> previous(request)
                }
            }

            try {
                runBlocking { api.service.artifacts.cacheUploadedVisual(attachment, staged) }
                val catalog = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", catalog)
                val images = catalog.inlineImages
                val expectedRequest =
                    InlineImageRequest(CHAT_PERSONAL, attachment.attachmentPreviewId(), 180)
                var localFile by mutableStateOf<File?>(staged)
                var routeEpoch by mutableIntStateOf(0)

                compose.setContent {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        OkouTheme {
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
                    }
                }

                // Frame 0 while sending: image renders immediately with zero placeholder and
                // without hitting /api/web/file-url before settle.
                compose.onNodeWithTag("chat_attachment_image_content").assertIsDisplayed()
                assertEquals(
                    0,
                    compose
                        .onAllNodesWithTag("chat_attachment_image_placeholder")
                        .fetchSemanticsNodes()
                        .size,
                )
                assertEquals(0, resolveCalls.get())

                // Settle clears localFile, deletes staged file, remounts route (NewChat -> Chat),
                // and calls revisit(); image stays displayed while resolveChatUpload is in flight.
                assertTrue(staged.delete())
                compose.runOnUiThread {
                    localFile = null
                    routeEpoch++
                    images.revisit(CHAT_PERSONAL)
                }
                compose.waitForIdle()
                runBlocking { resolveStarted.await() }
                compose.onNodeWithTag("chat_attachment_image_content").assertIsDisplayed()
                assertEquals(
                    0,
                    compose
                        .onAllNodesWithTag("chat_attachment_image_placeholder")
                        .fetchSemanticsNodes()
                        .size,
                )

                releaseResolve.countDown()
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        images.get(expectedRequest)?.status == InlineImageStatus.Ready
                    }
                }
                compose.waitForIdle()
                compose.onNodeWithTag("chat_attachment_image_content").assertIsDisplayed()
                assertEquals(
                    0,
                    compose
                        .onAllNodesWithTag("chat_attachment_image_placeholder")
                        .fetchSemanticsNodes()
                        .size,
                )
                assertTrue(resolveCalls.get() >= 1)
                assertEquals(0, imageDownloads.get())
            } finally {
                releaseResolve.countDown()
                owners.clear()
            }
        }
    }

    @Test
    fun sentVideoRetainsCachedPosterAfterSettleAndHidesItWhenRevoked() {
        ChatListApiFixture().use { api ->
            val owners = ViewModelStore()
            val video =
                ChatAttachmentReference(
                    id = "sent-video-1",
                    filename = "demo.mp4",
                    contentType = "video/mp4",
                    size = 4096L,
                )
            val posterFile = File(temporary.root, "poster.png").apply { writeBytes(testPng) }
            val videoDownloads = AtomicInteger()
            val denied = AtomicBoolean(false)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                when {
                    url.encodedPath == "/api/web/file-url" &&
                        url.queryParameter("file_id") == video.id ->
                        if (denied.get()) {
                            MockResponse().setResponseCode(403)
                        } else {
                            val signed = api.server.url("/uploaded/demo.mp4?X-Amz-Signature=sig1")
                            jsonResponse(
                                """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                            )
                        }
                    url.encodedPath == "/uploaded/demo.mp4" -> {
                        videoDownloads.incrementAndGet()
                        MockResponse().setResponseCode(500)
                    }
                    else -> previous(request)
                }
            }

            try {
                // Seed the shared poster cache entry as upload poster extraction does on device.
                runBlocking {
                    assertTrue(
                        api.service.artifacts.images.retainLocalFile(
                            uploadedAttachmentVideoPosterKey(video.id),
                            posterFile,
                        ),
                    )
                }
                val catalog = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", catalog)
                val images = catalog.inlineImages

                compose.setContent {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        OkouTheme {
                            ChatAttachmentImage(
                                file = video,
                                images = images,
                                threadId = CHAT_PERSONAL,
                                localFile = null,
                                modifier = Modifier.size(180.dp),
                            )
                        }
                    }
                }

                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasTestTag("chat_attachment_image_content"))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose.onNodeWithTag("chat_attachment_image_content").assertIsDisplayed()
                compose.onNodeWithTag("chat_attachment_video_play_badge").assertIsDisplayed()
                assertEquals(0, videoDownloads.get())

                denied.set(true)
                compose.runOnUiThread { images.revisit(CHAT_PERSONAL) }
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasTestTag("chat_attachment_image_content"))
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                compose.onNodeWithTag("chat_attachment_video_play_badge").assertIsDisplayed()
                assertEquals(0, videoDownloads.get())
            } finally {
                owners.clear()
            }
        }
    }

    @Test
    fun draftImageStaysOnLocalComposableAfterUploadAndFallsBackToRemoteWhenLocalMissing() {
        ComposerApiFixture().use { composerFixture ->
            ChatListApiFixture().use { api ->
                val journal = ComposerJournalStore(compose.activity, temporary.root)
                val viewModels = ViewModelStore()
                val reference =
                    ChatAttachmentReference(
                        id = "draft-img-1",
                        filename = "sketch.png",
                        contentType = "image/png",
                        size = testPng.size.toLong(),
                    )
                val resolveCalls = AtomicInteger()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    val url = checkNotNull(request.requestUrl)
                    when {
                        url.encodedPath == "/api/web/file-url" &&
                            url.queryParameter("file_id") == reference.id -> {
                            resolveCalls.incrementAndGet()
                            val signed = api.server.url("/uploaded/sketch.png")
                            jsonResponse(
                                """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                            )
                        }
                        url.encodedPath == "/uploaded/sketch.png" ->
                            MockResponse()
                                .setHeader("Content-Type", "image/png")
                                .setBody(okio.Buffer().write(testPng))
                        else -> previous(request)
                    }
                }
                val initial =
                    DraftChatAttachment(
                        key = "10000000-1000-4000-8000-000000000201",
                        filename = reference.filename,
                        contentType = reference.contentType,
                        size = reference.size,
                        staged = true,
                    )
                try {
                    runBlocking {
                        journal
                            .persist(
                                composerFixture.identity,
                                ComposerJournal(
                                    format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                                    drafts =
                                        mapOf(
                                            ServerDraftTarget().key to
                                                EditableComposerDraft(
                                                    attachments = listOf(initial),
                                                ),
                                        ),
                                ),
                            )
                            .await()
                    }
                    val model =
                        ViewModelProvider.create(
                                viewModels,
                                viewModelFactory {
                                    initializer {
                                        ChatComposerModel(
                                            composerFixture.service,
                                            journal,
                                            composerFixture.identity,
                                            { true },
                                            {},
                                            {},
                                        )
                                    }
                                },
                            )[ChatComposerModel::class]
                    val localFile = model.attachmentFile(initial.key)
                    localFile.parentFile!!.mkdirs()
                    localFile.writeBytes(testPng)

                    val catalog = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    viewModels.put("catalog", catalog)
                    val images = catalog.inlineImages
                    var currentAttachment by mutableStateOf(initial)

                    compose.setContent {
                        CompositionLocalProvider(LocalDestinationInteractive provides true) {
                            OkouTheme {
                                ChatDraftAttachments(
                                    model,
                                    listOf(currentAttachment),
                                    emptyMap(),
                                    reselect = {},
                                    openUploaded = {},
                                    remoteImages = images,
                                    threadId = CHAT_PERSONAL,
                                    openLocalImages = { _, _ -> },
                                    restoreImage = null,
                                    onImageFocusRestored = {},
                                )
                            }
                        }
                    }

                    // Before upload completion: local AsyncImage is rendered.
                    compose
                        .onNodeWithTag("chat-draft-local-image", useUnmergedTree = true)
                        .assertExists()

                    // Upload completes (reference arrives while local staged file still exists):
                    // stays on the same local composable without switching to ChatAttachmentImage.
                    compose.runOnUiThread {
                        currentAttachment = initial.copy(reference = reference)
                    }
                    compose.waitForIdle()
                    compose
                        .onNodeWithTag("chat-draft-local-image", useUnmergedTree = true)
                        .assertExists()
                    assertEquals(0, resolveCalls.get())

                    // Restored cross-device draft (staged == false -> local == null):
                    // falls back to remote ChatAttachmentImage and loads from server.
                    compose.runOnUiThread {
                        currentAttachment = reference.restoredAttachment()
                    }
                    compose.waitUntil(5_000) {
                        compose
                            .onAllNodes(
                                hasTestTag("chat_attachment_image_content"),
                                useUnmergedTree = true,
                            )
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    assertEquals(1, resolveCalls.get())
                } finally {
                    viewModels.clear()
                    runBlocking { journal.close() }
                }
            }
        }
    }

    @Test
    fun artifactImageViewerReusesRetainedUploadedOriginalWithoutDownloading() {
        ChatListApiFixture().use { api ->
            val owners = ViewModelStore()
            val attachment =
                ChatAttachmentReference(
                    id = "viewer-img-1",
                    filename = "fullsize.png",
                    contentType = "image/png",
                    size = testPng.size.toLong(),
                )
            val staged = File(temporary.root, "staged-fullsize.png").apply { writeBytes(testPng) }
            val resolveCalls = AtomicInteger()
            val imageDownloads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                when {
                    url.encodedPath == "/api/web/file-url" &&
                        url.queryParameter("file_id") == attachment.id -> {
                        resolveCalls.incrementAndGet()
                        val signed = api.server.url("/uploaded/fullsize.png?X-Amz-Signature=sig1")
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

            try {
                runBlocking { api.service.artifacts.cacheUploadedVisual(attachment, staged) }
                assertTrue(staged.delete())

                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                val previewId = attachment.attachmentPreviewId()
                compose.runOnUiThread {
                    model.setActive(visible = true, showCatalog = false)
                    model.select(
                        previewId,
                        ArtifactItem(previewId, attachment.filename, ArtifactKind.Image, null),
                    )
                }

                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.state.value.preview?.content is ArtifactContent.OriginalImage
                    }
                }
                val original = compose.runOnIdle {
                    model.state.value.preview?.content as ArtifactContent.OriginalImage
                }
                assertEquals(testPng.toList(), original.source.file.readBytes().toList())
                assertEquals(1, resolveCalls.get())
                assertEquals(0, imageDownloads.get())
            } finally {
                compose.runOnUiThread { owners.clear() }
            }
        }
    }
}
