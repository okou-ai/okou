package ai.okou.android.chat

import ai.okou.android.ContentComposeFixture
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.runWithManualClock
import ai.okou.android.setOkouContent
import ai.okou.android.testConfirmedChat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A 300 x 56 dp row: its capsules are 56 dp (never narrower than the row is tall) with 8 dp gaps,
 * so Read opens 64 dp, Archive and Delete open 128 dp, and a full swipe needs 150 dp from the start
 * edge and 184 dp from the end edge.
 */
private const val START_OPEN = 64f
private const val END_OPEN = 128f
private const val START_FULL = 150f
private const val END_FULL = 184f

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class ChatRowSwipeTest : ContentComposeFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theEndSideRestsOpenOnArchiveThenDeleteCapsulesInBothDirections() {
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val actions = mutableListOf<ChatRowAction>()
        val row =
            setSwipeRow(
                delete = ChatRowAction.Delete,
                surfaceBackground = true,
                foregroundTag = "swipe_foreground",
                onAction = { actions.add(it) },
            ) { content ->
                CompositionLocalProvider(
                    LocalLayoutDirection provides direction.value,
                    content = content,
                )
            }
        val foreground = tag("swipe_foreground")
        val okou = okouColors(dark = false)
        for (layout in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { direction.value = layout }
            val ltr = layout == LayoutDirection.Ltr
            val restingLeft = foreground.getUnclippedBoundsInRoot().left
            row.performTouchInput { slowDrag(if (ltr) -100f else 100f) }
            assertEquals(
                "$layout resting open",
                restingLeft + (if (ltr) -END_OPEN else END_OPEN).dp,
                foreground.getUnclippedBoundsInRoot().left,
            )
            val pixels = row.captureToImage().toPixelMap()
            fun x(fromEnd: Int) = if (ltr) pixels.width - 1 - fromEnd else fromEnd
            // As on iOS: Archive at the outer edge in the brand's dark gray, then Delete in red,
            // 8 dp apart and 8 dp from the row, each drawing only its white glyph.
            assertEquals(okou.swipeNeutral.toArgb(), pixels[x(28), 4].toArgb())
            assertEquals(okou.swipeDestructive.toArgb(), pixels[x(92), 4].toArgb())
            assertTrue("$layout gap", pixels[x(60), 28].toArgb() != okou.swipeNeutral.toArgb())
            assertTrue("$layout Archive glyph", glyphPixels(row, !ltr, 18 until 38) > 0)
            assertTrue("$layout Delete glyph", glyphPixels(row, !ltr, 82 until 102) > 0)
            unmergedText("Archive").assertDoesNotExist()
            // A tap on the open row closes it and does not reach the row.
            row.performTouchInput { click(center) }
            assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
        }
        compose.runOnIdle { assertEquals(emptyList<ChatRowAction>(), actions) }
    }

    @Test
    fun anOpenRowsCapsulesPerformTheirActionsAndCloseIt() {
        val actions = mutableListOf<ChatRowAction>()
        val clicks = mutableListOf<Unit>()
        val row =
            setSwipeRow(
                delete = ChatRowAction.Delete,
                foregroundTag = "swipe_foreground",
                onAction = { actions.add(it) },
                onClick = { clicks.add(Unit) },
            )
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left
        desc("Delete chat").assertDoesNotExist()
        row.performTouchInput { slowDrag(-100f) }
        // Delete only asks, as on iOS: the row closes and the action decides what follows.
        desc("Delete chat").performClick()
        compose.runOnIdle { assertEquals(listOf(ChatRowAction.Delete), actions) }
        assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
        row.performTouchInput { slowDrag(-100f) }
        desc("Archive").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ChatRowAction.Delete, ChatRowAction.Archive), actions)
        }
        assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
        row.performTouchInput { slowDrag(50f) }
        assertEquals(restingLeft + START_OPEN.dp, foreground.getUnclippedBoundsInRoot().left)
        desc("Read").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(ChatRowAction.Delete, ChatRowAction.Archive, ChatRowAction.MarkRead),
                actions,
            )
            assertTrue("A capsule reached the row: $clicks", clicks.isEmpty())
        }
        row.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, clicks.size) }
    }

    @Test
    fun theRowFollowsTheFingerThenRestsClosesOrCommitsWhereItIsReleased() {
        val layoutDirection = mutableStateOf(LayoutDirection.Ltr)
        val actions = mutableListOf<ChatRowAction>()
        val row =
            setSwipeRow(
                delete = ChatRowAction.Delete,
                themed = false,
                foregroundTag = "swipe_foreground",
                onAction = { actions.add(it) },
            ) { content ->
                CompositionLocalProvider(
                    LocalLayoutDirection provides layoutDirection.value,
                    content = content,
                )
            }
        val foreground = tag("swipe_foreground")
        for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { layoutDirection.value = direction }
            val restingLeft = foreground.getUnclippedBoundsInRoot().left
            for (sign in listOf(-1, 1)) {
                val fromStart = (sign > 0) == (direction == LayoutDirection.Ltr)
                val open = if (fromStart) START_OPEN else END_OPEN
                val full = if (fromStart) START_FULL else END_FULL
                // As on iOS, the row follows the finger with no resistance.
                row.performTouchInput { down(center) }
                for (finger in listOf(40, 100, 170)) {
                    row.performTouchInput { moveTo(center + Offset(sign * finger.dp.toPx(), 0f)) }
                    assertEquals(
                        "$direction ${sign * finger}dp",
                        restingLeft + (sign * finger).dp,
                        foreground.getUnclippedBoundsInRoot().left,
                    )
                }
                row.performTouchInput { cancel() }
                assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
                // Short of half the open width it closes; past it, it rests open.
                row.performTouchInput { slowDrag(sign * (open / 2f - 4f)) }
                assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
                row.performTouchInput { slowDrag(sign * (open / 2f + 4f)) }
                assertEquals(
                    restingLeft + (sign * open).dp,
                    foreground.getUnclippedBoundsInRoot().left,
                )
                // A fling toward the edge closes it again.
                row.performTouchInput {
                    swipe(center, center - Offset(sign * 40.dp.toPx(), 0f), durationMillis = 32)
                }
                assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
                compose.runOnIdle { assertTrue(actions.isEmpty()) }
                // Past half the row, a release commits the first action.
                row.performTouchInput { slowDrag(sign * (full + 2f)) }
                assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
                compose.runOnIdle {
                    assertEquals(
                        listOf(if (fromStart) ChatRowAction.MarkRead else ChatRowAction.Archive),
                        actions,
                    )
                    actions.clear()
                }
            }
        }
    }

    @Test
    fun armingAFullSwipeBuzzesOnceAndOnlyAnArmedReleaseCommits() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val actions = mutableListOf<ChatRowAction>()
        val feedback =
            object : HapticFeedback {
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    haptics.add(hapticFeedbackType)
                }
            }
        val row =
            setSwipeRow(
                delete = ChatRowAction.Delete,
                themed = false,
                foregroundTag = "swipe_foreground",
                onAction = { actions.add(it) },
            ) { content ->
                CompositionLocalProvider(LocalHapticFeedback provides feedback, content = content)
            }
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left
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
        assertEquals(restingLeft - END_OPEN.dp, foreground.getUnclippedBoundsInRoot().left)
        compose.runOnIdle {
            assertEquals(listOf(thresholdHaptic), haptics)
            assertEquals(emptyList<ChatRowAction>(), actions)
        }
        row.performTouchInput { click(center) }
        assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
        // Far enough but steeper than 1.5:1, the finger is scrolling, not swiping: no commit.
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(40.dp.toPx(), 0f))
            moveTo(center + Offset(160.dp.toPx(), 120.dp.toPx()))
            moveBy(Offset.Zero, delayMillis = 200)
            up()
        }
        compose.runOnIdle { assertEquals(emptyList<ChatRowAction>(), actions) }
        row.performTouchInput { click(center) }
        assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(160.dp.toPx(), 0f))
            up()
        }
        compose.runOnIdle {
            assertEquals(List(2) { thresholdHaptic }, haptics)
            assertEquals(listOf(ChatRowAction.MarkRead), actions)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anArmedCapsuleCoversTheRevealAndKeepsItsColorWhileTheRowReturns() {
        val scale = mutableFloatStateOf(1f)
        val actions = mutableListOf<ChatRowAction>()
        val row =
            setSwipeRow(
                delete = ChatRowAction.Delete,
                surfaceBackground = true,
                foregroundTag = "swipe_foreground",
                onAction = { actions.add(it) },
            ) { content ->
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    content()
                }
            }
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left
        val okou = okouColors(dark = false)
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(-100.dp.toPx(), 0f))
            moveTo(center + Offset(-200.dp.toPx(), 0f))
        }
        compose.waitForIdle()
        // Armed, Archive spreads over Delete across the whole reveal.
        val armed = row.captureToImage().toPixelMap()
        for (fromEnd in listOf(28, 92, 160)) {
            assertEquals(
                "Archive at $fromEnd",
                okou.swipeNeutral.toArgb(),
                armed[armed.width - 1 - fromEnd, 4].toArgb(),
            )
        }
        compose.runWithManualClock {
            row.performTouchInput { up() }
            compose.waitForIdle()
            advance(64)
            val duringLeft = foreground.getUnclippedBoundsInRoot().left
            assertTrue(
                "Expected smooth return: $duringLeft -> $restingLeft",
                duringLeft < restingLeft && duringLeft > restingLeft - 200.dp,
            )
            val returning = row.captureToImage().toPixelMap()
            assertEquals(okou.swipeNeutral.toArgb(), returning[returning.width - 25, 5].toArgb())
            advance(300)
            assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
        }
        compose.runOnIdle { assertEquals(listOf(ChatRowAction.Archive), actions) }
    }

    @Test
    fun reducedMotionOpensClosesAndReturnsTheRowAtOnce() {
        val scale = mutableFloatStateOf(0f)
        val actions = mutableListOf<ChatRowAction>()
        val row =
            setSwipeRow(foregroundTag = "swipe_foreground", onAction = { actions.add(it) }) {
                content ->
                CompositionLocalProvider(
                    LocalPlatformAnimationScale provides scale,
                    content = content,
                )
            }
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left
        // A settle that animated would keep the clock busy for its 250 ms; under reduced motion
        // the list is idle again within two frames.
        fun assertSettlesAtOnce(expectedLeft: Dp, gesture: TouchInjectionScope.() -> Unit) {
            val start = compose.mainClock.currentTime
            row.performTouchInput(gesture)
            compose.waitForIdle()
            assertTrue(compose.mainClock.currentTime - start <= 32)
            assertEquals(expectedLeft, foreground.getUnclippedBoundsInRoot().left)
        }
        fun releaseAfter(dp: Float, expectedLeft: Dp) {
            row.performTouchInput {
                down(center)
                moveTo(center + Offset(dp.dp.toPx() / 2f, 0f))
                moveTo(center + Offset(dp.dp.toPx(), 0f))
                moveBy(Offset.Zero, delayMillis = 200)
            }
            compose.waitForIdle()
            assertSettlesAtOnce(expectedLeft) { up() }
        }
        releaseAfter(50f, restingLeft + START_OPEN.dp)
        row.performTouchInput { down(center) }
        assertSettlesAtOnce(restingLeft) { up() }
        releaseAfter(START_FULL + 10f, restingLeft)
        compose.runOnIdle { assertEquals(listOf(ChatRowAction.MarkRead), actions) }
    }

    @Test
    fun oneRowRestsOpenAtATimeAndTheListClosesIt() {
        val group = SwipeRowGroup()
        compose.setOkouContent {
            CompositionLocalProvider(LocalSwipeRowGroup provides group) {
                Column(Modifier.width(300.dp)) {
                    for (index in 0 until 2) {
                        ChatRowSwipe(ChatRowAction.MarkRead, ChatRowAction.Archive, {}) { modifier
                            ->
                            Box(
                                modifier
                                    .fillMaxWidth()
                                    .height(56.dp)
                                    .testTag("swipe_foreground_$index"),
                            )
                        }
                    }
                }
            }
        }
        val first = tag("swipe_foreground_0")
        val second = tag("swipe_foreground_1")
        val resting = first.getUnclippedBoundsInRoot().left
        first.performTouchInput { slowDrag(-60f) }
        assertTrue(first.getUnclippedBoundsInRoot().left < resting)
        second.performTouchInput { slowDrag(50f) }
        assertEquals(resting, first.getUnclippedBoundsInRoot().left)
        assertTrue(second.getUnclippedBoundsInRoot().left > resting)
        // The list's scroll clears the open row.
        compose.runOnIdle { group.open = null }
        assertEquals(resting, second.getUnclippedBoundsInRoot().left)
    }

    @Test
    fun chatSwipeTransitionSlidesStartActionOutInLogicalEndDirection() {
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val transition = mutableStateOf<ChatSwipeTransition?>(null)
        setSwipeRow(
            themed = false,
            foregroundTag = "swipe_foreground",
            activeSwipe = { transition.value },
        ) { content ->
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                val active = transition.value
                LaunchedEffect(active) { active?.settle(exit = true) {} }
                content()
            }
        }
        val foreground = tag("swipe_foreground")
        val thread = testConfirmedChat(id = "chat-1", sortAt = "2026-12-06T00:00:00.000Z")
        for (layout in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle {
                transition.value = null
                direction.value = layout
            }
            val restingLeft = foreground.getUnclippedBoundsInRoot().left
            compose.runWithManualClock {
                updateAndSettle {
                    transition.value =
                        ChatSwipeTransition(
                            thread = thread,
                            action = ChatRowAction.MarkRead,
                            leavesFilter = true,
                            initialOffset = 75f,
                            size = IntSize(300, 56),
                            wasLastProjectChild = false,
                        )
                }
                advance(32)
                val releaseLeft = foreground.getUnclippedBoundsInRoot().left
                advance(80)
                val midLeft = foreground.getUnclippedBoundsInRoot().left
                if (layout == LayoutDirection.Ltr) {
                    assertTrue(
                        "Expected LTR right exit: rest=$restingLeft, release=$releaseLeft, mid=$midLeft",
                        releaseLeft > restingLeft && midLeft > releaseLeft,
                    )
                } else {
                    assertTrue(
                        "Expected RTL left exit: rest=$restingLeft, release=$releaseLeft, mid=$midLeft",
                        releaseLeft < restingLeft && midLeft < releaseLeft,
                    )
                }
            }
        }
    }

    /** A drag of [dp] from the centre, held still before the release so it carries no fling. */
    @Test
    fun aTouchElsewhereInTheListClosesTheOpenRowAndOpensNothing() {
        val group = SwipeRowGroup()
        var opened = 0
        compose.setOkouContent {
            CompositionLocalProvider(LocalSwipeRowGroup provides group) {
                Column(
                    Modifier.closeSwipeRowOnTouchElsewhere(group)
                        .size(300.dp)
                        .testTag("swipe_list"),
                ) {
                    for (index in 0 until 2) {
                        ChatRowSwipe(ChatRowAction.MarkRead, ChatRowAction.Archive, {}) { modifier
                            ->
                            Box(
                                modifier
                                    .fillMaxWidth()
                                    .height(56.dp)
                                    .clickable { opened++ }
                                    .testTag("swipe_foreground_$index"),
                            )
                        }
                    }
                }
            }
        }
        val first = tag("swipe_foreground_0")
        val second = tag("swipe_foreground_1")
        val resting = first.getUnclippedBoundsInRoot().left
        fun openFirst() {
            first.performTouchInput { slowDrag(-60f) }
            assertTrue(first.getUnclippedBoundsInRoot().left < resting)
        }
        openFirst()
        tag("swipe_list").performTouchInput { click(bottomCenter) }
        assertEquals(resting, first.getUnclippedBoundsInRoot().left)
        openFirst()
        second.performTouchInput { click() }
        assertEquals(resting, first.getUnclippedBoundsInRoot().left)
        assertEquals(0, opened)
        // With no row open, the same tap opens the row under it.
        second.performTouchInput { click() }
        assertEquals(1, opened)
    }

    @Test
    fun draggingAndCommittedExitAvoidPerFrameRowRecomposition() {
        val transition = mutableStateOf<ChatSwipeTransition?>(null)
        var contentCompositions = 0
        compose.setContent {
            val active = transition.value
            LaunchedEffect(active) { active?.settle(exit = true) {} }
            Box(Modifier.width(300.dp).testTag("swipe")) {
                ChatRowSwipe(
                    ChatRowAction.MarkRead,
                    ChatRowAction.Archive,
                    {},
                    activeSwipe = active,
                    deleteAction = ChatRowAction.Delete,
                ) { modifier ->
                    SideEffect { contentCompositions++ }
                    Box(modifier.fillMaxWidth().height(56.dp).testTag("swipe_foreground"))
                }
            }
        }
        val row = tag("swipe")
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left

        row.performTouchInput {
            down(center)
            moveTo(center + Offset(-40.dp.toPx(), 0f))
        }
        compose.waitForIdle()
        val afterDisplaced = contentCompositions
        for (distance in listOf(70, 100, 130, 150)) {
            row.performTouchInput { moveTo(center + Offset(-distance.dp.toPx(), 0f)) }
            compose.waitForIdle()
            assertEquals(restingLeft - distance.dp, foreground.getUnclippedBoundsInRoot().left)
        }
        assertEquals(
            "Intermediate drag frames should not recompose row content",
            afterDisplaced,
            contentCompositions,
        )
        row.performTouchInput { cancel() }
        compose.waitForIdle()

        val thread = testConfirmedChat(id = "chat-exit", sortAt = "2026-12-06T00:00:00.000Z")
        compose.runWithManualClock {
            updateAndSettle {
                transition.value =
                    ChatSwipeTransition(
                        thread = thread,
                        action = ChatRowAction.MarkRead,
                        leavesFilter = true,
                        initialOffset = 75f,
                        size = IntSize(300, 56),
                        wasLastProjectChild = false,
                    )
            }
            nextFrameAndSettle()
            val compositionsAtStart = contentCompositions
            advance(32)
            val firstLeft = foreground.getUnclippedBoundsInRoot().left
            advance(64)
            val midLeft = foreground.getUnclippedBoundsInRoot().left
            assertTrue(midLeft > firstLeft)
            assertEquals(
                "Committed exit frames should not recompose row content",
                compositionsAtStart,
                contentCompositions,
            )
        }
    }

    @Test
    fun disposingAnOpenRowReleasesItsSwipeRowGroupSlot() {
        val group = SwipeRowGroup()
        val showRow = mutableStateOf(true)
        compose.setOkouContent {
            CompositionLocalProvider(LocalSwipeRowGroup provides group) {
                Box(Modifier.width(300.dp)) {
                    if (showRow.value) {
                        ChatRowSwipe(ChatRowAction.MarkRead, ChatRowAction.Archive, {}) { modifier
                            ->
                            Box(modifier.fillMaxWidth().height(56.dp).testTag("swipe_foreground"))
                        }
                    }
                }
            }
        }
        tag("swipe_foreground").performTouchInput { slowDrag(-60f) }
        compose.runOnIdle {
            assertNotNull(group.open)
            assertNotNull(group.openRow)
            showRow.value = false
        }
        compose.runOnIdle {
            assertNull(group.open)
            assertNull(group.openRow)
        }
    }

    @Test
    fun subPixelFlingRetainsSwipeRowGroupOwnershipAndDirectOpenReassignmentClearsPreviousSlot() {
        val group = SwipeRowGroup()
        compose.setOkouContent {
            CompositionLocalProvider(LocalSwipeRowGroup provides group) {
                Box(Modifier.width(300.dp).testTag("swipe")) {
                    ChatRowSwipe(ChatRowAction.MarkRead, ChatRowAction.Archive, {}) { modifier ->
                        Box(modifier.fillMaxWidth().height(56.dp).testTag("swipe_foreground"))
                    }
                }
            }
        }
        val row = tag("swipe")
        val foreground = tag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left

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
            assertNotNull(
                "Sub-pixel fling into open settle must keep SwipeRowGroup ownership",
                group.open,
            )
            advanceAndSettle(300)
            assertTrue(foreground.getUnclippedBoundsInRoot().left > restingLeft)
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
        width: Dp = 300.dp,
        height: Dp = 56.dp,
        start: ChatRowAction? = ChatRowAction.MarkRead,
        delete: ChatRowAction? = null,
        themed: Boolean = true,
        dark: Boolean = false,
        surfaceBackground: Boolean = false,
        foregroundTag: String? = null,
        onAction: (ChatRowAction) -> Unit = {},
        onClick: (() -> Unit)? = null,
        activeSwipe: () -> ChatSwipeTransition? = { null },
        wrap: @Composable (@Composable () -> Unit) -> Unit = { it() },
    ): SemanticsNodeInteraction {
        compose.setContent {
            val content: @Composable () -> Unit = {
                val bg =
                    if (surfaceBackground) MaterialTheme.colorScheme.surface else Color.Unspecified
                Box(
                    Modifier.width(width)
                        .let { if (surfaceBackground) it.background(bg) else it }
                        .testTag("swipe"),
                ) {
                    ChatRowSwipe(
                        start,
                        ChatRowAction.Archive,
                        onAction,
                        activeSwipe = activeSwipe(),
                        deleteAction = delete,
                    ) { modifier ->
                        Box(
                            modifier
                                .fillMaxWidth()
                                .height(height)
                                .let { if (surfaceBackground) it.background(bg) else it }
                                .let {
                                    if (onClick != null) it.clickable(onClick = onClick) else it
                                }
                                .let {
                                    if (foregroundTag != null) it.testTag(foregroundTag) else it
                                },
                        )
                    }
                }
            }
            if (themed) OkouTheme(dark = dark) { wrap(content) } else wrap(content)
        }
        return tag("swipe")
    }

    /** Counts the white glyph's pixels: brighter than every action fill and the surface's edge. */
    private fun glyphPixels(
        row: SemanticsNodeInteraction,
        fromLeft: Boolean,
        columns: IntRange,
        rows: IntRange = 18 until 38,
    ): Int {
        val pixels = row.captureToImage().toPixelMap()
        return columns.sumOf { distance ->
            val x = if (fromLeft) distance else pixels.width - distance - 1
            rows.count { y -> pixels[x, y].luminance() > .9f && pixels[x, y] != pixels[x, 2] }
        }
    }
}
