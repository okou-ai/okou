package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.OkouMotion
import android.graphics.Rect
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(qualifiers = "en-rUS-w320dp-h420dp", fontScale = 1.4f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SendTextHandoffTest : ActivityFileFixture() {
    @Test
    fun scrolledDraftWrapsWithoutLosingTheText() =
        checkHandoff("verticalAlignment verticalAlignment verticalAlignment", LayoutDirection.Ltr)

    @Test
    fun rtlDraftRestoresItsLineBreaksBeforeLanding() =
        checkHandoff("שלום\nלכולם\nהיום", LayoutDirection.Rtl)

    private fun checkHandoff(draft: String, direction: LayoutDirection) =
        withDraftComposer { model ->
            val motion = SendMotion()
            val target = ComposerTarget(CHAT_PERSONAL)
            var row by mutableStateOf<ConversationMessage?>(null)
            compose.runOnUiThread { model.open(target) }
            waitMainIdle { model.uiState.value.journal != null }
            compose.setOkouContent {
                CompositionLocalProvider(
                    LocalSendMotion provides motion,
                    LocalLayoutDirection provides direction,
                ) {
                    Column(Modifier.fillMaxSize()) {
                        // Keep the toolbar and the empty editor's hint out of the captured area.
                        Box(
                            Modifier.weight(1f)
                                .fillMaxWidth()
                                .background(Color.White)
                                .testTag("transcript"),
                        ) {
                            val list = rememberLazyListState()
                            row?.let { message ->
                                LazyColumn(state = list) {
                                    item { ConversationMessageRow(message) }
                                }
                                LaunchedEffect(message) { list.moveWithSend(motion) }
                            }
                            SendFlightOverlay(motion)
                        }
                        ChatComposerField(model, target)
                    }
                }
            }
            tag("message_input").performTextInput(draft)
            compose.waitForIdle()
            compose.runWithManualClock {
                desc("Send").performClick()
                val id = onIdle {
                    val preview =
                        model.uiState.value
                            .messagesFor(CHAT_PERSONAL)
                            .single()
                            .toConversationLocalMessage()
                    assertTrue(motion.claim(preview.eventId))
                    row =
                        conversationContent(
                                null,
                                RunOutputState(),
                                CHAT_PERSONAL,
                                listOf(preview),
                                emptySet(),
                            )
                            .messages
                            .single()
                    preview.eventId
                }

                // Check every frame from the first wrap through the switch to the real message.
                val clock = compose.mainClock
                clock.advanceTimeUntil(500) { motion.fraction >= 0.4f }
                assertTrue(motion.holdsBubble(id))
                val deadline = clock.currentTime + OkouMotion.sendMillis
                var moving: Rect
                do {
                    moving = inkBounds()
                    nextFrameAndSettle()
                } while (motion.holdsBubble(id) && clock.currentTime < deadline)
                assertNull(motion.flight)
                val landed = inkBounds()
                assertTrue(unmergedText(draft).textLayoutResult().lineCount > 1)
                val message = "Text jumped from $moving to $landed"
                assertEquals(message, landed.left.toFloat(), moving.left.toFloat(), 1f)
                assertEquals(message, landed.right.toFloat(), moving.right.toFloat(), 1f)
                assertEquals(message, landed.top.toFloat(), moving.top.toFloat(), 1f)
                assertEquals(message, landed.bottom.toFloat(), moving.bottom.toFloat(), 1f)
            }
        }

    private fun inkBounds(): Rect {
        val pixels = tag("transcript").captureToImage().toPixelMap()
        val bounds = Rect()
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                if (pixels[x, y].red < 0.5f) bounds.union(x, y, x + 1, y + 1)
            }
        }
        assertFalse("No message text in the transcript", bounds.isEmpty)
        return bounds
    }
}
