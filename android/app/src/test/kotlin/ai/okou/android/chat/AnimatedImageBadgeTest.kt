package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import ai.okou.android.designsystem.foundations.OkouControl
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import coil3.*
import coil3.request.*
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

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

    private fun setInteractiveContent(
        interactive: () -> Boolean = { true },
        content: @Composable () -> Unit,
    ) = compose.setOkouContent {
        CompositionLocalProvider(LocalDestinationInteractive provides interactive()) { content() }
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
}
