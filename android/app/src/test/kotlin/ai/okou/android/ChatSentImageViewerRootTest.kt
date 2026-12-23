package ai.okou.android

import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.TextDisposition
import ai.okou.android.core.ui.R as UiR
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeLeft
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ChatSentImageViewerRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun startsAtTheTappedImageAndReturnsToItsMessageAfterPaging() {
        val fixture = openConversation()
        compose.onNodeWithContentDescription(fixture.second).performClick()
        awaitImage(fixture.second)
        val scope = compose.onNodeWithTag("artifact_preview_title")
        scope.assertTextEquals(fixture.second)
        waitUntilMainIdle(10_000) { fixture.originalReads.contains(fixture.second) }
        assertEquals(listOf(fixture.second), fixture.originalReads.toList())

        compose.activityRule.scenario.recreate()
        awaitImage(fixture.second)
        compose.onNodeWithTag("artifact_image_transform").performKeyInput {
            pressKey(Key.DirectionLeft)
        }
        awaitImage(fixture.first)
        scope.assertTextEquals(fixture.first)
        try {
            compose.waitUntil(10_000) {
                val preview = compose.runOnIdle { selectedAttachment() }
                preview?.item?.title == fixture.first &&
                    preview.access != null &&
                    preview.problem == null &&
                    (preview.content is ArtifactContent.OriginalImage ||
                        preview.content is ArtifactContent.Image)
            }
        } catch (failure: ComposeTimeoutException) {
            val previewSummary = runCatching {
                val preview = compose.runOnIdle { selectedAttachment() }
                "${preview?.problem} ${preview?.content?.javaClass?.simpleName}"
            }
                .getOrElse { error ->
                    "diagnosticError=${error.javaClass.simpleName}: ${error.message}"
                }
            throw AssertionError(
                "Requests: ${fixture.resolves}; originals: ${fixture.originalReads}; " +
                    "preview: $previewSummary",
                failure,
            )
        }

        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitText(fixture.prompt)
        compose.onNodeWithContentDescription(fixture.second).assertIsDisplayed()
        compose.onNodeWithText("Notes.txt").assertIsDisplayed()
    }

    @Test
    fun dragKeepsTheCurrentPageUntilSettledAndKeyboardCanLeaveARevokedItem() {
        val fixture = openConversation()
        compose.onNodeWithContentDescription(fixture.first).performClick()
        awaitImage(fixture.first)
        fixture.denied = fixture.second
        val pager = compose.onNodeWithTag("image_viewer_pager")
        pager.performTouchInput {
            down(center)
            moveBy(Offset(-width * .35f, 0f))
        }
        awaitImage(fixture.first)
        assertTrue(fixture.second !in fixture.originalReads)
        pager.performTouchInput {
            moveBy(Offset(-width * .40f, 0f))
            up()
        }
        awaitText("Image unavailable")
        compose.waitUntilExactlyOneExists(
            hasImageAction("Previous item") and hasImageAction("Next item"),
            8_000,
        )
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNodeWithContentDescription("Image actions").assertDoesNotExist()
        assertTrue(fixture.second !in fixture.originalReads)

        pager.performKeyInput { pressKey(Key.DirectionLeft) }
        awaitImage(fixture.first)
    }

    @Test
    fun plusZoomsTheFocusedImageFromFit() {
        val fixture = openConversation()
        // Keep the thumbnail in place throughout the keyboard interaction.
        val releaseOriginal = CountDownLatch(1)
        fixture.beforeOriginal = { releaseOriginal.await() }
        releaseLatches(releaseOriginal) {
            compose.onNodeWithContentDescription(fixture.first).performClick()
            val image =
                hasTestTag("artifact_image_transform") and hasContentDescription(fixture.first)
            val fitImage = hasImageAction("Fit image")
            val readyImage = image and isFocused() and hasImageAction("Zoom in") and !fitImage
            compose.waitUntilExactlyOneExists(readyImage, 5_000)

            compose.onNode(readyImage).performKeyInput { pressKey(Key.Plus) }

            compose.waitUntilExactlyOneExists(image and fitImage, 5_000)
        }
    }

    @Test
    fun shareThatLosesAccessToAZoomedImageLeavesTheGroupNavigable() {
        val fixture = openConversation()
        val releaseOriginal = CountDownLatch(1)
        fixture.beforeOriginal = { filename ->
            if (filename == fixture.first) releaseOriginal.await()
        }
        releaseLatches(releaseOriginal) {
            // A decoded original can replace the thumbnail and reset zoom during setup.
            compose.onNodeWithContentDescription(fixture.first).performClick()
            val image =
                hasTestTag("artifact_image_transform") and hasContentDescription(fixture.first)
            val canZoom = image and hasImageAction("Zoom in")
            compose.waitUntilExactlyOneExists(canZoom, 5_000)
            val zoom =
                compose
                    .onNode(canZoom)
                    .fetchSemanticsNode()
                    .config[SemanticsActions.CustomActions]
                    .single { it.label == "Zoom in" }
            compose.runOnIdle { assertTrue(zoom.action()) }
            compose.waitUntilExactlyOneExists(image and hasImageAction("Fit image"), 5_000)
            compose.waitUntilExactlyOneExists(hasContentDescription("Share image"), 10_000)

            fixture.denied = fixture.first
            compose.onNodeWithContentDescription("Share image").performClick()
            awaitText("Couldn’t share this file.")
            awaitText("Image unavailable")
            compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
            compose.onNodeWithContentDescription("Image actions").assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }

        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
        awaitImage(fixture.second)
    }

    @Test
    fun deniedDownloadKeepsAnAuthorizedChatImageVisible() {
        val fixture = openConversation()
        val releaseOriginal = CountDownLatch(1)
        fixture.beforeOriginal = { filename ->
            if (filename == fixture.first) releaseOriginal.await()
        }
        releaseLatches(releaseOriginal) {
            compose.onNodeWithContentDescription(fixture.first).performClick()
            awaitImage(fixture.first)
            compose.waitUntilExactlyOneExists(hasContentDescription("Share image"), 10_000)

            fixture.downloadDenied = fixture.first
            compose.onNodeWithContentDescription("Share image").performClick()
            awaitText("Couldn’t share this file.")
            compose.waitUntilDoesNotExist(hasContentDescription("Image actions"), 10_000)
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                selectedAttachment()?.content is ArtifactContent.OriginalImage
            }
        }
        compose.runOnIdle { assertNull(selectedAttachment()?.access?.save) }
        awaitImage(fixture.first)
        compose.waitUntilExactlyOneExists(hasContentDescription("Image actions"), 10_000)
        compose.onNodeWithContentDescription("Image actions").performClick()
        compose.onNodeWithContentDescription("Share image").assertDoesNotExist()
        compose.onNodeWithText("Save image").assertDoesNotExist()
        compose.onNodeWithText("Open with").assertDoesNotExist()
        compose.onNodeWithText("Image details").performClick()
        awaitText("Original resolution")
        compose.onNodeWithText("PNG").assertIsDisplayed()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    private fun selectedAttachment() =
        ready.chatArtifacts.run {
            val visit = checkNotNull(previewVisit)
            observePreview(visit.entries[visit.selectedIndex].source).value
        }

    private fun openConversation(): ChatImageGalleryFixture {
        val fixture = ChatImageGalleryFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText(fixture.prompt)
        return fixture
    }

    private fun awaitImage(filename: String) =
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription(filename),
            10_000,
        )

    private fun hasImageAction(label: String) =
        SemanticsMatcher("has image action '$label'") { node ->
            node.config.getOrNull(SemanticsActions.CustomActions)?.any { it.label == label } == true
        }
}

internal fun samplePngBytes(): ByteArray =
    Base64.getDecoder()
        .decode(
            "iVBORw0KGgoAAAANSUhEUgAAAEAAAAAwCAIAAAAuKetIAAAAZElEQVR4nO3PUQkAIBTAwBfMsBaxmyH8OITBAtxm7fN1wwUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY0oAUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY8dgGMXi0e63sIfgAAAABJRU5ErkJggg==",
        )

abstract class PendingChatAttachmentApplication(private val tempPrefix: String) :
    ChatListApplication() {
    protected lateinit var directory: File
    protected lateinit var store: ComposerJournalStore
    internal val pending = CountDownLatch(1)
    internal val accept = CountDownLatch(1)
    protected val identity =
        WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "session-a", "org-a")

    protected abstract fun seedPendingAttachments()

    protected open fun handleExtraCommand(request: RecordedRequest): MockResponse? = null

    protected open fun buildAcceptedHistory(event: String, message: JsonElement): List<String> =
        listOf(
            historyEventWire(
                event,
                40,
                type = "input.prompt",
                payload = """{"userMessage":$message}""",
            ),
            historyEventWire(type = "run.completed", payload = "null"),
        )

    protected open fun deleteStagedFiles() = Unit

    override fun onCreate() {
        super.onCreate()
        composerService = fixture.service
        directory = Files.createTempDirectory(cacheDir.toPath(), tempPrefix).toFile()
        store = ComposerJournalStore(this, directory)
        journalStore = store
        seedPendingAttachments()
        val previous = fixture.commandResponse
        fixture.commandResponse = { request ->
            handleExtraCommand(request)
                ?: if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events"
                ) {
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    val event = body.getValue("clientEventId").jsonPrimitive.content
                    val message = body.getValue("userMessage")
                    pending.countDown()
                    check(accept.await(10, TimeUnit.SECONDS))
                    fixture.setHistoryEvents(CHAT_PERSONAL, buildAcceptedHistory(event, message))
                    jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
                        .setResponseCode(201)
                } else {
                    previous(request)
                }
        }
    }

    internal fun closeJournal() {
        runBlocking { store.close() }
        deleteStagedFiles()
        check(directory.deleteRecursively())
    }
}

class ChatPendingImageApplication : PendingChatAttachmentApplication("pending-gallery-") {
    internal lateinit var gallery: ChatImageGalleryFixture
    private lateinit var stagedKeys: List<String>

    override fun seedPendingAttachments() {
        // The pending draft needs encoded image bytes before the activity starts.
        gallery = ChatImageGalleryFixture(fixture, samplePngBytes())
        gallery.install(includeHistory = false)
        stagedKeys = runBlocking {
            gallery.seedDraft(store, identity, "thread:$CHAT_PERSONAL", uploaded = true)
        }
    }

    override fun buildAcceptedHistory(event: String, message: JsonElement): List<String> {
        val run = "51475000-0000-4000-8000-000000000006"
        return listOf(
            historyEventWire(
                event,
                40,
                type = "input.prompt",
                payload = """{"userMessage":$message}""",
                run = run,
            ),
            historyEventWire(
                id = "51475000-0000-4000-8000-000000000007",
                seq = 41,
                type = "run.completed",
                payload = "null",
                run = run,
            ),
        )
    }

    override fun deleteStagedFiles() {
        stagedKeys.forEach { store.attachmentDirectory(identity).resolve(it).delete() }
    }
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ChatPendingImageApplication::class,
)
internal class ChatPendingImageViewerRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun startingShareCancelsPendingDraftImagePreview() {
        val pendingApp = app as ChatPendingImageApplication
        val gallery = pendingApp.gallery
        val thumbnail =
            hasContentDescription(gallery.first) and
                hasAnyAncestor(hasTestTag("chat-draft-attachments"))
        try {
            app.responseGate.countDown()
            awaitText("Personal chat")
            compose.onNodeWithText("Personal chat").performClick()
            compose.waitUntilExactlyOneExists(thumbnail, 10_000)
            compose.waitUntil(10_000) {
                compose.runOnIdle { ready.chats.canShareConversation(CHAT_PERSONAL) }
            }

            // Select Share before the pending thumbnail tap can start its file lookup.
            compose.onNode(thumbnail).performSemanticsAction(SemanticsActions.OnClick) { click ->
                assertTrue(click())
                assertTrue(ready.chats.shareConversation(CHAT_PERSONAL))
            }
            awaitText("0 selected")
            compose.runOnIdle { assertNull(ready.composer.draftPreviewVisit) }

            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntilExactlyOneExists(thumbnail, 10_000)
            compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
            compose.onNode(thumbnail).performClick()
            compose.waitUntilExactlyOneExists(
                hasTestTag("artifact_image_transform") and hasContentDescription(gallery.first),
                10_000,
            )
            compose.onNodeWithTag("artifact_preview_title").assertTextEquals(gallery.first)
        } finally {
            pendingApp.accept.countDown()
            compose.runOnIdle { compose.activity.viewModelStore.clear() }
            pendingApp.closeJournal()
        }
    }

    @Test
    fun opensThePendingLocalImageAndKeepsItsPageWhenHistoryConfirmsTheSend() {
        val pendingApp = app as ChatPendingImageApplication
        val gallery = pendingApp.gallery
        val finishOriginal = CountDownLatch(1)
        gallery.beforeOriginal = { check(finishOriginal.await(10, TimeUnit.SECONDS)) }
        try {
            app.responseGate.countDown()
            awaitText("Personal chat")
            compose.onNodeWithText("Personal chat").performClick()
            awaitText(gallery.draftText)
            val sendLabel = app.getString(UiR.string.composer_send)
            compose.onNodeWithContentDescription(sendLabel).assertIsEnabled().performClick()
            waitUntilMainIdle(10_000) { pendingApp.pending.count == 0L }
            // Neighbouring pictures of one message are one stack, which opens at its first.
            val tapped = hasTestTag("chat-attachment-stack")
            compose.waitUntilExactlyOneExists(tapped, 10_000)
            compose.onNode(tapped).performClick()
            val opened =
                hasTestTag("artifact_image_transform") and hasContentDescription(gallery.first)
            compose.waitUntilExactlyOneExists(opened, 10_000)
            compose.onNode(opened).performTouchInput { swipeLeft() }
            val image =
                hasTestTag("artifact_image_transform") and hasContentDescription(gallery.second)
            compose.waitUntilExactlyOneExists(image, 10_000)
            compose.onNode(image).assertIsDisplayed()
            pendingApp.accept.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    ready.composer.uiState.value
                        .entry(ComposerTarget(CHAT_PERSONAL))
                        .receipt
                        ?.disposition == TextDisposition.Accepted
                }
            }
            compose.onNode(image).assertIsDisplayed()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    ready.chats.history.uiState.value.transcript?.messages?.any { message ->
                        message.blocks.any { it.attachment?.filename == gallery.second }
                    } == true
                }
            }
            compose.waitUntilExactlyOneExists(tapped, 10_000)
            compose.onNode(tapped).assertIsDisplayed()
        } finally {
            pendingApp.accept.countDown()
            finishOriginal.countDown()
            compose.runOnIdle { compose.activity.viewModelStore.clear() }
            pendingApp.closeJournal()
        }
    }
}
