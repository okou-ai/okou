package ai.okou.android.chat

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.OkouTypography
import ai.okou.android.TestOkouApplication
import ai.okou.android.resolvePalette
import ai.okou.android.runWithManualClock
import ai.okou.android.textLayoutResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ListItem
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = TestOkouApplication::class,
)
class ChatRowSwipeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bothLabelsAreClippedToTheMovingEdgeDuringDragAndReversal() {
        val actions = mutableListOf<ChatRowAction>()
        val row =
            setSwipeRow(height = 52.dp, surfaceBackground = true, onAction = { actions.add(it) })
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        // Only icon and text pixels are darker than the two light surfaces.
        val labelLuminance =
            minOf(colors.surface.luminance(), colors.secondaryContainer.luminance()) * 0.9f
        fun labelPixels(fromLeft: Boolean, start: Int, end: Int): Int {
            val pixels = row.captureToImage().toPixelMap()
            return (start until end).sumOf { distance ->
                val x = if (fromLeft) distance else pixels.width - distance - 1
                (16 until 36).count { y -> pixels[x, y].luminance() < labelLuminance }
            }
        }

        row.performTouchInput { down(center) }
        for (sign in listOf(1, -1)) {
            val fromLeft = sign > 0
            // A 50dp drag exposes 49dp, including the first 7dp of the label by the icon.
            row.performTouchInput { moveTo(center + Offset(sign * 50.dp.toPx(), 0f)) }
            assertEquals(0, labelPixels(fromLeft, 0, 16))
            assertTrue(labelPixels(fromLeft, 16, 34) > 0)
            assertEquals(0, labelPixels(fromLeft, 34, 42))
            val partial = labelPixels(fromLeft, 42, 49)
            assertTrue(partial > 0)
            assertEquals(0, labelPixels(fromLeft, 49, 112))
            row.performTouchInput { moveTo(center + Offset(sign * 60.dp.toPx(), 0f)) }
            assertTrue(labelPixels(fromLeft, 42, 57) > partial)
            assertEquals(0, labelPixels(fromLeft, 57, 112))
            row.performTouchInput { moveTo(center + Offset(sign * 50.dp.toPx(), 0f)) }
            assertEquals(partial, labelPixels(fromLeft, 42, 49))
        }
        row.performTouchInput { cancel() }
        assertEquals(0, labelPixels(fromLeft = false, start = 36, end = 112))
        assertTrue(actions.isEmpty())
    }

    @Test
    @Config(qualifiers = "de-rDE-w320dp-h640dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun oversizedEndLabelKeepsTheChatTitleStyleAndOuterIconSpaceInBothDirections() {
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val row =
            setSwipeRow(width = 128.dp, height = 80.dp, start = null) { content ->
                CompositionLocalProvider(
                    LocalLayoutDirection provides direction.value,
                    LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
                    content = content,
                )
            }
        val label = compose.onNodeWithText("Archivieren", useUnmergedTree = true)
        for (layout in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { direction.value = layout }
            val ltr = layout == LayoutDirection.Ltr
            row.performTouchInput {
                down(center)
                moveTo(center + Offset(if (ltr) -60.dp.toPx() else 60.dp.toPx(), 0f))
            }
            val bounds = row.getUnclippedBoundsInRoot()
            val text = label.getUnclippedBoundsInRoot()
            assertTrue("$layout label $text should exceed row $bounds", text.width > bounds.width)
            assertEquals(42.dp, if (ltr) bounds.right - text.right else text.left - bounds.left)
            val style = label.textLayoutResult().layoutInput.style
            assertEquals(OkouTypography.bodyLarge.fontSize, style.fontSize)
            assertEquals(OkouTypography.bodyLarge.lineHeight, style.lineHeight)
            assertEquals(OkouTypography.bodyLarge.fontWeight, style.fontWeight)
            compose.onNodeWithText("Archivieren").assertDoesNotExist()
            row.performTouchInput { cancel() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstArmedSampleAnimatesFromTheRestingColorsOnEitherSide() {
        val row = setSwipeRow(surfaceBackground = true)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val resting = colors.secondaryContainer.toArgb()
        val armed = colors.primary.toArgb()
        val unrevealed = revealedColor(row, 1)

        compose.waitForIdle()
        compose.runWithManualClock {
            row.performTouchInput { down(center) }
            for (sign in listOf(1, -1)) {
                // The first move, and the reversal in the same gesture, both clear the threshold.
                row.performTouchInput { moveTo(center + Offset(sign * 88.dp.toPx(), 0f)) }
                assertEquals(resting, firstVisibleColor(row, unrevealed, sign))
                compose.mainClock.advanceTimeBy(80)
                val inFlight = revealedColor(row, sign)
                assertTrue(inFlight != resting && inFlight != armed)
                compose.mainClock.advanceTimeBy(110)
                assertEquals(armed, revealedColor(row, sign))
            }
            row.performTouchInput { cancel() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ordinaryAndSelectedRowsUseTheMeasuredSwipeCapsulesInBothDirections() {
        val rowHeight = mutableStateOf(56.dp)
        val isSelected = mutableStateOf(false)
        val actions = mutableListOf<ChatRowAction>()
        compose.setContent {
            OkouTheme(dark = true) {
                // This test mounts a clickable ListItem directly in a non-scrollable Box, so
                // down(center) emits a synchronous Material press ripple whose API 35 native
                // RenderNodeAnimator advances on host wall-clock time under Robolectric.
                CompositionLocalProvider(LocalRippleConfiguration provides null) {
                    val backdrop =
                        if (isSelected.value) Color.Black else MaterialTheme.colorScheme.surface
                    Box(Modifier.width(300.dp).background(backdrop).testTag("swipe")) {
                        ChatRowSwipe(
                            ChatRowAction.MarkUnread,
                            ChatRowAction.Archive,
                            { actions.add(it) },
                        ) { modifier ->
                            ListItem(
                                selected = isSelected.value,
                                onClick = {},
                                shapes = chatRowShapes(),
                                modifier = modifier.fillMaxWidth().height(rowHeight.value),
                            ) {}
                        }
                    }
                }
            }
        }
        val row = compose.onNodeWithTag("swipe")
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
        fun assertPixel(location: String, expected: Color, actual: Color) {
            // Blending equal colors can round by one channel value at the clipped edge.
            val rounding = 1.01f / 255f
            assertTrue(
                "$location expected $expected, saw $actual",
                abs(actual.red - expected.red) <= rounding &&
                    abs(actual.green - expected.green) <= rounding &&
                    abs(actual.blue - expected.blue) <= rounding,
            )
        }

        for ((selected, height) in
            listOf(false, true).flatMap { selected ->
                listOf(56, 88).map { selected to it }
            }) {
            compose.runOnIdle {
                rowHeight.value = height.dp
                isSelected.value = selected
            }
            val resting = row.captureToImage().toPixelMap()
            val backdrop = if (selected) Color.Black else colors.surface
            val fill = if (selected) colors.secondaryContainer else colors.surface
            assertEquals(fill, resting[150, height / 2])
            val corner = if (height == 88) backdrop else fill
            assertEquals(corner, resting[16, 4])
            assertEquals(corner, resting[resting.width - 17, 4])

            for (sign in listOf(1, -1)) {
                row.performTouchInput {
                    down(center)
                    moveTo(center + Offset(sign * 112.dp.toPx(), 0f))
                }
                val pixels = row.captureToImage().toPixelMap()
                fun x(distance: Int) = if (sign > 0) distance else pixels.width - distance - 1
                val action = pixels[x(60), 2]
                assertTrue(action != backdrop && action != fill)
                assertEquals(backdrop, pixels[x(4), 4])
                assertEquals(if (height == 56) action else backdrop, pixels[x(16), 4])
                assertEquals(action, pixels[x(90), 2])
                assertEquals(fill, pixels[x(90), height / 2])
                assertEquals(if (height == 56) fill else action, pixels[x(104), 4])
                if (!selected) {
                    for (inset in 0 until height / 2) {
                        val farX = x(pixels.width - 1 - inset)
                        for (y in 0 until 6) {
                            assertPixel("Opposite cap ($farX, $y)", backdrop, pixels[farX, y])
                        }
                    }
                }
                // The row is back at its original pixel position even before the finger lifts.
                row.performTouchInput { moveTo(center + Offset(sign * 0.25f, 0f)) }
                val aligned = row.captureToImage().toPixelMap()
                for (inset in 0 until height / 2) {
                    val nearX = x(inset)
                    for (y in 0 until 6) {
                        assertPixel(
                            "Aligned cap ($nearX, $y)",
                            resting[nearX, y],
                            aligned[nearX, y],
                        )
                    }
                }
                row.performTouchInput {
                    moveTo(center + Offset(sign * 88.dp.toPx(), 0f))
                    cancel()
                }
                compose.waitUntil(
                    "Resting row restored after cancellation",
                    3_000,
                ) {
                    val restored = row.captureToImage().toPixelMap()
                    restored[150, height / 2] == fill &&
                        restored[16, 4] == corner &&
                        restored[restored.width - 17, 4] == corner
                }
            }
        }
        compose.runOnIdle { assertTrue(actions.isEmpty()) }
    }

    @Test
    fun longSwipesEaseIntoTheRevealLimitAndRetraceInBothLayoutDirections() {
        val layoutDirection = mutableStateOf(LayoutDirection.Ltr)
        val actions = mutableListOf<ChatRowAction>()
        val row =
            setSwipeRow(
                width = 360.dp,
                height = 52.dp,
                themed = false,
                foregroundTag = "swipe_foreground",
                onAction = { actions.add(it) },
            ) { content ->
                CompositionLocalProvider(
                    LocalLayoutDirection provides layoutDirection.value,
                    content = content,
                )
            }
        val foreground = compose.onNodeWithTag("swipe_foreground")
        val outward = listOf(40 to 40, 60 to 57, 72 to 66, 88 to 75, 112 to 86, 152 to 97)
        val path = outward + (168 to 100) + outward.asReversed()
        for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { layoutDirection.value = direction }
            val restingLeft = foreground.getUnclippedBoundsInRoot().left
            for (sign in listOf(-1, 1)) {
                row.performTouchInput { down(center) }
                for ((fingerDp, rowDp) in path) {
                    row.performTouchInput { moveTo(center + Offset(sign * fingerDp.dp.toPx(), 0f)) }
                    assertEquals(
                        "$direction swipe with ${sign * fingerDp}dp finger displacement",
                        restingLeft + (sign * rowDp).dp,
                        foreground.getUnclippedBoundsInRoot().left,
                    )
                }
                row.performTouchInput { up() }
                assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
                compose.runOnIdle { assertTrue(actions.isEmpty()) }

                row.performTouchInput {
                    down(center)
                    moveTo(center + Offset(sign * 73.dp.toPx(), 0f))
                    up()
                }
                val expected =
                    if ((sign > 0) == (direction == LayoutDirection.Ltr)) ChatRowAction.MarkRead
                    else ChatRowAction.Archive
                compose.runOnIdle {
                    assertEquals(listOf(expected), actions)
                    actions.clear()
                }
            }
        }
    }

    @Test
    fun theRowFollowsADragAndOnlyAnArmedReleaseCommits() {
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
                height = 52.dp,
                themed = false,
                foregroundTag = "swipe_foreground",
                onAction = { actions.add(it) },
            ) { content ->
                CompositionLocalProvider(LocalHapticFeedback provides feedback, content = content)
            }
        val foreground = compose.onNodeWithTag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left
        val thresholdHaptic = HapticFeedbackType.GestureThresholdActivate
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(-36.dp.toPx(), 0f))
        }
        assertEquals(restingLeft - 36.dp, foreground.getUnclippedBoundsInRoot().left)
        row.performTouchInput { moveTo(center + Offset(-71.dp.toPx(), 0f)) }
        compose.runOnIdle { assertEquals(emptyList<HapticFeedbackType>(), haptics) }
        row.performTouchInput { moveTo(center + Offset(-72.dp.toPx(), 0f)) }
        compose.runOnIdle {
            assertEquals(listOf(thresholdHaptic), haptics)
            assertEquals(emptyList<ChatRowAction>(), actions)
        }
        row.performTouchInput { moveTo(center + Offset(-104.dp.toPx(), 0f)) }
        assertEquals(restingLeft - 82.dp, foreground.getUnclippedBoundsInRoot().left)
        row.performTouchInput {
            moveTo(center + Offset(-64.dp.toPx(), 0f))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf(thresholdHaptic), haptics)
            assertEquals(emptyList<ChatRowAction>(), actions)
        }

        compose.runWithManualClock {
            row.performTouchInput {
                down(center)
                moveTo(center + Offset(40.dp.toPx(), 0f))
                moveTo(center + Offset(96.dp.toPx(), 80.dp.toPx()))
                moveTo(center + Offset(80.dp.toPx(), 0f))
                moveTo(center + Offset(56.dp.toPx(), 0f))
                // Only the finger travel clears the 1.5:1 direction check on release.
                moveTo(center + Offset(112.dp.toPx(), 72.dp.toPx()))
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(32)
            val releaseLeft = foreground.getUnclippedBoundsInRoot().left
            assertTrue("Expected displaced row: $releaseLeft", releaseLeft > restingLeft)
            row.performTouchInput { up() }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(32)
            compose.runOnIdle {
                assertEquals(List(3) { thresholdHaptic }, haptics)
                assertEquals(listOf(ChatRowAction.MarkRead), actions)
            }
            compose.mainClock.advanceTimeBy(64)
            val returningLeft = foreground.getUnclippedBoundsInRoot().left
            assertTrue(
                "Expected return: $releaseLeft -> $returningLeft -> $restingLeft",
                returningLeft > restingLeft && returningLeft < releaseLeft,
            )
            compose.mainClock.advanceTimeBy(200)
            assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedLocalSwipeKeepsArmedColorDuringReturnAndSnapsAtReducedMotion() {
        val scale = mutableFloatStateOf(1f)
        val startAction = mutableStateOf<ChatRowAction?>(ChatRowAction.MarkRead)
        val actions = mutableListOf<ChatRowAction>()
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    val bg = MaterialTheme.colorScheme.surface
                    Box(Modifier.width(300.dp).background(bg).testTag("swipe")) {
                        ChatRowSwipe(
                            startAction.value,
                            ChatRowAction.Archive,
                            { action ->
                                actions.add(action)
                                startAction.value = null
                            },
                        ) { modifier ->
                            Box(
                                modifier
                                    .fillMaxWidth()
                                    .height(56.dp)
                                    .background(bg)
                                    .testTag("swipe_foreground"),
                            )
                        }
                    }
                }
            }
        }
        val row = compose.onNodeWithTag("swipe")
        val foreground = compose.onNodeWithTag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left
        val armed = resolvePalette(OkouColorPalette.DEFAULT, dark = false).primary.toArgb()
        val unrevealed = revealedColor(row, 1)

        compose.waitForIdle()
        compose.runWithManualClock {
            row.performTouchInput { down(center) }
            row.performTouchInput { moveTo(center + Offset(88.dp.toPx(), 0f)) }
            firstVisibleColor(row, unrevealed, 1)
            compose.mainClock.advanceTimeBy(180)
            assertEquals(armed, revealedColor(row, 1))
            val releaseLeft = foreground.getUnclippedBoundsInRoot().left
            assertTrue(releaseLeft > restingLeft)
            row.performTouchInput { up() }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(64)
            val duringLeft = foreground.getUnclippedBoundsInRoot().left
            assertTrue(
                "Expected smooth return: $releaseLeft -> $duringLeft -> $restingLeft",
                duringLeft > restingLeft && duringLeft < releaseLeft,
            )
            assertEquals(armed, row.captureToImage().toPixelMap()[24, 5].toArgb())
            compose.mainClock.advanceTimeBy(220)
            assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)

            compose.runOnIdle {
                startAction.value = ChatRowAction.MarkRead
                scale.floatValue = 0f
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(32)
            row.performTouchInput { down(center) }
            row.performTouchInput { moveTo(center + Offset(88.dp.toPx(), 0f)) }
            firstVisibleColor(row, unrevealed, 1)
            row.performTouchInput { up() }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(32)
            assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
            compose.runOnIdle {
                assertEquals(listOf(ChatRowAction.MarkRead, ChatRowAction.MarkRead), actions)
            }
        }
    }

    @Test
    fun chatSwipeTransitionSlidesStartActionOutInLogicalEndDirection() {
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val transition = mutableStateOf<ChatSwipeTransition?>(null)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                val active = transition.value
                LaunchedEffect(active) { active?.settle(exit = true, keepAction = false) {} }
                Box(Modifier.width(300.dp).testTag("swipe")) {
                    ChatRowSwipe(
                        readAction = ChatRowAction.MarkRead,
                        archiveAction = ChatRowAction.Archive,
                        performAction = {},
                        activeSwipe = active,
                    ) { modifier ->
                        Box(modifier.fillMaxWidth().height(56.dp).testTag("swipe_foreground"))
                    }
                }
            }
        }
        val foreground = compose.onNodeWithTag("swipe_foreground")
        val thread =
            ConfirmedChat(
                id = "chat-1",
                projectId = null,
                title = "Chat",
                createdAt = "2026-12-06T00:00:00.000Z",
                updatedAt = "2026-12-06T00:00:00.000Z",
                sortAt = "2026-12-06T00:00:00.000Z",
                pinnedAt = null,
                archived = false,
                muted = false,
                renamedAt = null,
                pinOrder = null,
            )
        for (layout in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle {
                transition.value = null
                direction.value = layout
            }
            val restingLeft = foreground.getUnclippedBoundsInRoot().left
            compose.runWithManualClock {
                compose.runOnIdle {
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
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(32)
                val releaseLeft = foreground.getUnclippedBoundsInRoot().left
                compose.mainClock.advanceTimeBy(80)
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reducedMotionSnapsThresholdFeedbackAndReturnOffsetImmediately() {
        val scale = mutableFloatStateOf(0f)
        val row =
            setSwipeRow(surfaceBackground = true, foregroundTag = "swipe_foreground") { content ->
                CompositionLocalProvider(
                    LocalPlatformAnimationScale provides scale,
                    content = content,
                )
            }
        val foreground = compose.onNodeWithTag("swipe_foreground")
        val restingLeft = foreground.getUnclippedBoundsInRoot().left
        val armed = resolvePalette(OkouColorPalette.DEFAULT, dark = false).primary.toArgb()
        val unrevealed = revealedColor(row)

        compose.waitForIdle()
        compose.runWithManualClock {
            row.performTouchInput {
                down(center)
                moveTo(center + Offset(88.dp.toPx(), 0f))
            }
            assertEquals(armed, firstVisibleColor(row, unrevealed))

            row.performTouchInput {
                moveTo(center + Offset(50.dp.toPx(), 0f))
                up()
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(32)
            assertEquals(restingLeft, foreground.getUnclippedBoundsInRoot().left)
        }
    }

    private fun setSwipeRow(
        width: Dp = 300.dp,
        height: Dp = 56.dp,
        start: ChatRowAction? = ChatRowAction.MarkRead,
        end: ChatRowAction? = ChatRowAction.Archive,
        themed: Boolean = true,
        surfaceBackground: Boolean = false,
        foregroundTag: String? = null,
        onAction: (ChatRowAction) -> Unit = {},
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
                    ChatRowSwipe(start, end, onAction) { modifier ->
                        Box(
                            modifier
                                .fillMaxWidth()
                                .height(height)
                                .let { if (surfaceBackground) it.background(bg) else it }
                                .let {
                                    if (foregroundTag != null) it.testTag(foregroundTag) else it
                                },
                        )
                    }
                }
            }
            if (themed) OkouTheme(dark = false) { wrap(content) } else wrap(content)
        }
        return compose.onNodeWithTag("swipe")
    }

    private fun revealedColor(row: SemanticsNodeInteraction, sign: Int = 1): Int {
        val pixels = row.captureToImage().toPixelMap()
        val x = if (sign > 0) 64 else pixels.width - 65
        return pixels[x, 5].toArgb()
    }

    private fun firstVisibleColor(
        row: SemanticsNodeInteraction,
        unrevealed: Int,
        sign: Int = 1,
    ): Int {
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            val color = revealedColor(row, sign)
            if (color != unrevealed) return color
        }
        error("Swipe action on side $sign did not draw")
    }
}
