package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.desc
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.withTestFontScale
import ai.okou.android.withTouchModeDisabled
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ConversationQueuePresentationTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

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
                        2 -> listOf(HistoryBlock(HistoryBlockKind.Text, multiline))
                        else -> entry.message.blocks
                    }
                ConversationMessage(entry.message.copy(blocks = blocks))
            }
        showQueue(mutableStateOf(rows))

        queueItem(2).assertHasNoClickAction()
        val (single, supporting, wrapped) =
            (0..2).map { index ->
                val bounds = queueItem(index).assertIsDisplayed().getUnclippedBoundsInRoot()
                bounds.bottom - bounds.top
            }
        assertTrue(single < supporting)
        assertTrue(supporting < wrapped)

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
            text("Queue (40)").assertIsDisplayed()
            back.assertIsDisplayed()
        }

    @Test
    fun restoredPanelUsesTheLoadedQueueToChooseItsHeight() {
        val pendingEntries = mutableStateOf<List<ConversationMessage>>(emptyList())
        showQueue(pendingEntries)
        text("No queued items").assertIsDisplayed()

        compose.runOnIdle {
            queuePosition.requestScrollToItem(16, scrollOffset = 13)
            pendingEntries.value = queueEntries(40)
        }
        queueItem(16).assertIsDisplayed()
        queueItem(19).assertIsDisplayed()
        val openedTop = text("Queue (40)").getUnclippedBoundsInRoot().top

        compose.runOnIdle { pendingEntries.value = emptyList() }
        text("No queued items").assertIsDisplayed()
        assertEquals(openedTop, text("Queue (0)").getUnclippedBoundsInRoot().top)
    }

    @Test
    fun movesFocusToTheNextSurvivingRowOutsideTheViewportAfterABatchRemoval() =
        withTouchModeDisabled {
            val entries = mutableStateOf(queueEntries(40))
            showQueue(entries)
            queueItem(2).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            queue().performScrollToIndex(16)
            queueItem(2).assertIsFocused()
            compose.runOnIdle {
                assertTrue(queuePosition.layoutInfo.visibleItemsInfo.none { it.key == "queued-3" })
                entries.value = entries.value.drop(1).filterNot { it.message.id == "queued-2" }
            }

            queueItem(3).assertIsDisplayed().assertIsFocused()
        }

    @Test
    fun movesFocusToThePreviousRowAndThenTheTitleWhenTheQueueEmpties() = withTouchModeDisabled {
        val entries = mutableStateOf(queueEntries(2))
        showQueue(entries)
        queueItem(1).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle { entries.value = entries.value.take(1) }
        queueItem(0).assertIsFocused()

        compose.runOnIdle { entries.value = emptyList() }
        text("Queue (0)").assertIsDisplayed().assertIsFocused()
        text("No queued items").assertIsDisplayed()
    }

    @Test
    fun skipFeedbackKeepsKeyboardFocusOnTheQueueRow() = withTouchModeDisabled {
        val feedback = SnackbarHostState()
        showQueue(mutableStateOf(queueEntries(3)), feedback)
        val row = queueItem(1)
        row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val message = compose.activity.getString(R.string.conversation_skip_failed)
        compose.runOnIdle {
            compose.activity.lifecycleScope.launch {
                feedback.showSnackbar(message, duration = SnackbarDuration.Indefinite)
            }
        }
        text(message).assertIsDisplayed()
        row.assertIsFocused()
        queue().performScrollToIndex(2)
        val lastRowBounds = queueItem(2).assertIsDisplayed().getUnclippedBoundsInRoot()
        val noticeBounds =
            tag("queue_control_feedback").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Notice $noticeBounds covers the last queue row $lastRowBounds",
            lastRowBounds.bottom <= noticeBounds.top,
        )
        compose.runOnIdle { checkNotNull(feedback.currentSnackbarData).dismiss() }
        text(message).assertDoesNotExist()
        row.assertIsFocused()
    }

    private fun showQueue(
        entries: State<List<ConversationMessage>>,
        feedback: SnackbarHostState? = null,
    ) {
        compose.setContent {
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
                    ConversationQueueModal(
                        entries.value,
                        null,
                        feedback?.takeIf { it.currentSnackbarData != null },
                        queuePosition,
                        onDismiss = {},
                    )
                }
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
                    blocks =
                        listOf(HistoryBlock(HistoryBlockKind.Text, "Waiting automation $index")),
                    queued = true,
                ),
            )
        }

    private fun queue() = tag("conversation_queue")

    private fun queueItem(index: Int) = tag("message_queued-$index")
}
