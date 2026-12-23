package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactSave
import ai.okou.android.artifacts.ChatArtifactSequence
import ai.okou.android.artifacts.attachRobolectricDisplay
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.rememberArtifactPreviewActions
import ai.okou.android.desc
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.node
import ai.okou.android.releaseLatches
import ai.okou.android.setOkouContent
import ai.okou.android.tag
import ai.okou.android.testPngBytes
import ai.okou.android.text
import ai.okou.android.waitExists
import ai.okou.android.waitIdle
import ai.okou.android.withViewModel
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w360dp-h800dp-mdpi",
)
internal class SentAttachmentTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val original = ChatAttachmentReference("original", "plan.v2.jpg", "image/jpeg")
    private val marked = ChatAttachmentReference("marked", "plan.v2.annotated.png", "image/png")
    private val part =
        """{"type":"file","fileId":"original","filenameSnapshot":"plan.v2.jpg","contentType":"image/jpeg","annotatedFileId":"marked"}"""
    private val requests = CopyOnWriteArrayList<String>()
    private val png by lazy { testPngBytes(24, 18, Color.BLUE) }
    private val denied = AtomicBoolean(true)

    private fun message(parts: String): HistoryMessage {
        val input =
            historyEventWire(
                type = "input.prompt",
                payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
            )
        val event = HistoryEvent.decode(input)
        return projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(event),
                    HistoryCursor(event.id, event.seqId),
                ),
            )
            .messages
            .single()
    }

    private fun withFiles(
        beforeResponse: () -> Unit = {},
        test: (ChatListApiFixture, ArtifactCatalogModel) -> Unit,
    ) {
        val bytes = png
        ChatListApiFixture().use { api ->
            api.interceptCommand { request ->
                val url = checkNotNull(request.requestUrl)
                when (url.encodedPath) {
                    "/api/web/file-url" -> {
                        val id = checkNotNull(url.queryParameter("file_id"))
                        requests += id
                        beforeResponse()
                        if (id != marked.id || denied.get()) MockResponse().setResponseCode(404)
                        else {
                            val signed = api.server.url("/files/marked.png?X-Amz-Signature=s1")
                            jsonResponse(
                                """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                            )
                        }
                    }
                    "/files/marked.png" ->
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(bytes))
                    else -> null
                }
            }
            compose.withViewModel(
                "sent attachments",
                { ArtifactCatalogModel(api.service.artifacts) { throw it } },
            ) { model ->
                test(api, model)
            }
        }
    }

    private fun actions(model: ArtifactCatalogModel, open: (ArtifactPreviewVisit) -> Unit) =
        ChatArtifactActions(
            open = { _, _ -> error("Expected a message gallery") },
            restoreKey = null,
            restored = {},
            images = model.inlineImages,
            threadId = CHAT_PERSONAL,
            openPreview = { visit, _ -> open(visit) },
        )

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
                    ComposerMessagePreview(
                        "input",
                        CHAT_PERSONAL,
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
                compose.runOnIdle {
                    row = ConversationMessage(message(part)).copy(preview = preview)
                }
                waitIdle("marked file request after replacement", 5_000) { requests.isNotEmpty() }
                fun assertNoImage() {
                    tag(content, useUnmergedTree = true).assertDoesNotExist()
                    tag("chat_attachment_local_image", useUnmergedTree = true).assertDoesNotExist()
                }
                assertNoImage()
                desc(marked.filename).assertIsDisplayed()
                release.countDown()
                waitExists(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.StateDescription,
                        "Couldn’t load image",
                    ),
                )
                assertNoImage()
                denied.set(false)
                desc(marked.filename).performClick()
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
                    row = ConversationMessage(message(part))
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

    @Test
    fun viewerReauthorizesOnlyTheMarkedPngForRetryAndExport() = withFiles { api, model ->
        attachRobolectricDisplay(compose.activity)
        val row = ConversationMessage(message(part))
        var visit by mutableStateOf<ArtifactPreviewVisit?>(null)
        val actions =
            actions(model) {
                    model.showArtifactVisit(it)
                    visit = it
                }
                .copy(images = null)
        compose.setOkouContent {
            val opened = visit
            if (opened == null) ConversationMessageRow(row, actions)
            else
                ChatArtifactSequence(
                    model,
                    opened,
                    wide = true,
                    onBack = {},
                    actions = rememberArtifactPreviewActions(),
                )
        }
        desc(marked.filename).performClick()
        waitExists(hasText("Try again"))
        val id = marked.attachmentPreviewId()
        assertNull(model.observePreview(id).value?.access?.save)
        denied.set(false)
        text("Try again").performClick()
        waitExists(hasTestTag("artifact_image_transform"), useUnmergedTree = true)
        val save = checkNotNull(model.observePreview(id).value?.access?.save)
        assertEquals(ArtifactSave(id, marked.filename, marked.contentType), save)
        val output = ByteArrayOutputStream()
        runBlocking { api.service.artifacts.save(save) { output } }
        assertArrayEquals(png, output.toByteArray())
        assertTrue(requests.size >= 3)
        assertEquals(setOf(marked.id), requests.toSet())
    }

    @Test
    fun restrictedFilesAreStaticAndAbsentFromTheGalleryBesideASameNameUpload() =
        withFiles { _, model ->
            val pdf =
                """{"type":"file","fileId":"pdf","filenameSnapshot":"report.pdf","contentType":"application/pdf"}"""
            val restricted = pdf.replace("\"pdf\"", "\"gmail_run_pdf\"")
            val image =
                """{"type":"file","fileId":"gmail_run_image","filenameSnapshot":"private.png","contentType":"image/png"}"""
            val row = ConversationMessage(message("$restricted,$image,$pdf"))
            var opened: ArtifactPreviewVisit? = null
            val actions = actions(model) { opened = it }
            compose.setOkouContent { ConversationMessageRow(row, actions) }
            val limited = hasText("This run only")
            node(hasText("report.pdf") and limited).assertIsDisplayed().assertHasNoClickAction()
            node(hasText("private.png") and limited).assertIsDisplayed().assertHasNoClickAction()
            node(hasText("report.pdf") and hasClickAction()).performClick()
            val ordinary = ChatAttachmentReference("pdf", "report.pdf", "application/pdf")
            assertEquals(
                ordinary.attachmentPreviewId(),
                checkNotNull(opened).entries.single().source,
            )
            assertTrue(requests.isEmpty())
        }
}
