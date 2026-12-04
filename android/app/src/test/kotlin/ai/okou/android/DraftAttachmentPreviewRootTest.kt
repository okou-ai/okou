package ai.okou.android

import ai.okou.android.chat.ComposerTarget
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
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
    fun compactDraftPreviewKeepsTheSaveConfirmationReadableAtLargeTextSize() {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            checkSaveConfirmation(openAttachmentList = true)
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    private fun checkSaveConfirmation(openAttachmentList: Boolean) {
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
        val fileName = "draft.pdf"
        val contents = "PDF bytes"
        val source = Uri.parse("content://draft-fixture/$fileName")
        val destination = Uri.parse("content://save-fixture/$fileName")
        val written = ByteArrayOutputStream()
        val resolver = shadowOf(app.contentResolver)
        resolver.registerInputStream(source, contents.byteInputStream())
        resolver.registerOutputStream(destination, written)
        try {
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            val target = ComposerTarget()
            compose.runOnIdle {
                checkNotNull(editor).addAttachments(target.key, target.key, listOf(source))
            }
            awaitConversation { uploadStarted.count == 0L }
            if (openAttachmentList) {
                val count = app.getString(R.string.chat_attachment_count, 1)
                compose.waitUntilExactlyOneExists(hasContentDescription(count), 10_000)
                compose.onNodeWithContentDescription(count).performClick()
            }
            compose.waitUntilExactlyOneExists(hasContentDescription(fileName), 10_000)
            compose.onNodeWithContentDescription(fileName).performClick()
            compose.waitUntilExactlyOneExists(hasText("Save"), 10_000)

            val title = compose.onNodeWithText(fileName)
            val close = compose.onNodeWithText("Close")
            val titleBounds = title.screenBounds()
            val closeBounds = close.screenBounds()
            compose.onNodeWithText("Save").performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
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
            assertEquals(closeBounds, close.screenBounds())
            val label = compose.onNodeWithText("File saved").assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val feedback = label.screenBounds()
            val layout = layouts.single()
            assertTrue(
                "The save confirmation clips the bottom of its text: $feedback",
                layout.getLineBottom(layout.lineCount - 1) <= layout.size.height,
            )
            assertTrue(
                "The save confirmation covers the preview title: $feedback",
                !feedback.overlaps(titleBounds),
            )
            assertTrue(
                "The save confirmation covers the preview buttons: $feedback",
                !feedback.overlaps(closeBounds),
            )
        } finally {
            releaseUpload.countDown()
        }
    }

    private fun SemanticsNodeInteraction.screenBounds(): Rect {
        val node = fetchSemanticsNode()
        return compose.runOnIdle {
            val origin = node.layoutInfo.coordinates.localToScreen(Offset.Zero)
            Rect(origin, Size(node.size.width.toFloat(), node.size.height.toFloat()))
        }
    }
}
