package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeTestModels
import ai.okou.android.OkouTheme
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactSave
import ai.okou.android.artifacts.ChatArtifactLinkPreview
import ai.okou.android.artifacts.ChatArtifactSequence
import ai.okou.android.artifacts.attachRobolectricDisplay
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.rememberArtifactPreviewActions
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.jsonResponse
import ai.okou.android.releaseLatches
import ai.okou.android.setOkouContent
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.rememberWorkspaceNavigation
import ai.okou.android.testHistoryEvent
import ai.okou.android.testPngBytes
import ai.okou.android.withKeyboardInput
import ai.okou.android.withViewModels
import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeLeft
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
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private fun sentFileEvent(parts: String, id: String = "input", seq: Long = 1) =
    testHistoryEvent(
        id,
        seq,
        type = "input.prompt",
        payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
    )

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
        missingCover: Boolean = false,
        contentType: String = "image/png",
        bytes: ByteArray = png,
        test: ComposeTestModels.(ChatListApiFixture, ArtifactCatalogModel) -> Unit,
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
                            jsonResponse(
                                """{"url":"$signed","downloadUrl":"$signed","previewImageUrl":$cover,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                            )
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

    @Test
    fun keyboardRetryReturnsFocusToTheImageWithoutOpeningIt() = compose.withKeyboardInput {
        withFiles { _, model ->
            val row = ConversationMessage(message(part))
            val actions = actions(model) { error("Retry opened the viewer") }
            compose.setOkouContent { ConversationMessageRow(row, actions) }
            waitDesc("Try again")
            val retry = desc("Try again")
            retry.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            denied.set(false)
            retry.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            waitExists(hasTestTag("chat_attachment_image_content"), useUnmergedTree = true)
            retry.assertDoesNotExist()
            desc(marked.filename).assertIsFocused()
            assertEquals(listOf(marked.id, marked.id), requests.toList())
        }
    }

    @Test
    fun keyboardReturnKeepsFocusOnTheMessageWhenOnlyTheFilenameRemains() =
        compose.withKeyboardInput {
            withFiles { _, model ->
                denied.set(false)
                var row by mutableStateOf(ConversationMessage(message(part)))
                var openedKey: String? = null
                var restoreKey by mutableStateOf<String?>(null)
                compose.setOkouContent {
                    ConversationMessageRow(
                        row,
                        ChatArtifactActions(
                            open = { _, key -> openedKey = key },
                            restoreKey = restoreKey,
                            restored = { restoreKey = null },
                            images = model.inlineImages,
                            threadId = CHAT_PERSONAL,
                        ),
                    )
                }
                waitExists(hasTestTag("chat_attachment_image_content"), useUnmergedTree = true)
                val tile = desc(marked.filename)
                tile.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                tile.performKeyInput { pressKey(Key.Enter) }
                compose.runOnIdle {
                    row = ConversationMessage(message(part.replace("\"marked\"", "null")))
                    restoreKey = checkNotNull(openedKey)
                }
                text(original.filename).assertHasNoClickAction()
                compose.waitForIdle()
                assertNull(restoreKey)
                tag("message_body_${row.message.id}", useUnmergedTree = true).assertIsFocused()
                assertEquals(listOf(marked.id), requests.toList())
            }
        }

    private fun showGallery(
        model: ArtifactCatalogModel,
        parts: String,
        wide: Boolean,
        preview: ComposerMessagePreview? = null,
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
    fun pagingToAnImageWithAMissingCoverRepairsOnlyItsThumbnailOnBack() =
        withFiles(missingCover = true) { _, model ->
            val neighbor =
                """{"type":"file","fileId":"neighbor","filenameSnapshot":"first.png","contentType":"image/png"}"""
            val copy = marked.copy(filename = "invoice.png")
            showGallery(
                model,
                "$neighbor,${renderedPart.replace(marked.filename, copy.filename)}",
                wide = false,
            )
            fun tile(name: String) =
                hasTestTag("chat_attachment_image_content") and
                    hasAnyAncestor(hasContentDescription(name))
            waitExists(tile("first.png"), useUnmergedTree = true)
            // Two pictures stand in one stack, which is one control: no tile has its own retry.
            val failed =
                hasContentDescription(copy.filename) and
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.StateDescription,
                        compose.activity.getString(MediaR.string.artifact_image_load_failed),
                    )
            waitExists(failed, useUnmergedTree = true)
            desc("Try again", useUnmergedTree = true).assertDoesNotExist()
            val source = copy.attachmentPreviewId()
            assertTrue(source !in model.inlineImages.unavailableSources(CHAT_PERSONAL))
            tag("chat-attachment-stack").performClick()
            val image = hasTestTag("artifact_image_transform")
            waitExists(image and hasContentDescription("first.png"), useUnmergedTree = true)
            tag("image_viewer_pager").performTouchInput { swipeLeft() }
            waitExists(image and hasContentDescription(copy.filename), useUnmergedTree = true)
            waitIdle("selected image decoded") {
                val content = model.observePreview(source).value?.content
                model.previewVisit?.selectedIndex == 1 &&
                    (content as? ArtifactContent.OriginalImage)?.fallback != null
            }
            val beforeBack = requests.toList()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            waitExists(tile(copy.filename), useUnmergedTree = true)
            waitExists(tile("first.png"), useUnmergedTree = true)
            node(failed, useUnmergedTree = true).assertDoesNotExist()
            assertEquals(listOf(copy.id), requests.drop(beforeBack.size))
            assertEquals(setOf("neighbor", copy.id), requests.toSet())
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun openingAnimatedGifRepairsItsFailedThumbnail() =
        checkThumbnailRecovery("loop.gif", "image/gif", testAnimatedGifBytes())

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun openingSvgRepairsItsFailedThumbnail() =
        checkThumbnailRecovery(
            "diagram.svg",
            "image/svg+xml",
            """<svg xmlns="http://www.w3.org/2000/svg" width="48" height="36"><rect width="48" height="36" fill="blue"/></svg>"""
                .toByteArray(),
        )

    private fun checkThumbnailRecovery(name: String, type: String, bytes: ByteArray) =
        withFiles(missingCover = true, contentType = type, bytes = bytes) { _, model ->
            val file =
                """{"type":"file","fileId":"${marked.id}","filenameSnapshot":"$name","contentType":"$type"}"""
            showGallery(model, file, wide = false)
            waitDesc("Try again")
            // The center of the tile retries the thumbnail. Tap beside it to open the viewer.
            desc(name).performTouchInput { click(percentOffset(.2f, .5f)) }
            waitExists(
                hasTestTag("artifact_image_transform") and hasContentDescription(name),
                useUnmergedTree = true,
            )
            val beforeBack = requests.size
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            waitExists(hasTestTag("chat_attachment_image_content"), useUnmergedTree = true)
            desc("Try again").assertDoesNotExist()
            assertEquals(listOf(marked.id), requests.drop(beforeBack))
            assertEquals(setOf(marked.id), requests.toSet())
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
                    ComposerMessagePreview(
                        "input",
                        CHAT_PERSONAL,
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
                waitExists(hasText("Try again"))
                text("Try again").performClick()
                waitExists(hasTestTag("artifact_image_loading_skeleton"), useUnmergedTree = true)
                tag("artifact_image_transform", useUnmergedTree = true).assertDoesNotExist()
                assertNull(model.observePreview(marked.attachmentPreviewId()).value?.access)
                viewer.countDown()
                waitExists(hasText("Try again"))
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

                waitExists(hasContentDescription("Try again"))
                denied.set(false)
                desc("Try again").performClick()
                waitIdle("pending thumbnail authorization", 5_000) { requests.size >= 3 }
                tag(content, useUnmergedTree = true).assertDoesNotExist()
                tag("chat_attachment_local_image", useUnmergedTree = true).assertDoesNotExist()
                tile.countDown()
                waitExists(hasTestTag(content), useUnmergedTree = true)
                assertEquals(List(3) { marked.id }, requests.toList())
            }
        }
    }

    @Test
    fun viewerRetryRestoresTheMarkedPngForExportAndReturnToChat() = withFiles { api, model ->
        showGallery(model, part, wide = true)
        val thumbnail = hasTestTag("chat_attachment_image_content")
        waitExists(thumbnail, useUnmergedTree = true)
        denied.set(true)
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
        val beforeBack = requests.size
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitExists(thumbnail, useUnmergedTree = true)
        assertTrue(beforeBack >= 4)
        assertTrue(requests.size > beforeBack)
        assertEquals(setOf(marked.id), requests.toSet())
    }

    @Test
    fun restoredLinkRetriesOnlyTheMarkedImageWithoutTheOriginalGallery() = withFiles { api, first ->
        attachRobolectricDisplay(compose.activity)
        val row = ConversationMessage(message(renderedPart))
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
