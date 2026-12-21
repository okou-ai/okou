package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.withKeyboardInput
import android.graphics.Bitmap
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import java.io.File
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
class ChatMessageAttachmentsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val testPng: ByteArray =
        Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
            Base64.DEFAULT,
        )

    @Test
    fun keyboardFocusDrawsInsetOutlineOnImageAndFileAttachments() = withNonTouchAttachments {
        val imageNode = compose.onNodeWithContentDescription("photo.png")
        val unfocusedImage = imageNode.captureToImage().asAndroidBitmap()
        imageNode.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        imageNode.assertIsFocused()
        val focusedImage = imageNode.captureToImage().asAndroidBitmap()
        assertTrue(
            "Expected keyboard focus outline pixels on sent image attachment",
            hasBorderPixelDelta(unfocusedImage, focusedImage),
        )

        val fileNode = compose.onNodeWithText("notes.txt")
        val unfocusedFile = fileNode.captureToImage().asAndroidBitmap()
        fileNode.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        fileNode.assertIsFocused()
        val focusedFile = fileNode.captureToImage().asAndroidBitmap()
        assertTrue(
            "Expected keyboard focus outline pixels on sent file attachment row",
            hasBorderPixelDelta(unfocusedFile, focusedFile),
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
                ChatArtifactActions(
                    open = { id, _ -> opened += id },
                    restoreKey = "chat-attachment/msg-1/0",
                    restored = { restored++ },
                    threadId = CHAT_PERSONAL,
                ),
        ) {
            val imageNode = compose.onNodeWithContentDescription("photo.png")
            val fileNode = compose.onNodeWithText("notes.txt")
            imageNode.performSemanticsAction(SemanticsActions.RequestFocus) { assertFalse(it()) }
            imageNode.assertIsNotFocused()
            fileNode.performSemanticsAction(SemanticsActions.RequestFocus) { assertFalse(it()) }
            fileNode.assertIsNotFocused()
            imageNode.performClick()
            fileNode.performClick()
            assertEquals(0, restored)
            assertTrue(opened.isEmpty())

            compose.runOnIdle { interactive = true }
            compose.onNodeWithContentDescription("photo.png").assertIsFocused()
            assertEquals(1, restored)
            compose.onNodeWithText("notes.txt").performClick()
            assertEquals(1, opened.size)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun centersOneSentImageAtFourByThreeAcrossWidths() {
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
        attachment.assertWidthIsEqualTo(240.dp).assertHeightIsEqualTo(180.dp)
        val wide = attachment.getUnclippedBoundsInRoot()
        val group = compose.onNodeWithTag("chat-message-attachments").getUnclippedBoundsInRoot()
        assertEquals(10.dp, wide.left - group.left)
        assertEquals(10.dp, group.right - wide.right)

        compose.runOnIdle { width.value = 240.dp }
        attachment.assertWidthIsEqualTo(172.dp).assertHeightIsEqualTo(129.dp)
    }

    private fun withNonTouchAttachments(
        interactive: () -> Boolean = { true },
        actions: ChatArtifactActions =
            ChatArtifactActions(
                open = { _, _ -> },
                restoreKey = null,
                restored = {},
                threadId = CHAT_PERSONAL,
            ),
        block: () -> Unit,
    ) = compose.withKeyboardInput {
        val imageFile = File(temporary.root, "photo.png").apply { writeBytes(testPng) }
        val imageAttachment =
            ChatAttachmentReference(
                id = "img-1",
                filename = "photo.png",
                contentType = "image/png",
                size = testPng.size.toLong(),
            )
        val docAttachment =
            ChatAttachmentReference(
                id = "doc-1",
                filename = "notes.txt",
                contentType = "text/plain",
                size = 128,
            )
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive()) {
                    Box(Modifier.width(320.dp).padding(16.dp)) {
                        ChatMessageAttachments(
                            messageId = "msg-1",
                            attachments = listOf(imageAttachment, docAttachment),
                            actions = actions,
                            localFiles = mapOf(imageAttachment.id to imageFile),
                        )
                    }
                }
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
