package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.feature.conversation.R
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.State
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ConversationQueuePresentationTest : ActivityComposeFixture() {
    private val queuePosition = LazyListState()
    private val queueWindowSize = mutableStateOf(IntSize(400, 800))

    @Test
    fun queueRowGrowsWithItsTextAndKeepsTheSeparateSkipButton() {
        val multiline = "First line\nSecond line\nThird line"
        val rows =
            queueEntries(3).mapIndexed { index, entry ->
                val blocks =
                    when (index) {
                        0 -> emptyList()
                        2 -> textBlocks(multiline)
                        else -> entry.message.blocks
                    }
                ConversationMessage(entry.message.copy(blocks = blocks))
            }
        showQueue(mutableStateOf(rows))

        queueItem(2).assertHasNoClickAction()
        val (single, supporting, wrapped) =
            (0..2).map { index ->
                val bounds = queueItem(index).displayedBounds()
                bounds.bottom - bounds.top
            }
        assertAllTrue(single < supporting, supporting < wrapped)

        val skip = compose.activity.getString(R.string.conversation_skip_automation)
        desc("$skip, $multiline")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertHeightIsEqualTo(48.dp)
            .assertWidthIsEqualTo(48.dp)
    }

    @Test
    fun keepsTheFirstVisibleRowWhenTheOpenPanelChangesLayout() {
        showQueue(mutableStateOf(queueEntries(40)))
        compose.runOnIdle { queuePosition.requestScrollToItem(16, scrollOffset = 13) }
        queueItem(16).assertIsDisplayed()

        listOf(IntSize(400, 440), IntSize(900, 800), IntSize(400, 800)).forEach { window ->
            compose.runOnIdle { queueWindowSize.value = window }
            queueItem(16).assertIsDisplayed()
            val header = tag("compact-panel-top-app-bar")
            if (window.height < 480) header.assertHeightIsEqualTo(64.dp)
            else header.assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(16, queuePosition.firstVisibleItemIndex)
                assertEquals(13, queuePosition.firstVisibleItemScrollOffset)
            }
        }
    }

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
    fun movesFocusToTheNextSurvivingRowOutsideTheViewportAfterABatchRemoval() =
        withTouchMode(false) {
            val entries = mutableStateOf(queueEntries(40))
            showQueue(entries)
            queueItem(2).focus(assertSuccess = false).assertIsFocused()
            queue().performScrollToIndex(16)
            queueItem(2).assertIsFocused()
            compose.runOnIdle {
                assertTrue(queuePosition.layoutInfo.visibleItemsInfo.none { it.key == "queued-3" })
                entries.value = entries.value.drop(1).filterNot { it.message.id == "queued-2" }
            }

            queueItem(3).assertDisplayedAndFocused()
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

    @Test
    fun touchRemovalDoesNotTransferFocusOrReplayItOnTheNextRefresh() =
        withTouchMode(false) {
            var mode by mutableStateOf(InputMode.Keyboard)
            val entries = mutableStateOf(queueEntries(4))
            showQueue(entries, input = testInputModeManager({ mode }))
            queueItem(1).focus(assertSuccess = false).assertIsFocused()
            compose.runOnIdle {
                mode = InputMode.Touch
                entries.value = entries.value.filterNot { it.message.id == "queued-1" }
            }
            queueItem(2).assertIsDisplayed().assertIsNotFocused()
            compose.runOnIdle {
                mode = InputMode.Keyboard
                entries.value = entries.value.dropLast(1)
            }
            queueItem(2).assertIsDisplayed().assertIsNotFocused()
        }

    @Test
    fun skipFeedbackKeepsKeyboardFocusOnTheQueueRow() =
        withTouchMode(false) {
            val feedback = SnackbarHostState()
            showQueue(mutableStateOf(queueEntries(3)), feedback)
            val row = queueItem(1)
            row.focus(assertSuccess = false).assertIsFocused()
            val message = compose.activity.getString(R.string.conversation_skip_failed)
            compose.runOnIdle {
                compose.activity.lifecycleScope.launch {
                    feedback.showSnackbar(message, duration = SnackbarDuration.Indefinite)
                }
            }
            text(message).assertIsDisplayed()
            row.assertIsFocused()
            queue().performScrollToIndex(2)
            val lastRowBounds = queueItem(2).displayedBounds()
            val noticeBounds = tag("queue_control_feedback").displayedBounds()
            val diagnostic = "Notice $noticeBounds covers the last queue row $lastRowBounds"
            assertTrue(diagnostic, lastRowBounds.bottom <= noticeBounds.top)
            compose.runOnIdle { checkNotNull(feedback.currentSnackbarData).dismiss() }
            text(message).assertDoesNotExist()
            row.assertIsFocused()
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
