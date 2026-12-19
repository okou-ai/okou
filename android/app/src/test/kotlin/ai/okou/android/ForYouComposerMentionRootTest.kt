package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouComposerMentionRootTest : ForYouRootFixture() {
    @Test
    fun directionCanSendAChatReferenceWithoutOtherText() {
        openFeed()
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination("Personal chat")
        val input = compose.onNodeWithTag("message_input")
        input.performTextInput("@pers")
        val choice =
            hasContentDescription(label(R.string.composer_mention_chat_item, "Personal chat"))
        compose.waitUntilExactlyOneExists(choice, 8_000)
        compose.onNode(choice).performClick()
        input.assertTextContains("@Personal chat ")
        compose
            .onNodeWithContentDescription(label(UiR.string.composer_send))
            .assertIsEnabled()
            .performClick()
        awaitText(NEXT_SUGGESTION_TITLE)

        val accepted = feed.composer.inputs.values.single()
        val parts = accepted.getValue("userMessage").jsonObject.getValue("parts").jsonArray
        val feedback =
            parts
                .map { it.jsonObject }
                .single { it.getValue("type").jsonPrimitive.content == "feedback" }
        val note = feedback.getValue("note").jsonArray
        assertEquals("chat_thread", note.first().jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(
            CHAT_PERSONAL,
            note.first().jsonObject.getValue("threadId").jsonPrimitive.content,
        )
        assertEquals(
            "[Personal chat](/chats/$CHAT_PERSONAL) ",
            accepted.getValue("prompt").jsonPrimitive.content,
        )
    }
}
