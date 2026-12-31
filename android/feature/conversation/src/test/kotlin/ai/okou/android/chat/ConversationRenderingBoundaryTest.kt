package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.OkouTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationRenderingBoundaryTest : ActivityFileFixture() {
    private val threadId = "10000000-0000-4000-8000-000000000101"
    private val continuation = RecordingDocumentContinuation()

    private fun setCards(content: @Composable () -> Unit) = compose.setContent {
        val scope = rememberCoroutineScope()
        val cards =
            remember(scope) {
                val history = continuation.history
                val overlays = ConversationOverlayCoordinator(scope)
                ConversationBuiltInCards(
                    overlays = overlays,
                    elicitationActions =
                        ElicitationActionModel(
                            continuation,
                            history,
                            {},
                            { throw it },
                            scope,
                        ),
                    optionsActions =
                        OptionsActionModel(continuation, history, {}, { throw it }, scope),
                )
            }
        CompositionLocalProvider(LocalConversationBuiltInCards provides cards) {
            OkouTheme {
                content()
                ConversationOverlayContentHost(cards.overlays)
            }
        }
    }

    @Test
    fun confirmingAnOptionSubmitsTheSelectedRequest() {
        val optionsJson =
            """{"title":"Pick cadence","options":[{"id":"daily","label":"Daily","preview":"Run daily"},{"id":"weekly","label":"Weekly","preview":"Run weekly\n\nReview the report.\n\nPrepare the next section.\n\nSend the summary."}],"actions":[{"type":"confirm","label":"Confirm"}]}"""
        val optionsRequest = checkNotNull(parseOptionsFence(optionsJson, threadId, "msg-opt/0", 0))
        setCards {
            Column(Modifier.width(360.dp)) {
                OptionsActionCard(optionsRequest)
                Spacer(Modifier.height(8.dp).testTag("after-options"))
            }
        }

        val selector = hasTestTag("options-action-selector") and hasClickAction()
        compose.waitUntil(5_000) { compose.onAllNodes(selector).fetchSemanticsNodes().isNotEmpty() }
        val next = compose.onNodeWithTag("after-options")
        val before = next.getUnclippedBoundsInRoot().top
        compose.onNode(selector).performClick()
        compose.onNode(hasText("Weekly")).assertIsDisplayed().performClick()
        assertEquals(before, next.getUnclippedBoundsInRoot().top)
        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntil(5_000) {
            compose
                .onAllNodes(hasTestTag("options-action-confirmed"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(before, next.getUnclippedBoundsInRoot().top)
        compose.onNodeWithTag("options-action-confirm").assertDoesNotExist()
        assertEquals(
            optionsRequest.requestId,
            continuation.writes.single { it.userMessage != null }.actionId,
        )
    }
}
