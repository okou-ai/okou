package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ChatRowAction as Action
import ai.okou.android.runWithManualClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.hapticfeedback.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.width
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

/**
 * A 300 x 56 dp row: its capsules are 56 dp (never narrower than the row is tall) with 8 dp gaps,
 * so Read opens 64 dp, Archive and Delete open 128 dp, and a full swipe needs 150 dp from the start
 * edge and 184 dp from the end edge.
 */
private const val START_OPEN = 64f
private const val END_OPEN = 128f
private const val END_FULL = 184f

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class ChatRowSwipeTest : ContentComposeFixture() {
    private fun Node.leftEdge() = getUnclippedBoundsInRoot().left

    private val actions = mutableListOf<Action>()

    @Test
    fun anOpenRowsCapsulesPerformTheirActionsAndCloseIt() {
        val clicks = mutableListOf<Unit>()
        val row = setSwipeRow(onClick = { clicks.add(Unit) })
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.leftEdge()
        desc("Delete chat").assertDoesNotExist()
        row.performTouchInput { slowDrag(-100f) }
        // Delete only asks, as on iOS: the row closes and the action decides what follows.
        desc("Delete chat").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Delete), actions) }
        assertEquals(restingLeft, foreground.leftEdge())
        row.performTouchInput { slowDrag(-100f) }
        desc("Archive").performClick()
        onIdle { assertEquals(listOf(Action.Delete, Action.Archive), actions) }
        assertEquals(restingLeft, foreground.leftEdge())
        row.performTouchInput { slowDrag(50f) }
        assertEquals(restingLeft + START_OPEN.dp, foreground.leftEdge())
        desc("Read").performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Delete, Action.Archive, Action.MarkRead), actions)
            assertTrue("A capsule reached the row: $clicks", clicks.isEmpty())
        }
        row.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, clicks.size) }
    }

    @Test
    fun armingAFullSwipeBuzzesOnceAndOnlyAnArmedReleaseCommits() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val feedback =
            object : HapticFeedback {
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    haptics.add(hapticFeedbackType)
                }
            }
        val row =
            setSwipeRow(themed = false) { content ->
                CompositionLocalProvider(LocalHapticFeedback provides feedback, content = content)
            }
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.leftEdge()
        val thresholdHaptic = HapticFeedbackType.GestureThresholdActivate
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(-(END_FULL - 1f).dp.toPx(), 0f))
        }
        compose.runOnIdle { assertEquals(emptyList<HapticFeedbackType>(), haptics) }
        row.performTouchInput { moveTo(center + Offset(-END_FULL.dp.toPx(), 0f)) }
        compose.runOnIdle { assertEquals(listOf(thresholdHaptic), haptics) }
        // Back short of half the row, the release only opens it.
        row.performTouchInput {
            moveTo(center + Offset(-100.dp.toPx(), 0f))
            moveBy(Offset.Zero, delayMillis = 200)
            up()
        }
        assertEquals(restingLeft - END_OPEN.dp, foreground.leftEdge())
        compose.runOnIdle {
            assertEquals(listOf(thresholdHaptic), haptics)
            assertEquals(emptyList<Action>(), actions)
        }
        row.performTouchInput { click(center) }
        assertEquals(restingLeft, foreground.leftEdge())
        // Far enough but steeper than 1.5:1, the finger is scrolling, not swiping: no commit.
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(40.dp.toPx(), 0f))
            moveTo(center + Offset(160.dp.toPx(), 120.dp.toPx()))
            moveBy(Offset.Zero, delayMillis = 200)
            up()
        }
        compose.runOnIdle { assertEquals(emptyList<Action>(), actions) }
        row.performTouchInput { click(center) }
        assertEquals(restingLeft, foreground.leftEdge())
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(160.dp.toPx(), 0f))
            up()
        }
        compose.runOnIdle {
            assertEquals(List(2) { thresholdHaptic }, haptics)
            assertEquals(listOf(Action.MarkRead), actions)
        }
    }

    @Test
    fun subPixelFlingRetainsSwipeRowGroupOwnershipAndDirectOpenReassignmentClearsPreviousSlot() {
        val group = SwipeRowGroup()
        compose.setOkouContent {
            CompositionLocalProvider(LocalSwipeRowGroup provides group) {
                Box(Modifier.width(300.dp).testTag("swipe")) {
                    ChatRowSwipe(Action.MarkRead, Action.Archive, {}) { modifier ->
                        Box(modifier.fillMaxWidth().height(56.dp).testTag("swipe_foreground"))
                    }
                }
            }
        }
        val row = tag("swipe")
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.leftEdge()

        compose.runWithManualClock {
            row.performTouchInput {
                down(center)
                moveTo(center + Offset(-60.dp.toPx(), 0f))
                moveBy(Offset.Zero, delayMillis = 120)
                moveTo(center + Offset(-40.dp.toPx(), 0f), delayMillis = 10)
                moveTo(center + Offset(-20.dp.toPx(), 0f), delayMillis = 10)
                moveTo(center + Offset(0.2f, 0f), delayMillis = 10)
                up()
            }
            nextFrameAndSettle()
            val diagnostic = "Sub-pixel fling into open settle must keep SwipeRowGroup ownership"
            assertNotNull(diagnostic, group.open)
            advanceAndSettle(300)
            assertTrue(foreground.leftEdge() > restingLeft)
            assertNotNull(group.open)
        }

        // Direct non-null reassignment clears the old row's callback and coordinates so clearing
        // again does not re-invoke the previous owner.
        compose.runOnIdle {
            var closes = 0
            val firstToken = Any()
            val secondToken = Any()
            group.claim(firstToken, group.openRow) { closes++ }
            assertNotNull(group.openRow)
            group.open = secondToken
            assertEquals(1, closes)
            assertNull(group.openRow)
            group.open = null
            assertEquals(1, closes)
        }
    }

    private fun TouchInjectionScope.slowDrag(dp: Float) {
        down(center)
        moveTo(center + Offset(dp.dp.toPx() / 2f, 0f))
        moveTo(center + Offset(dp.dp.toPx(), 0f))
        moveBy(Offset.Zero, delayMillis = 200)
        up()
    }

    private fun setSwipeRow(
        delete: Action? = Action.Delete,
        themed: Boolean = true,
        surfaceBackground: Boolean = false,
        onAction: (Action) -> Unit = { actions.add(it) },
        onClick: (() -> Unit)? = null,
        activeSwipe: () -> ChatSwipeTransition? = { null },
        wrap: @Composable (@Composable () -> Unit) -> Unit = { it() },
    ): Node {
        compose.setContent {
            val content: @Composable () -> Unit = {
                val bg =
                    if (surfaceBackground) MaterialTheme.colorScheme.surface else Color.Unspecified
                Box(
                    Modifier.width(300.dp)
                        .let { if (surfaceBackground) it.background(bg) else it }
                        .testTag("swipe"),
                ) {
                    ChatRowSwipe(
                        Action.MarkRead,
                        Action.Archive,
                        onAction,
                        activeSwipe = activeSwipe(),
                        deleteAction = delete,
                    ) { modifier ->
                        Box(
                            modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .let { if (surfaceBackground) it.background(bg) else it }
                                .let {
                                    if (onClick != null) it.clickable(onClick = onClick) else it
                                }
                                .testTag("swipe_foreground"),
                        )
                    }
                }
            }
            if (themed) OkouTheme(dark = false) { wrap(content) } else wrap(content)
        }
        return tag("swipe")
    }
}
