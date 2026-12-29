package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.State
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ConversationQueuePresentationTest : ActivityComposeFixture() {
    private val queuePosition = LazyListState()
    private val queueWindowSize = mutableStateOf(IntSize(400, 800))

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h280dp")
    fun shortQueueKeepsItsBackTargetAndCanScrollAtLargeTextSize() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            queueWindowSize.value = IntSize(480, 280)
            showQueue(mutableStateOf(queueEntries(40)))
            val back = desc("Back")
            back.assertHeightIsEqualTo(48.dp)
            queue().performScrollToIndex(16)
            queueItem(16).assertIsDisplayed()
            assertDisplayed("Queue (40)")
            back.assertIsDisplayed()
        }

    @Test
    fun restoredPanelUsesTheLoadedQueueToChooseItsHeight() {
        val pendingEntries = mutableStateOf<List<ConversationMessage>>(emptyList())
        showQueue(pendingEntries)
        assertDisplayed("No queued items")

        compose.runOnIdle {
            queuePosition.requestScrollToItem(16, scrollOffset = 13)
            pendingEntries.value = queueEntries(40)
        }
        queueItem(16).assertIsDisplayed()
        queueItem(19).assertIsDisplayed()
        val openedTop = text("Queue (40)").bounds().top

        compose.runOnIdle { pendingEntries.value = emptyList() }
        assertDisplayed("No queued items")
        assertEquals(openedTop, text("Queue (0)").bounds().top)
    }

    @Test
    fun movesFocusToThePreviousRowAndThenTheTitleWhenTheQueueEmpties() =
        withTouchMode(false) {
            val entries = mutableStateOf(queueEntries(2))
            showQueue(entries)
            queueItem(1).focus(assertSuccess = false).assertIsFocused()
            compose.runOnIdle { entries.value = entries.value.take(1) }
            queueItem(0).assertIsFocused()

            compose.runOnIdle { entries.value = emptyList() }
            text("Queue (0)").assertDisplayedAndFocused()
            assertDisplayed("No queued items")
        }

    private fun showQueue(
        entries: State<List<ConversationMessage>>,
        feedback: SnackbarHostState? = null,
        input: InputModeManager? = null,
    ) = compose.setContent {
        val window = LocalWindowInfo.current
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalWindowInfo provides
                object : WindowInfo by window {
                    override val containerSize: IntSize
                        get() =
                            with(density) {
                                IntSize(
                                    queueWindowSize.value.width.dp.roundToPx(),
                                    queueWindowSize.value.height.dp.roundToPx(),
                                )
                            }
                },
        ) {
            OkouTheme {
                val queue: @Composable () -> Unit = {
                    ConversationQueueModal(
                        entries.value,
                        null,
                        feedback?.takeIf { it.currentSnackbarData != null },
                        queuePosition,
                        onDismiss = {},
                    )
                }
                if (input == null) queue()
                else CompositionLocalProvider(LocalInputModeManager provides input, content = queue)
            }
        }
    }

    private fun queueEntries(count: Int) =
        List(count) { index ->
            ConversationMessage(
                HistoryMessage(
                    id = "queued-$index",
                    runId = null,
                    role = HistoryRole.User,
                    blocks = textBlocks("Waiting automation $index"),
                    queued = true,
                ),
            )
        }

    private fun queue() = tag("conversation_queue")

    private fun queueItem(index: Int) = tag("message_queued-$index")
}
