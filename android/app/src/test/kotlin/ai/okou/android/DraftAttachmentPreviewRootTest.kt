package ai.okou.android

import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.push.NotificationDestination
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
internal class DraftAttachmentPreviewRootTest : ChatComposerRootTestFixture() {
    @Test
    fun savingAShortDraftFileKeepsTheTitleAndActionsClear() =
        checkSaveConfirmation(openAttachmentList = false)

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h210dp")
    fun compactDraftPreviewKeepsTheSaveConfirmationReadableAtLargeTextSize() = withLargeText {
        checkSaveConfirmation(openAttachmentList = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h480dp")
    fun widePreviewKeepsALongFilenameAndSaveActionsClear() = withLargeText {
        checkSaveConfirmation(
            openAttachmentList = false,
            fileName = "Quarterly-financial-and-project-delivery-review-".repeat(4) + "final.html",
            previewText = (1..24).joinToString("\n") { "Project update $it" },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h480dp")
    fun tallPhonePreviewKeepsSaveFeedbackClearOfTheTitleAndActions() = withLargeText {
        checkSaveConfirmation(
            openAttachmentList = false,
            fileName = "notes.html",
            previewText = (1..24).joinToString("\n") { "Meeting note $it" },
        )
    }

    @Test
    fun previewableDraftTextOpensFullScreenAndSavesFile() {
        val fileName = "notes.txt"
        val contents = (1..24).joinToString("\n") { "Meeting note $it" }
        withStagedDraftFile(fileName, contents) { app, destination, written ->
            compose.waitUntilExactlyOneExists(hasContentDescription(fileName), 10_000)
            compose.onNodeWithContentDescription(fileName).performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_preview_title"), 10_000)
            compose.waitUntilExactlyOneExists(hasText(contents), 10_000)
            val openLabel = app.getString(R.string.chat_attachment_open)
            compose.onNodeWithText(openLabel).assertDoesNotExist()
            val moreControl =
                hasContentDescription(app.getString(MediaR.string.artifact_more_actions)) and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
            compose.waitUntilExactlyOneExists(moreControl, 10_000)
            compose.onNode(moreControl).performClick()
            val saveLabel = app.getString(MediaR.string.artifact_save)
            compose.waitUntilExactlyOneExists(hasText(saveLabel) and isEnabled(), 10_000)
            compose.onNodeWithText(saveLabel).performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            assertEquals(fileName, launch.intent.getStringExtra(Intent.EXTRA_TITLE))
            compose.activityRule.scenario.onActivity { activity ->
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        launch.requestCode,
                        Activity.RESULT_OK,
                        Intent().setData(destination),
                    ),
                )
            }
            compose.waitUntilExactlyOneExists(hasText("File saved"), 10_000)
            assertEquals(contents, written.toString(Charsets.UTF_8.name()))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h600dp")
    fun widePreviewableDraftAttachmentOpensInDetailPaneWithoutDialogAndKeepsChatListInteractive() {
        val fileName = "wide-draft.txt"
        val contents = "Wide route preview body"
        withStagedDraftFile(fileName, contents) { app, _, _ ->
            compose.waitUntilExactlyOneExists(hasTestTag("chat_list"), 10_000)
            compose.waitUntilExactlyOneExists(hasContentDescription(fileName), 10_000)
            compose.onNodeWithContentDescription(fileName).performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_preview_title"), 10_000)
            compose.waitUntilExactlyOneExists(hasText(contents), 10_000)

            assertTrue(
                "Expected workspace draft preview in detail route rather than Dialog",
                compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty(),
            )
            compose.onNodeWithTag("chat_list").assertIsDisplayed()

            val expandLabel = app.getString(MediaR.string.artifact_preview_expand)
            val collapseLabel = app.getString(MediaR.string.artifact_preview_collapse)
            compose.onNodeWithContentDescription(expandLabel).assertIsDisplayed().performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription(collapseLabel), 10_000)
            compose.onNodeWithTag("chat_list").assertDoesNotExist()

            compose.onNodeWithContentDescription(collapseLabel).performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription(expandLabel), 10_000)
            compose.onNodeWithTag("chat_list").assertIsDisplayed()

            compose.onNodeWithContentDescription(app.getString(UiR.string.back)).performClick()
            compose.waitUntil(10_000) {
                compose
                    .onAllNodes(hasTestTag("artifact_preview_title"))
                    .fetchSemanticsNodes()
                    .isEmpty()
            }
            compose.waitUntilExactlyOneExists(hasContentDescription(fileName), 10_000)

            // Reopen preview and switch chats directly from the live list pane.
            compose.onNodeWithContentDescription(fileName).performClick()
            compose.waitUntilExactlyOneExists(hasText(contents), 10_000)
            compose
                .onNode(hasText("Personal chat") and hasAnyAncestor(hasTestTag("chat_list")))
                .performClick()
            compose.waitUntil(10_000) {
                compose
                    .onAllNodes(hasTestTag("artifact_preview_title"))
                    .fetchSemanticsNodes()
                    .isEmpty()
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h600dp")
    fun workspaceDraftPreviewSurvivesSettingsAndRetiresStaleVisits() {
        val fileName = "stale-draft.txt"
        val contents = "Draft preview ownership check"
        withStagedDraftFile(fileName, contents) { app, _, _ ->
            val composer = checkNotNull(editor)
            compose.waitUntilExactlyOneExists(hasContentDescription(fileName), 10_000)
            compose.onNodeWithContentDescription(fileName).performClick()
            compose.waitUntilExactlyOneExists(hasText(contents), 10_000)
            compose.runOnIdle { assertNotNull(composer.draftPreviewVisit) }

            // Opening and closing Settings preserves an active workspace draft preview.
            val settingsLabel = app.getString(R.string.settings)
            compose.openChatListSettings(settings = settingsLabel)
            compose.waitUntilExactlyOneExists(
                hasText(settingsLabel) and hasClickAction().not(),
                10_000,
            )
            compose.onNodeWithContentDescription(app.getString(UiR.string.back)).performClick()
            compose.waitUntilExactlyOneExists(hasText(contents), 10_000)
            compose.runOnIdle { assertNotNull(composer.draftPreviewVisit) }

            // Changing the owning draft key retires the stale visit instead of leaving it queued.
            compose.runOnIdle {
                val active = checkNotNull(composer.draftPreviewVisit)
                composer.showDraftPreview(active.copy(draftKey = "superseded-draft"))
            }
            compose.waitUntil(10_000) {
                compose
                    .onAllNodes(hasTestTag("artifact_preview_title"))
                    .fetchSemanticsNodes()
                    .isEmpty() && composer.draftPreviewVisit == null
            }
            compose.runOnIdle { assertNull(composer.draftPreviewVisit) }

            // Reopen and verify a visit targeting another route is also retired immediately.
            compose.onNodeWithContentDescription(fileName).performClick()
            compose.waitUntilExactlyOneExists(hasText(contents), 10_000)
            compose.runOnIdle {
                val active = checkNotNull(composer.draftPreviewVisit)
                composer.showDraftPreview(active.copy(targetKey = "thread:stale-chat"))
            }
            compose.waitUntil(10_000) {
                compose
                    .onAllNodes(hasTestTag("artifact_preview_title"))
                    .fetchSemanticsNodes()
                    .isEmpty() && composer.draftPreviewVisit == null
            }
            compose.runOnIdle { assertNull(composer.draftPreviewVisit) }
        }
    }

    @Test
    fun openingDraftPreviewCancelsInFlightNotificationRouting() {
        val fileName = "notify-draft.txt"
        val contents = "Keep draft preview visible"
        val resolveStarted = CountDownLatch(1)
        val releaseResolve = CountDownLatch(1)
        withStagedDraftFile(fileName, contents) { app, _, _ ->
            val previousBeforeResponse = app.fixture.chats.beforeResponse
            val composer = checkNotNull(editor)
            compose.waitUntilExactlyOneExists(hasContentDescription(fileName), 10_000)
            app.fixture.chats.beforeResponse = {
                previousBeforeResponse()
                resolveStarted.countDown()
                check(releaseResolve.await(10, TimeUnit.SECONDS))
            }
            try {
                compose.runOnIdle {
                    app.notificationTaps.submit(
                        NotificationDestination(
                            userId = "user-a",
                            workspaceId = "org-a",
                            threadId = "99999999-9999-4999-8999-999999999999",
                            runId = "run-pending",
                            notificationId = "draft-preview-notification",
                        ),
                    )
                }
                awaitConversation { resolveStarted.count == 0L }

                compose.onNodeWithContentDescription(fileName).performClick()
                compose.waitUntilExactlyOneExists(hasText(contents), 10_000)
                compose.waitUntil(10_000) {
                    compose.runOnIdle { app.notificationTaps.pending.value == null }
                }

                releaseResolve.countDown()
                compose.waitForIdle()
                compose.onNodeWithText(contents).assertIsDisplayed()
                compose
                    .onNodeWithText(app.getString(UiR.string.history_missing))
                    .assertDoesNotExist()
                compose.runOnIdle { assertNotNull(composer.draftPreviewVisit) }
            } finally {
                releaseResolve.countDown()
                app.fixture.chats.beforeResponse = previousBeforeResponse
            }
        }
    }

    private fun withLargeText(check: () -> Unit) {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            check()
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    private fun checkSaveConfirmation(
        openAttachmentList: Boolean,
        fileName: String = "archive.bin",
        previewText: String? = null,
    ) {
        val contents = previewText ?: "Archive bytes"
        withStagedDraftFile(fileName, contents) { app, destination, written ->
            if (openAttachmentList) {
                val count = app.getString(R.string.chat_attachment_count, 1)
                compose.waitUntilExactlyOneExists(hasContentDescription(count), 10_000)
                compose.onNodeWithContentDescription(count).performClick()
            }
            compose.waitUntilExactlyOneExists(hasContentDescription(fileName), 10_000)
            compose.onNodeWithContentDescription(fileName).performClick()
            compose.waitUntilExactlyOneExists(hasText("Save"), 10_000)

            val title = compose.onNodeWithText(fileName)
            assertEquals(1, title.textLayout().lineCount)
            val titleBounds = title.screenBounds()
            val buttons =
                listOf(
                        R.string.chat_attachment_save,
                        R.string.chat_attachment_open,
                        UiR.string.updates_close,
                    )
                    .map { compose.onNodeWithText(app.getString(it)).assertIsDisplayed() }
            val buttonBounds = buttons.map { it.screenBounds() }
            buttons.first().performTouchInput { click() }
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            assertEquals(fileName, launch.intent.getStringExtra(Intent.EXTRA_TITLE))
            compose.activityRule.scenario.onActivity { activity ->
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        launch.requestCode,
                        Activity.RESULT_OK,
                        Intent().setData(destination),
                    ),
                )
            }
            compose.waitUntilExactlyOneExists(hasText("File saved"), 10_000)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(contents, written.toString(Charsets.UTF_8.name()))
            assertEquals(titleBounds, title.screenBounds())
            assertEquals(buttonBounds, buttons.map { it.screenBounds() })
            val label = compose.onNodeWithText("File saved").assertIsDisplayed()
            val feedback =
                compose.onNode(isPopup() and hasAnyDescendant(hasText("File saved"))).screenBounds()
            val layout = label.textLayout()
            assertTrue(
                "The save confirmation clips the bottom of its text: $feedback",
                layout.getLineBottom(layout.lineCount - 1) <= layout.size.height,
            )
            assertTrue(
                "Save feedback $feedback covers the preview title $titleBounds",
                !feedback.overlaps(titleBounds),
            )
            assertTrue(
                "Save feedback $feedback covers a preview button $buttonBounds",
                buttonBounds.none(feedback::overlaps),
            )
        }
    }

    private fun withStagedDraftFile(
        fileName: String,
        contents: String,
        check: (ComposerRootApplication, Uri, ByteArrayOutputStream) -> Unit,
    ) {
        val app = compose.activity.application as ComposerRootApplication
        val uploadStarted = CountDownLatch(1)
        val releaseUpload = CountDownLatch(1)
        val respond = app.fixture.chats.commandResponse
        app.fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/uploads/prepare") {
                uploadStarted.countDown()
                check(releaseUpload.await(10, TimeUnit.SECONDS))
                MockResponse().setResponseCode(400)
            } else respond(request)
        }
        app.contextGate.countDown()
        val authority = "${app.packageName}.chat-attachments"
        val directory = File(app.cacheDir, "chat-attachments").apply { mkdirs() }
        val file = File(directory, fileName).apply { writeText(contents) }
        val source = FileProvider.getUriForFile(app, authority, file)
        val destination = Uri.parse("content://save-fixture/$fileName")
        val written = ByteArrayOutputStream()
        val resolver = shadowOf(app.contentResolver)
        resolver.registerOutputStream(destination, written)
        try {
            compose.onNode(hasText("New chat") and hasClickAction()).performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            val target = ComposerTarget()
            compose.runOnIdle {
                checkNotNull(editor).addAttachments(DraftInput(target.key), listOf(source))
            }
            awaitConversation { uploadStarted.count == 0L }
            check(app, destination, written)
        } finally {
            releaseUpload.countDown()
            file.delete()
        }
    }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return layouts.single()
    }

    private fun SemanticsNodeInteraction.screenBounds(): Rect {
        val node = fetchSemanticsNode()
        return compose.runOnIdle {
            val origin = node.layoutInfo.coordinates.localToScreen(Offset.Zero)
            Rect(origin, Size(node.size.width.toFloat(), node.size.height.toFloat()))
        }
    }
}
