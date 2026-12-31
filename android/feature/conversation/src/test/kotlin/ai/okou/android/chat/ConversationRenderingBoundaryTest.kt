package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.OkouTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationRenderingBoundaryTest : ActivityFileFixture() {
    private val threadId = "10000000-0000-4000-8000-000000000101"
    private val requestId = "30000000-0000-4000-8000-000000000303"

    private fun encodePayload(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))

    private val continuation = RecordingDocumentContinuation()
    private lateinit var builtInRef: ConversationBuiltInCards

    private fun setCards(
        withOptions: Boolean = false,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        val scope = rememberCoroutineScope()
        val cards =
            remember(scope) {
                val history = continuation.history
                val overlays = ConversationOverlayCoordinator(scope)
                val options =
                    if (withOptions) {
                        OptionsActionModel(continuation, history, {}, { throw it }, scope)
                    } else null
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
                    optionsActions = options,
                )
            }
        builtInRef = cards
        CompositionLocalProvider(LocalConversationBuiltInCards provides cards) {
            OkouTheme {
                content()
                ConversationOverlayContentHost(cards.overlays)
            }
        }
    }

    @Test
    fun optionsWorkWhileRetiredGrantLinksRemainOrdinary() {
        val optionsJson =
            """{"title":"Pick cadence","options":[{"id":"daily","label":"Daily","preview":"Run daily"},{"id":"weekly","label":"Weekly","preview":"Run weekly"}],"actions":[{"type":"confirm","label":"Confirm"}]}"""
        val optionsRequest = checkNotNull(parseOptionsFence(optionsJson, threadId, "msg-opt/0", 0))
        val grantPayload =
            encodePayload(
                """{"v":1,"confirmation":"member","grant":{"slug":"calendar","toolName":"create_event"}}""",
            )
        val grantUrl = "$ElicitationPath$requestId?payload=$grantPayload&threadId=$threadId"
        val candidate = PlatformUrlCandidate(grantUrl)
        assertNull(
            classifyBuiltInConversationActionUrl(candidate, ConversationActionContext(threadId)),
        )
        setCards(withOptions = true) {
            Column(Modifier.width(360.dp)) {
                OptionsActionCard(optionsRequest)
            }
        }

        val selector = hasTestTag("options-action-selector") and hasClickAction()
        compose.waitUntil(5_000) { compose.onAllNodes(selector).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(selector).performClick()
        compose.onNode(hasText("Weekly")).assertIsDisplayed().performClick()
        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntil(5_000) { continuation.writes.isNotEmpty() }
        assertEquals(
            optionsRequest.requestId,
            continuation.writes.single { it.userMessage != null }.actionId,
        )
    }
}
