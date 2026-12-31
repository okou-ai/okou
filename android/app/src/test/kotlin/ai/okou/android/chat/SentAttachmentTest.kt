package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import ai.okou.android.artifacts.ArtifactCatalogModel as CatalogModel
import ai.okou.android.chat.HistoryCheckpoint as Checkpoint
import ai.okou.android.chat.HistoryCursor as Cursor
import ai.okou.android.state.*
import android.graphics.Color
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private fun sentFileEvent(parts: String, id: String = "input", seq: Long = 1) =
    testHistoryEvent(id, seq, type = "input.prompt", payload = promptPartsPayload(parts))

private fun pdfPart(id: String) =
    """{"type":"file","fileId":"$id","filenameSnapshot":"report.pdf","contentType":"application/pdf"}"""

internal class SentAttachmentSharingTest {
    @Test
    fun invalidAnnotatedPartCannotExposeOrShareTheOriginal() {
        for (invalid in listOf("null", "123", "\"\"", "\"original\"", "\"ORIGINAL\"")) {
            val file =
                """{"type":"file","fileId":"original","filenameSnapshot":"photo.png","contentType":"image/png","annotatedFileId":$invalid}"""
            val document = Json.parseToJsonElement("""{"version":1,"parts":[$file]}""")
            val block = projectUserMessageBlocks(document).single()
            assertEquals("photo.png", block.title)
            assertNull(block.attachment)
            val input = sentFileEvent("""{"type":"text","text":"Review"},$file""")
            val checkpoint = Checkpoint(CHAT_PERSONAL, listOf(input), Cursor(input.id, input.seqId))
            val history = projectHistory(checkpoint)
            assertTrue(conversationShareRows(history).isEmpty())
        }
    }

    @Test
    fun sharingSkipsEventsThatWouldRepublishRunFilesButKeepsSameNameUploads() {
        val restricted =
            sentFileEvent(
                """${pdfPart("gmail_run_pdf")},{"type":"text","text":"Private"}""",
                id = "restricted",
            )
        val ordinary = sentFileEvent(pdfPart("pdf"), id = "ordinary", seq = 2)
        val checkpoint =
            Checkpoint(CHAT_PERSONAL, listOf(restricted, ordinary), Cursor(ordinary.id, 2))
        val history = projectHistory(checkpoint)
        val file = history.messages.first().blocks.first()
        assertEquals("report.pdf", file.title)
        assertTrue(file.runOnly)
        assertNull(file.attachment)
        assertEquals("", file.text)
        assertEquals(listOf("ordinary"), conversationShareRows(history).map { it.message.id })
    }
}

@Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi")
internal class SentAttachmentTest : ActivityFileFixture() {
    private val original = ChatAttachmentReference("original", "plan.v2.jpg", "image/jpeg")
    private val marked = ChatAttachmentReference("marked", "plan.v2.annotated.png", "image/png")
    private val part =
        """{"type":"file","fileId":"original","filenameSnapshot":"plan.v2.jpg","contentType":"image/jpeg","annotatedFileId":"marked"}"""
    private val renderedPart =
        """{"type":"file","fileId":"marked","filenameSnapshot":"plan.v2.annotated.png","contentType":"image/png"}"""
    private val requests = CopyOnWriteArrayList<String>()
    private val png by lazy { testPngBytes(24, 18, Color.BLUE) }
    private val denied = AtomicBoolean(true)

    private fun message(parts: String): HistoryMessage {
        val event = sentFileEvent(parts)
        val checkpoint = Checkpoint(CHAT_PERSONAL, listOf(event), Cursor(event.id, event.seqId))
        return projectHistory(checkpoint).messages.single()
    }

    private fun withFiles(
        beforeResponse: () -> Unit = {},
        missingCover: Boolean = false,
        contentType: String = "image/png",
        bytes: ByteArray = png,
        test: ComposeTestModels.(ChatListApiFixture, CatalogModel) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            api.interceptCommand { request ->
                val url = checkNotNull(request.requestUrl)
                when (url.encodedPath) {
                    "/api/web/file-url" -> {
                        val id = checkNotNull(url.queryParameter("file_id"))
                        requests += id
                        beforeResponse()
                        if ((id != marked.id && id != "neighbor") || denied.get())
                            MockResponse().setResponseCode(404)
                        else {
                            val signed = api.server.url("/files/$id?X-Amz-Signature=s1")
                            val cover =
                                if (
                                    missingCover &&
                                        id == marked.id &&
                                        requests.count { it == id } == 1
                                )
                                    "\"${api.server.url("/files/missing.png?X-Amz-Signature=s1")}\""
                                else "null"
                            """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":$cover,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}"""
                                .toJsonResponse()
                        }
                    }
                    "/files/missing.png" -> MockResponse().setResponseCode(404)
                    "/files/neighbor",
                    "/files/marked" ->
                        MockResponse()
                            .setHeader("Content-Type", contentType)
                            .setBody(Buffer().write(bytes))
                    else -> null
                }
            }
            compose.withViewModels("sent attachments") { models ->
                val model =
                    models.create("chat") { CatalogModel(api.service.artifacts) { throw it } }
                models.test(api, model)
            }
        }
    }

    private fun actions(model: CatalogModel, open: (ArtifactPreviewVisit) -> Unit) =
        ChatArtifactActions(
                open = { _, _ -> error("Expected a message gallery") },
                restoreKey = null,
                restored = {},
                images = model.inlineImages,
                threadId = CHAT_PERSONAL,
                openPreview = { visit, _ -> open(visit) },
            )
            .toConversationPresentation()

    @Test
    fun originalInMemoryAndOnDiskIsNeverReusedOnReplacementFailureRetryOrReopen() {
        val release = CountDownLatch(1)
        releaseLatches(release) {
            withFiles(beforeResponse = { check(release.await(10, TimeUnit.SECONDS)) }) { api, model
                ->
                val staged =
                    temporary.newFile(original.filename).apply {
                        writeBytes(testPngBytes(24, 18, Color.RED))
                    }
                runBlocking { api.service.artifacts.cacheUploadedVisual(original, staged) }
                val preview =
                    ConversationLocalMessage(
                        "input",
                        "",
                        attachmentFiles = mapOf(original.id to staged),
                    )
                var row by
                    mutableStateOf<ConversationMessage?>(
                        ConversationMessage(
                                message(part.replace(""","annotatedFileId":"marked"""", "")),
                            )
                            .copy(preview = preview),
                    )
                var opened: ArtifactPreviewVisit? = null
                val actions = actions(model) { opened = it }
                compose.setOkouContent { row?.let { ConversationMessageRow(it, actions) } }
                val content = "chat_attachment_image_content"
                waitExists(hasTestTag(content), useUnmergedTree = true)
                onIdle { row = ConversationMessage(message(part)).copy(preview = preview) }
                waitIdle("marked file request after replacement", 5_000) { requests.isNotEmpty() }
                fun assertNoImage() {
                    tag(content, useUnmergedTree = true).assertDoesNotExist()
                    tag("chat_attachment_local_image", useUnmergedTree = true).assertDoesNotExist()
                }
                assertNoImage()
                desc(marked.filename).assertIsDisplayed()
                release.countDown()
                val matcher =
                    Matcher.expectValue(SemanticsProperties.StateDescription, "Couldn’t load image")
                waitExists(matcher)
                assertNoImage()
                denied.set(false)
                desc("Try again").performClick()
                waitExists(hasTestTag(content), useUnmergedTree = true)
                assertNull(opened)
                desc(marked.filename).performClick()
                val target = checkNotNull(opened).entries.single()
                assertEquals(marked.attachmentPreviewId(), target.source)
                assertNull(target.localFile)
                compose.runOnIdle { row = null }
                tag("chat-message-attachments").assertDoesNotExist()
                val beforeReopen = requests.size
                compose.runOnIdle {
                    model.inlineImages.revisit(CHAT_PERSONAL)
                    row = ConversationMessage(message(renderedPart))
                }
                waitIdle("marked file reauthorization on reopen", 5_000) {
                    requests.size > beforeReopen
                }
                waitExists(hasTestTag(content), useUnmergedTree = true)
                assertTrue(beforeReopen >= 2)
                assertEquals(setOf(marked.id), requests.toSet())
            }
        }
    }

    private fun showGallery(
        model: CatalogModel,
        parts: String,
        wide: Boolean,
        preview: ConversationLocalMessage? = null,
    ) {
        attachRobolectricDisplay(compose.activity)
        denied.set(false)
        val row = ConversationMessage(message(parts)).copy(preview = preview)
        val actions = actions(model) { model.showArtifactVisit(it) }
        compose.setOkouContent {
            val opened = model.previewVisit
            if (opened == null) ConversationMessageRow(row, actions)
            else
                ChatArtifactSequence(
                    model,
                    opened,
                    wide = wide,
                    onBack = { model.showArtifactVisit(null) },
                    actions = rememberArtifactPreviewActions(),
                )
        }
    }

    @Test
    fun deniedPendingImageWaitsForFreshAccessInBothViewerAndBubble() {
        val viewer = CountDownLatch(1)
        val tile = CountDownLatch(1)
        releaseLatches(viewer, tile) {
            withFiles(
                beforeResponse = {
                    when (requests.size) {
                        2 -> check(viewer.await(10, TimeUnit.SECONDS))
                        3 -> check(tile.await(10, TimeUnit.SECONDS))
                        else -> Unit
                    }
                },
            ) { api, model ->
                val staged = temporary.newFile(marked.filename).apply { writeBytes(png) }
                runBlocking { api.service.artifacts.cacheUploadedVisual(marked, staged) }
                val pending =
                    ConversationLocalMessage(
                        "input",
                        "",
                        sending = true,
                        attachments = listOf(marked),
                        attachmentFiles = mapOf(marked.id to staged),
                    )
                showGallery(model, renderedPart, wide = false, preview = pending)
                val content = "chat_attachment_image_content"
                waitExists(hasTestTag(content), useUnmergedTree = true)
                assertTrue(requests.isEmpty())

                denied.set(true)
                desc(marked.filename).performClick()
                awaitLabel("Try again").performClick()
                waitExists(hasTestTag("artifact_image_loading_skeleton"), useUnmergedTree = true)
                tag("artifact_image_transform", useUnmergedTree = true).assertDoesNotExist()
                assertNull(model.observePreview(marked.attachmentPreviewId()).value?.access)
                viewer.signalAndAwait { waitExists(hasText("Try again")) }
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

                waitExists(hasContentDescription("Try again"))
                denied.set(false)
                desc("Try again").performClick()
                waitIdle("pending thumbnail authorization", 5_000) { requests.size >= 3 }
                tag(content, useUnmergedTree = true).assertDoesNotExist()
                tag("chat_attachment_local_image", useUnmergedTree = true).assertDoesNotExist()
                tile.signalAndAwait { waitExists(hasTestTag(content), useUnmergedTree = true) }
                assertEquals(List(3) { marked.id }, requests.toList())
            }
        }
    }
}
