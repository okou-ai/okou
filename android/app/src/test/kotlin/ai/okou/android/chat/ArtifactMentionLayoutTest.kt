package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.historyEventWire
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtifactMentionLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun bodyAndFeedbackArtifactTitlesRenderLiterallyWithoutNavigation() {
        val title = "https://example.test/report"
        val noteTitle = "**Report** [final](https://example.test/final)"
        val id = "12345678-1234-4234-8234-123456789abc"
        val artifact =
            """{"type":"artifact","artifactId":"$id","titleSnapshot":${JsonPrimitive(title)}}"""
        val noteArtifact =
            """{"type":"artifact","artifactId":"$id","titleSnapshot":${JsonPrimitive(noteTitle)}}"""
        val feedback = """{"type":"feedback","quote":"Quoted passage","note":[$noteArtifact]}"""
        val event =
            HistoryEvent.decode(
                historyEventWire(
                    HISTORY_RUN,
                    1,
                    type = "input.prompt",
                    payload = """{"userMessage":{"version":1,"parts":[$artifact,$feedback]}}""",
                ),
            )
        val transcript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(event),
                    HistoryCursor(event.id, event.seqId),
                ),
            )
        val entry = ConversationMessage(transcript.messages.single())
        compose.setContent { OkouTheme { ConversationMessageRow(entry) } }

        for (text in listOf(title, "Quoted passage", noteTitle)) {
            compose
                .onNodeWithText(text, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertHasNoClickAction()
        }
    }
}
