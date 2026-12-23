package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.ComposeTestModels
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactSave
import ai.okou.android.artifacts.ChatArtifactLinkPreview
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
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.rememberWorkspaceNavigation
import ai.okou.android.tag
import ai.okou.android.testPngBytes
import ai.okou.android.text
import ai.okou.android.waitExists
import ai.okou.android.waitIdle
import ai.okou.android.withViewModels
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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

private fun sentFileEvent(parts: String, id: String = "input", seq: Long = 1) =
    HistoryEvent.decode(
        historyEventWire(
            id,
            seq,
            type = "input.prompt",
            payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
        ),
    )

private fun pdfPart(id: String) =
    """{"type":"file","fileId":"$id","filenameSnapshot":"report.pdf","contentType":"application/pdf"}"""

internal class SentAttachmentSharingTest {
    @Test
    fun invalidAnnotatedPartCannotReintroduceOrShareTheStagedOriginal() {
        val upload = ChatAttachmentReference("original", "photo.png", "image/png")
        for (invalid in listOf("null", "123", "\"\"", "\"original\"", "\"ORIGINAL\"")) {
            val file =
                """{"type":"file","fileId":"original","filenameSnapshot":"photo.png","contentType":"image/png","annotatedFileId":$invalid}"""
            val document = Json.parseToJsonElement("""{"version":1,"parts":[$file]}""")
            val block = projectUserMessageBlocks(document, listOf(upload)).single()
            assertEquals(upload.filename, block.title)
            assertNull(block.displayAttachment)
            val input = sentFileEvent("""{"type":"text","text":"Review"},$file""")
            val history =
                projectHistory(
                    HistoryCheckpoint(
                        CHAT_PERSONAL,
                        listOf(input),
                        HistoryCursor(input.id, input.seqId),
                    ),
                )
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
        val history =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(restricted, ordinary),
                    HistoryCursor(ordinary.id, 2),
                ),
            )
        assertEquals(listOf("ordinary"), conversationShareRows(history).map { it.message.id })
    }
}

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
        val event = sentFileEvent(parts)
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
        test: ComposeTestModels.(ChatListApiFixture, ArtifactCatalogModel) -> Unit,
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
            compose.withViewModels("sent attachments") { models ->
                val model =
                    models.create("chat") {
                        ArtifactCatalogModel(api.service.artifacts) { throw it }
                    }
                models.test(api, model)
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
                assertEquals(marked.attachmentPreviewId(annotated = true), target.source)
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
    fun viewerRetryRestoresTheMarkedPngForExportAndReturnToChat() = withFiles { api, model ->
        attachRobolectricDisplay(compose.activity)
        denied.set(false)
        val row = ConversationMessage(message(part))
        var visit by mutableStateOf<ArtifactPreviewVisit?>(null)
        val actions =
            actions(model) {
                model.showArtifactVisit(it)
                visit = it
            }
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
        val thumbnail = hasTestTag("chat_attachment_image_content")
        waitExists(thumbnail, useUnmergedTree = true)
        denied.set(true)
        desc(marked.filename).performClick()
        waitExists(hasText("Try again"))
        val id = marked.attachmentPreviewId(annotated = true)
        assertNull(model.observePreview(id).value?.access?.save)
        denied.set(false)
        text("Try again").performClick()
        waitExists(hasTestTag("artifact_image_transform"), useUnmergedTree = true)
        val save = checkNotNull(model.observePreview(id).value?.access?.save)
        assertEquals(ArtifactSave(id, marked.filename, marked.contentType), save)
        val output = ByteArrayOutputStream()
        runBlocking { api.service.artifacts.save(save) { output } }
        assertArrayEquals(png, output.toByteArray())
        val beforeBack = requests.size
        compose.runOnIdle {
            model.showArtifactVisit(null)
            visit = null
        }
        waitExists(thumbnail, useUnmergedTree = true)
        assertTrue(beforeBack >= 4)
        assertTrue(requests.size > beforeBack)
        assertEquals(setOf(marked.id), requests.toSet())
    }

    @Test
    fun restoredLinkRetriesOnlyTheMarkedImageWithoutTheOriginalGallery() = withFiles { api, first ->
        attachRobolectricDisplay(compose.activity)
        val row = ConversationMessage(message(part))
        val restoration = StateRestorationTester(compose)
        val restored =
            create("restored") { ArtifactCatalogModel(api.service.artifacts) { throw it } }
        var next = first
        denied.set(false)
        restoration.setContent {
            val model = remember { next }
            var navigation by rememberWorkspaceNavigation(WorkspaceTarget.Chat(CHAT_PERSONAL))
            val link = navigation.chatArtifactLink
            val visit = model.previewVisit
            OkouTheme(false) {
                when {
                    link == null ->
                        ConversationMessageRow(
                            row,
                            actions(model) {
                                model.showArtifactVisit(it)
                                navigation = navigation.copy(chatArtifactLink = it.initialLink)
                            },
                        )
                    visit != null ->
                        ChatArtifactSequence(
                            model,
                            visit,
                            false,
                            {},
                            rememberArtifactPreviewActions(),
                        )
                    else ->
                        ChatArtifactLinkPreview(
                            model,
                            link,
                            wide = false,
                            onClose = { navigation = navigation.copy(chatArtifactLink = null) },
                            actions = rememberArtifactPreviewActions(),
                            threadId = CHAT_PERSONAL,
                        )
                }
            }
        }
        waitExists(hasTestTag("chat_attachment_image_content"), useUnmergedTree = true)
        desc(marked.filename).performClick()
        val image = hasTestTag("artifact_image_transform")
        waitExists(image, useUnmergedTree = true)
        val beforeRestore = requests.size
        denied.set(true)
        next = restored
        restoration.emulateSavedInstanceStateRestore()
        waitExists(hasText("Try again"))
        assertTrue(requests.size > beforeRestore)
        val beforeRetry = requests.size
        denied.set(false)
        text("Try again").performClick()
        waitExists(image, useUnmergedTree = true)
        assertTrue(requests.size > beforeRetry)
        val beforeBack = requests.size
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitExists(hasTestTag("chat_attachment_image_content"), useUnmergedTree = true)
        assertTrue(requests.size > beforeBack)
        assertEquals(setOf(marked.id), requests.toSet())
    }

    @Test
    fun restrictedFilesAreStaticAndAbsentFromTheGalleryBesideASameNameUpload() =
        withFiles { _, model ->
            val pdf = pdfPart("pdf")
            val restricted = pdfPart("gmail_run_pdf")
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
