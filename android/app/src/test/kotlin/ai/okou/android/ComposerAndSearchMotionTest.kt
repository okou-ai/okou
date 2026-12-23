package ai.okou.android

import ai.okou.android.chat.ComposerDestination
import ai.okou.android.chat.ComposerDestinationOverlay
import ai.okou.android.chat.ComposerMentionRows
import ai.okou.android.chat.ComposerMentionSource
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerSuggestionPopup
import ai.okou.android.chat.ComposerWorkflowRows
import ai.okou.android.chat.MentionCandidate
import ai.okou.android.chat.WorkflowCandidates
import ai.okou.android.chat.WorkflowMatch
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowSnapshot
import ai.okou.android.workflows.WorkflowDirectoryState
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerAndSearchMotionTest : ComposeRuleFixture {
    private sealed interface TestSuggestion {
        val tag: String
        val label: String

        data class Workflow(override val label: String) : TestSuggestion {
            override val tag: String = "composer-workflow-popup"
        }

        data class Mention(override val label: String) : TestSuggestion {
            override val tag: String = "composer-mention-popup"
        }
    }

    private val motion = TestMotionDurationScale()

    @get:Rule override val compose = createComposeRule(ComposeUiTestConfig(motion))
    private val search = mutableStateOf(false)

    @Test
    fun reducedMotionPreservesTheActiveSegmentAndProgressSemantics() {
        motion.scaleFactor = 0f
        setScaledContent { ContentReadProgress(R.string.chat_loading, visible = true) }
        val indicator = compose.onNodeWithContentDescription("Loading chats…")
        assertEquals(
            ProgressBarRangeInfo.Indeterminate,
            indicator.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo],
        )
        val pixels = indicator.captureToImage().toPixelMap()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        assertEquals(colors.primary, pixels[pixels.width / 8, pixels.height / 2])
        assertEquals(colors.secondaryContainer, pixels[pixels.width * 3 / 4, pixels.height / 2])
    }

    @Test
    fun interruptedFadesKeepTheSpecifiedTimingAndTheNativeIndicatorPhase() {
        val visible = mutableStateOf(false)
        val startReference = mutableStateOf(false)
        compose.setContent {
            MaterialTheme(
                colorScheme =
                    lightColorScheme(primary = Color.Black, secondaryContainer = Color.Red),
            ) {
                Column(Modifier.width(200.dp)) {
                    Box(
                        Modifier.fillMaxWidth()
                            .height(8.dp)
                            .background(Color.White)
                            .testTag("subject"),
                    ) {
                        ContentReadProgress(
                            R.string.chat_loading,
                            visible = visible.value,
                            modifier = Modifier.testTag("bar"),
                        )
                    }
                    Box(
                        Modifier.fillMaxWidth()
                            .height(8.dp)
                            .background(Color.White)
                            .testTag("reference"),
                    ) {
                        if (startReference.value) {
                            LinearProgressIndicator(
                                Modifier.fillMaxWidth().height(4.dp),
                                strokeCap = StrokeCap.Round,
                            )
                        }
                    }
                }
            }
        }
        val subject = compose.onNodeWithTag("subject")
        val bar = compose.onNodeWithTag("bar")
        val description = compose.onNodeWithContentDescription("Loading chats…")
        val range =
            compose.onNode(
                hasAnyAncestor(hasTestTag("subject")) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
                useUnmergedTree = true,
            )

        fun opacityAtCurrentPhase(): Float {
            val actual = subject.captureToImage().toPixelMap()
            val reference = compose.onNodeWithTag("reference").captureToImage().toPixelMap()
            val y = actual.height / 4
            val opacity = 1f - (0 until actual.width).minOf { actual[it, y].blue }
            for (x in 0 until actual.width) {
                val expected = 1f - (1f - reference[x, y].red) * opacity
                assertEquals("Activity segment at x=$x", expected, actual[x, y].red, 0.035f)
            }
            return opacity
        }

        fun advance(millis: Long) {
            compose.mainClock.advanceTimeBy(millis)
            compose.waitForIdle()
        }

        fun startFade(show: Boolean): Float {
            var previous = opacityAtCurrentPhase()
            compose.runOnIdle {
                visible.value = show
                if (show) startReference.value = true
            }
            // Composition and drawing can take a frame to observe a new target. Anchor the
            // elapsed time to the first rendered step in the new direction.
            repeat(5) {
                advance(16)
                val current = opacityAtCurrentPhase()
                if (if (show) current > previous else current < previous) return previous
                previous = current
            }
            error("Fade did not start toward visible=$show")
        }

        compose.runWithManualClock {
            assertEquals(0f, startFade(true), 0.01f)
            description.assertExists()
            range.assertExists()
            advance(32)
            val entering = opacityAtCurrentPhase()
            assertEquals("Entry at 48 ms of the press ease-out", 0.47f, entering, 0.035f)

            // The read settles before entry completes. Its semantics end with that read.
            val exitStart = startFade(false)
            description.assertDoesNotExist()
            range.assertDoesNotExist()
            assertTrue(exitStart >= entering && exitStart < 1f)
            advance(48)
            val exiting = opacityAtCurrentPhase()
            assertEquals("Exit at 64 ms of the press ease-out", 0.397f, exiting / exitStart, 0.035f)

            val reversal = startFade(true)
            assertTrue("Reversal starts during exit", reversal > 0f && reversal <= exiting)
            advance(32)
            val returning = opacityAtCurrentPhase()
            assertEquals(
                "Reversed entry at 48 ms",
                0.47f,
                (returning - reversal) / (1f - reversal),
                0.05f,
            )
            advance(112)
            assertEquals(1f, opacityAtCurrentPhase(), 0.01f)
            range.assertExists()

            assertEquals(1f, startFade(false), 0.01f)
            // The end of an ease-out is too faint to see in a pixel, so look a little earlier.
            advance(96)
            assertTrue(opacityAtCurrentPhase() > 0f)
            advance(64)
            bar.assertDoesNotExist()
            assertEquals(0f, opacityAtCurrentPhase(), 0.01f)
        }
    }

    @Test
    fun toolbarAndBodiesFadeInOrderAndOutgoingContentCannotTakeFocusOrClicks() {
        val homeFocus = FocusRequester()
        var homeClicks = 0
        renderSearchPane {
            Box(Modifier.size(64.dp).focusGroup()) {
                Box(
                    Modifier.fillMaxSize()
                        .focusRequester(homeFocus)
                        .focusable()
                        .clickable { homeClicks++ }
                        .testTag("home control"),
                )
            }
        }
        val home = tag("home control")
        home.performTouchInput { click() }
        assertEquals(1, homeClicks)
        assertTrue(compose.runOnIdle { homeFocus.requestFocus() })
        val homeControl = centerOf("home control")
        val leading = centerOf("leading")
        val firstAction = centerOf("first action")
        val lastAction = centerOf("last action")
        val body = DpOffset(200.dp, 180.dp)
        assertEquals(Color.Red, pixel(frame(), body))

        compose.runWithManualClock {
            moveTo(searching = true)
            advance(32)
            val leaving = frame()
            val leavingBody = pixel(leaving, body)
            val leavingIcon = pixel(leaving, leading)
            assertFading(leavingBody)
            assertEquals(1f, leavingBody.red, 0.02f)
            assertFading(leavingIcon)
            assertEquals(1f, leavingIcon.blue, 0.02f)
            assertFading(pixel(leaving, firstAction))
            assertFading(pixel(leaving, lastAction))
            home.assertDoesNotExist()
            assertFalse(compose.runOnIdle { homeFocus.requestFocus() })
            tag("pane").performTouchInput {
                click(Offset(homeControl.x.toPx(), homeControl.y.toPx()))
            }
            assertEquals(1, homeClicks)

            advance(112)
            val entering = frame()
            val enteringBody = pixel(entering, body)
            assertFading(enteringBody)
            assertEquals(1f, enteringBody.blue, 0.02f)
            // The search field has grown over the action by now.
            assertActionHidden(pixel(entering, lastAction))
            advance(256)
            assertEquals(Color.Blue, pixel(frame(), body))

            moveTo(searching = false)
            advance(48)
            val closing = frame()
            assertFading(pixel(closing, body))
            assertActionHidden(pixel(closing, firstAction))
            assertActionHidden(pixel(closing, lastAction))
            advance(96)
            val returning = frame()
            assertFading(pixel(returning, body))
            assertFading(pixel(returning, firstAction))
            assertFading(pixel(returning, lastAction))
            advance(256)
            assertEquals(Color.Red, pixel(frame(), body))
        }
    }

    @Test
    fun rtlKeepsTheRightEdgeFixedAndExpandsTowardTheLeft() {
        renderSearchPane(direction = LayoutDirection.Rtl)
        // Home draws no field: the field grows from its empty slot as the home row fades out.
        val closed = compose.onNodeWithTag("workspace_search_field").getUnclippedBoundsInRoot()
        val startMarker = centerOf("leading")
        assertEquals(Color.Blue, pixel(frame(), startMarker))
        compose.runWithManualClock {
            moveTo(searching = true)
            compose.mainClock.advanceTimeBy(32)
            val leavingMarker = pixel(frame(), startMarker)
            assertFading(leavingMarker)
            assertEquals(1f, leavingMarker.blue, 0.02f)
            compose.mainClock.advanceTimeBy(64)
            val field = compose.onNodeWithTag("input")
            val midway = field.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(256)
            val open = field.getUnclippedBoundsInRoot()
            assertEquals(closed.right, midway.right)
            assertEquals(closed.right, open.right)
            assertEquals(closed.top, open.top)
            assertEquals(closed.bottom, open.bottom)
            assertTrue(open.left < midway.left && midway.left < closed.left)

            val openMarker = centerOf("input marker")
            assertEquals(Color.Red, pixel(frame(), openMarker))
            moveTo(searching = false)
            compose.mainClock.advanceTimeBy(32)
            val closingMarker = pixel(frame(), openMarker)
            assertFading(closingMarker)
            assertEquals(1f, closingMarker.red, 0.02f)
        }
    }

    @Test
    fun aLongDestinationAppearsAboveTheCardWithoutMovingTheEditorOrCoveringTheCloseControl() {
        val name = mutableStateOf<String?>(null)
        val endInset = 48.dp
        showComposer(name, endInset)
        val card = tag("card")
        val transcript = tag("transcript")
        val cardBounds = card.bounds()
        val transcriptBounds = transcript.bounds()
        compose.runOnIdle { name.value = "A very long destination title ".repeat(8) }
        val hint = tag("composer_destination", useUnmergedTree = true).assertIsDisplayed().bounds()
        assertEquals(cardBounds, card.bounds())
        assertEquals(transcriptBounds, transcript.bounds())
        assertEquals(cardBounds.left, hint.left)
        assertEquals(6f, (cardBounds.top - hint.bottom).value, 1f)
        assertTrue(hint.right <= cardBounds.right - endInset)
    }

    @Test
    fun firstSendTucksTheSelectedChipAndRejectionBringsItBackWithoutMovingTheLayout() {
        val project = mutableStateOf<String?>("Research")
        showComposer(
            project,
            onSelect = { error("The exiting chip must not open the picker") },
            layoutDirection = LayoutDirection.Rtl,
        )
        val hint = tag("composer_destination", useUnmergedTree = true)
        val card = tag("card")
        val transcript = tag("transcript")
        val host = tag("composer_host")
        val initialHint = hint.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val initialCard = card.bounds()
        val initialTranscript = transcript.bounds()
        val hostBounds = host.fetchSemanticsNode().boundsInRoot
        // The selected chip is the flat OkouChip capsule (a `gray-50` fill on a white page), so the
        // probe follows its darkest ink, the label and glyph, across the chip and its 8 dp tuck.
        val columns =
            (initialHint.left - hostBounds.left).toInt()..(initialHint.right - hostBounds.left)
                    .toInt()
        val rows =
            with(compose.density) {
                (initialHint.top - hostBounds.top).toInt()..(initialHint.bottom - hostBounds.top +
                            8.dp.toPx())
                        .toInt()
            }
        fun ink(): Float {
            val pixels = host.captureToImage().toPixelMap()
            var darkest = 1f
            for (x in columns) for (y in rows) darkest = minOf(darkest, pixels[x, y].red)
            return 1f - darkest
        }
        val restingInk = ink()
        fun opacity(): Float = ink() / restingInk

        fun awaitMotionFrame(changed: (Float) -> Boolean) {
            // Start elapsed time at the first drawn animation step after recomposition.
            repeat(5) {
                advanceFrame()
                if (changed(opacity())) return
            }
            error("The destination did not start animating")
        }

        compose.runWithManualClock {
            assertEquals(1f, opacity(), 0.01f)
            compose.runOnIdle { project.value = null }
            awaitMotionFrame { it < 0.99f }
            assertEquals("Selected colors are retained on exit", 0.981f, opacity(), 0.025f)
            advance(112)
            val opacityMidExit = opacity()
            assertEquals("Accelerating exit at 128ms", 0.467f, opacityMidExit, 0.035f)
            val exitingBounds =
                hint
                    .assertIsDisplayed()
                    .assertHasNoClickAction()
                    .assert(
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility),
                    )
                    .fetchSemanticsNode()
                    .boundsInRoot
            assertEquals(initialHint.right, exitingBounds.right, 1f)
            assertEquals(0.968f, exitingBounds.width / initialHint.width, 0.01f)
            val tuck = with(compose.density) { 8.dp.toPx() * (1f - opacityMidExit) }
            assertEquals(initialHint.bottom + tuck, exitingBounds.bottom, 1f)
            hint.performTouchInput { click() }
            advance(96)
            assertEquals(0f, opacity(), 0.01f)
            hint.assertDoesNotExist()

            compose.runOnIdle { project.value = "Research" }
            awaitMotionFrame { it > 0.05f }
            advance(48)
            assertEquals("Decelerating entry at 64ms", 0.764f, opacity(), 0.035f)
            val returningBounds = hint.assertHasClickAction().fetchSemanticsNode().boundsInRoot
            assertTrue(returningBounds.bottom > initialHint.bottom)
            advance(160)
            assertEquals(1f, opacity(), 0.01f)
            assertEquals(initialHint, hint.fetchSemanticsNode().boundsInRoot)
            assertEquals(initialCard, card.bounds())
            assertEquals(initialTranscript, transcript.bounds())
        }
    }

    @Test
    fun aFastRejectionReversesTheExitFromItsCurrentPosition() {
        val project = mutableStateOf<String?>("Research")
        val appliedDestination = AtomicReference<String?>()
        showComposer(project, onSelect = {}) { appliedDestination.set(it) }
        val hint = tag("composer_destination", useUnmergedTree = true)
        val initial = hint.fetchSemanticsNode().boundsInRoot
        compose.runWithManualClock {
            setDestination(project, appliedDestination, null)
            advance(96)
            val exiting = hint.assertHasNoClickAction().fetchSemanticsNode().boundsInRoot
            assertEquals(initial.left, exiting.left, 1f)
            assertTrue(exiting.bottom > initial.bottom + 1f)

            setDestination(project, appliedDestination, "Research")
            advance(48)
            val returning = hint.assertHasClickAction().fetchSemanticsNode().boundsInRoot
            assertTrue(returning.bottom > initial.bottom)
            assertTrue(returning.bottom < exiting.bottom)
            advance(200)
            assertEquals(initial, hint.fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test
    fun reducedMotionAppliesBothChangesOnTheStateChangeFrame() {
        motion.scaleFactor = 0f
        val project = mutableStateOf<String?>("Research")
        val appliedDestination = AtomicReference<String?>()
        showComposer(project, onSelect = {}) { appliedDestination.set(it) }
        val hint = tag("composer_destination", useUnmergedTree = true)
        val initial = hint.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.runWithManualClock {
            setDestination(project, appliedDestination, null)
            hint.assertDoesNotExist()
            setDestination(project, appliedDestination, "Research")
            assertEquals(initial, hint.assertHasClickAction().fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test
    fun enabledDestinationChipDrawsOnSecondaryContainerKeyboardFocusOutline() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.setContent {
            CompositionLocalProvider(
                LocalInputModeManager provides WorkspaceKeyboardInputModeManager,
            ) {
                OkouTheme(dark = false) {
                    Column(Modifier.fillMaxSize().background(colors.surface)) {
                        Box(Modifier.weight(1f).fillMaxWidth())
                        ComposerDestinationOverlay(
                            ComposerDestination(
                                "Research",
                                UiR.drawable.okou_ic_folder,
                                0.dp,
                                onSelect = {},
                            ),
                        ) {
                            Box(Modifier.fillMaxWidth().height(56.dp))
                        }
                    }
                }
            }
        }
        val chip = tag("composer_destination", useUnmergedTree = true)
        val before = chip.assertIsDisplayed().captureToImage().toPixelMap()
        chip.focus(assertSuccess = false).assertIsFocused()
        val after = chip.captureToImage().toPixelMap()
        assertTrue(
            "Enabled destination InputChip should draw an onSecondaryContainer keyboard focus outline",
            after.countColor(colors.onSecondaryContainer, tolerance = 0f) >
                before.countColor(colors.onSecondaryContainer, tolerance = 0f),
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun openingAndClosingAnimateLiftInsideGapAndRetainFrozenSnapshotNonInteractively() {
        var active by mutableStateOf<TestSuggestion?>(null)
        val editorFocus = FocusRequester()
        var lastRenderedLabel: String? = null
        var lastRenderedInteractive: Boolean? = null
        var clicks = 0
        setScaledContent {
            val editor = rememberTextFieldState()
            Box {
                BasicTextField(
                    state = editor,
                    modifier = Modifier.focusRequester(editorFocus).testTag("editor"),
                )
                TestPopup(
                    state = active,
                    onClick = { clicks++ },
                    onRender = { suggestion, interactive ->
                        lastRenderedLabel = suggestion.label
                        lastRenderedInteractive = interactive
                    },
                )
            }
        }

        compose.runOnIdle { assertTrue(editorFocus.requestFocus()) }
        tag("editor").assertIsFocused()
        assertTrue(testPopupWindows().isEmpty())

        compose.runWithManualClock {
            triggerPopup { active = TestSuggestion.Workflow("/release-check") }
            drawPopupFrame()
            tag("editor").assertIsFocused()
            val openWindow = testPopupWindows().single()
            assertTrue(
                "Suggestion popup must remain non-focusable",
                openWindow.hasFlag(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE),
            )
            assertFalse(
                "Open suggestion popup must remain touchable",
                openWindow.hasFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            )
            val popupNode = tag("composer-workflow-popup")
            val midEnterBottom = popupNode.bottomInWindow()
            assertTrue(
                "Translated popup bottom ($midEnterBottom) must fit inside popup height (${openWindow.height})",
                midEnterBottom <= openWindow.height.toFloat() + 0.5f,
            )

            settlePopupMotion()
            val restingBottom = popupNode.bottomInWindow()
            val gapPx = with(compose.density) { 8.dp.toPx() }
            assertTrue(
                "Popup should lift upward from mid-enter ($midEnterBottom) to rest ($restingBottom)",
                midEnterBottom > restingBottom + 0.5f,
            )
            assertTrue(
                "Popup window height (${openWindow.height}) must reserve the 8dp bottom gap ($gapPx) below $restingBottom",
                abs((openWindow.height - restingBottom) - gapPx) <= 2f,
            )
            assertEquals("/release-check", lastRenderedLabel)
            assertEquals(true, lastRenderedInteractive)

            triggerPopup { active = null }
            repeat(2) { drawPopupFrame() }
            assertMissing(popupNode, text("/release-check"))
            tag("editor").assertIsFocused()
            val exitingWindow = testPopupWindows().single()
            assertTrue(
                "Exiting suggestion popup must stay non-focusable",
                exitingWindow.hasFlag(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE),
            )
            assertTrue(
                "Exiting suggestion popup must immediately become non-touchable",
                exitingWindow.hasFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            )
            assertEquals(
                "Exiting popup must retain the last rendered snapshot instead of flashing empty",
                "/release-check",
                lastRenderedLabel,
            )
            assertEquals(false, lastRenderedInteractive)

            settlePopupMotion()
            assertTrue(
                "Exiting suggestion popup window must tear down after settle",
                testPopupWindows().isEmpty(),
            )
            assertEquals(0, clicks)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun reopeningMidExitReversesSmoothlyFromCurrentProgress() {
        var active by mutableStateOf<TestSuggestion?>(TestSuggestion.Workflow("/first"))
        var clicks = 0
        setPopup({ active }, onClick = { clicks++ })

        val popupNode = tag("composer-workflow-popup").assertIsDisplayed()
        val restingBottom = popupNode.bottomInWindow()

        compose.runWithManualClock {
            triggerPopup { active = null }
            repeat(4) { drawPopupFrame() }
            popupNode.assertDoesNotExist()
            assertTrue(
                testPopupWindows().single().hasFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            )

            triggerPopup { active = TestSuggestion.Workflow("/second") }
            drawPopupFrame()
            assertFalse(
                testPopupWindows().single().hasFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            )
            text("/second").assertIsDisplayed()
            val reversingBottom = popupNode.bottomInWindow()
            assertTrue(
                "Reopened popup should reverse from mid-exit ($reversingBottom > $restingBottom)",
                reversingBottom > restingBottom + 0.5f,
            )

            settlePopupMotion()
            assertTrue(abs(popupNode.bottomInWindow() - restingBottom) <= 1f)
        }

        text("/second").performClick()
        assertEquals(1, clicks)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun switchingBetweenWorkflowAndMentionUpdatesInPlaceWithoutOverlappingPopups() {
        var active by mutableStateOf<TestSuggestion?>(TestSuggestion.Workflow("/release"))
        setPopup({ active })

        tag("composer-workflow-popup").assertIsDisplayed()
        assertEquals(1, testPopupWindows().size)

        compose.runWithManualClock {
            triggerPopup { active = TestSuggestion.Mention("@Design") }
            drawPopupFrame()
            assertEquals(
                "Switching suggestion modes must reuse one popup window without overlap",
                1,
                testPopupWindows().size,
            )
            tag("composer-workflow-popup").assertDoesNotExist()
            assertDisplayed(tag("composer-mention-popup"), text("@Design"))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun reducedMotionOpensAndClosesImmediatelyWithoutExitFrames() {
        motion.scaleFactor = 0f
        var active by mutableStateOf<TestSuggestion?>(null)
        setPopup({ active })

        compose.runWithManualClock {
            triggerPopup { active = TestSuggestion.Workflow("/instant") }
            drawPopupFrame()
            val window = testPopupWindows().single()
            val popupNode = tag("composer-workflow-popup").assertIsDisplayed()
            val gapPx = with(compose.density) { 8.dp.toPx() }
            assertTrue(
                "Zero animation scale must open directly at resting position",
                abs((window.height - popupNode.bottomInWindow()) - gapPx) <= 2f,
            )

            triggerPopup { active = null }
            drawPopupFrame()
            popupNode.assertDoesNotExist()
            assertTrue(
                "Zero animation scale must drop the suggestion popup immediately",
                testPopupWindows().isEmpty(),
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun pausingDestinationDropsSuggestionPopupImmediatelyWithoutExitAnimation() {
        var maxState by mutableStateOf(Lifecycle.State.RESUMED)
        setScaledContent {
            ScopedEntryLifecycleOwner(maxState) { TestPopup(TestSuggestion.Workflow("/paused")) }
        }

        tag("composer-workflow-popup").assertIsDisplayed()
        assertEquals(1, testPopupWindows().size)

        compose.runWithManualClock {
            triggerPopup { maxState = Lifecycle.State.STARTED }
            drawPopupFrame()
            tag("composer-workflow-popup").assertDoesNotExist()
            assertTrue(
                "Leaving RESUMED must drop the suggestion popup immediately",
                testPopupWindows().isEmpty(),
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun nonInteractiveWorkflowAndMentionRowsSuppressClicksWhileKeepingLabelsVisible() {
        var workflowClicks = 0
        var mentionClicks = 0
        val workflow =
            ComposerWorkflow(
                id = "wf-1",
                name = "release-check",
                displayName = "Release check",
                description = "Verify release readiness",
            )
        val workflowState =
            WorkflowDirectoryState(
                snapshot = ComposerWorkflowSnapshot(listOf(workflow), recent = emptyList()),
                failed = false,
            )
        val workflowCandidates =
            WorkflowCandidates(all = listOf(WorkflowMatch(workflow, emptyList(), rank = 0)))
        val mentionTarget = ComposerMentionTarget.Project("proj-1", "Design")
        val mentionCandidates = listOf(MentionCandidate(mentionTarget, position = 0, match = null))
        compose.setOkouContent {
            Column {
                ComposerWorkflowRows(
                    state = workflowState,
                    candidates = workflowCandidates,
                    position = rememberLazyListState(),
                    highlighted = null,
                    focusableRows = false,
                    interactive = false,
                ) {
                    workflowClicks++
                }
                ComposerMentionRows(
                    source = ComposerMentionSource(emptyList(), emptyList()),
                    candidates = mentionCandidates,
                    position = rememberLazyListState(),
                    highlighted = null,
                    focusableRows = false,
                    interactive = false,
                ) {
                    mentionClicks++
                }
            }
        }

        text("/release-check").assertIsDisplayed().assertHasNoClickAction()
        desc("Design, Project").assertIsDisplayed().assertHasNoClickAction()
        assertFalse(workflowClicks > 0)
        assertFalse(mentionClicks > 0)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun returningToTouchClearsTheKeyboardMentionIndicator() {
        var keyboard by mutableStateOf(true)
        val project = ComposerMentionTarget.Project("proj-1", "Design")
        setScaledContent {
            val input =
                if (keyboard) WorkspaceKeyboardInputModeManager else LocalInputModeManager.current
            CompositionLocalProvider(LocalInputModeManager provides input) {
                ComposerMentionRows(
                    source = ComposerMentionSource(emptyList(), emptyList()),
                    candidates = listOf(MentionCandidate(project, position = 0, match = null)),
                    position = rememberLazyListState(),
                    highlighted = project,
                    focusableRows = false,
                ) {}
            }
        }
        val row = desc("Design, Project")
        row.assertIsSelected()
        compose.runOnIdle { keyboard = false }
        row.assertIsDisplayed().assertIsNotSelected()
    }

    private fun renderSearchPane(
        direction: LayoutDirection = LayoutDirection.Ltr,
        home: @Composable () -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    val transition = updateTransition(search.value)
                    WorkspaceSearchPane(
                        transition,
                        Modifier.size(400.dp, 320.dp).background(Color.White).testTag("pane"),
                        toolbar = {
                            WorkspaceListSearchToolbar(
                                widthDp = 400,
                                listWidth = null,
                                transition = it,
                                avatar = { Swatch(Color.Blue, "leading") },
                                searchBack = { Swatch(Color.Red, "back") },
                                // The toolbar composes the field only for the search state.
                                field = { modifier, _ ->
                                    Box(modifier.fillMaxWidth().height(48.dp).testTag("input")) {
                                        Box(
                                            Modifier.align(Alignment.CenterStart)
                                                .size(16.dp)
                                                .background(Color.Red)
                                                .testTag("input marker"),
                                        )
                                    }
                                },
                                actions = {
                                    Swatch(Color.Magenta, "first action")
                                    Swatch(Color.Magenta, "last action")
                                },
                            )
                        },
                    ) { searching ->
                        Box(
                            Modifier.fillMaxSize()
                                .background(if (searching) Color.Blue else Color.Red),
                        ) {
                            if (!searching) home()
                        }
                    }
                }
            }
        }
    }

    private fun moveTo(searching: Boolean) {
        // Search composes the field; Home brings back its row, led by the avatar.
        val tag = if (searching) "input" else "leading"
        compose.runOnIdle { search.value = searching }
        repeat(5) {
            advanceFrame()
            compose.waitForIdle()
            if (hasAny(hasTestTag(tag))) return
        }
        error("The toolbar did not switch to $tag within five frames")
    }

    private fun frame() = tag("pane").captureToImage().toPixelMap()

    private fun centerOf(tag: String): DpOffset {
        val bounds = tag(tag).bounds()
        return DpOffset((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
    }

    private fun pixel(frame: PixelMap, point: DpOffset): Color =
        with(compose.density) { frame[point.x.roundToPx(), point.y.roundToPx()] }

    /** Only the page or the search field's light fill shows where the header's action stands. */
    private fun assertActionHidden(color: Color) {
        val field = OkouLightColors.floatingControl
        assertTrue(
            "Expected no action over the page or the field, saw $color",
            color.red in field.red - 0.02f..1f &&
                color.green in field.green - 0.02f..1f &&
                color.blue in field.blue - 0.02f..1f,
        )
    }

    private fun assertFading(color: Color) {
        assertTrue(
            "Expected a partially transparent swatch, saw $color",
            color.green in 0.02f..0.98f,
        )
    }

    private fun showComposer(
        project: State<String?>,
        endInset: Dp = 0.dp,
        onSelect: (() -> Unit)? = null,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        onDestinationApplied: (String?) -> Unit = {},
    ) {
        compose.setContent {
            val destination =
                project.value?.let {
                    ComposerDestination(it, UiR.drawable.okou_ic_folder, endInset, onSelect)
                }
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                MaterialTheme(colorScheme = lightColorScheme(secondaryContainer = Color.Black)) {
                    Column(
                        Modifier.fillMaxSize().background(Color.White).testTag("composer_host"),
                    ) {
                        Box(Modifier.weight(1f).fillMaxWidth().testTag("transcript"))
                        ComposerDestinationOverlay(destination) {
                            Box(
                                Modifier.fillMaxWidth().height(56.dp).testTag("card"),
                            )
                        }
                    }
                }
            }
            SideEffect { onDestinationApplied(destination?.name) }
        }
    }

    private fun setDestination(
        project: MutableState<String?>,
        applied: AtomicReference<String?>,
        name: String?,
    ) {
        compose.runOnIdle { project.value = name }
        // Let the Android looper deliver the snapshot notification between clock steps.
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            if (applied.get() != name) advanceFrame()
            applied.get() == name
        }
    }

    private fun setScaledContent(content: @Composable () -> Unit) {
        compose.setOkouContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides motion.scaleState) {
                content()
            }
        }
    }

    private fun setPopup(
        state: () -> TestSuggestion?,
        onClick: (() -> Unit)? = null,
    ) = setScaledContent { TestPopup(state(), onClick = onClick) }

    @Composable
    private fun TestPopup(
        state: TestSuggestion?,
        onClick: (() -> Unit)? = null,
        onRender: ((TestSuggestion, Boolean) -> Unit)? = null,
    ) {
        ComposerSuggestionPopup(
            state = state,
            anchor = IntRect(16, 420, 360, 500),
            heightLimit = 200,
            tag = TestSuggestion::tag,
            title = { "Suggestions" },
            onDismiss = {},
        ) { suggestion, interactive ->
            onRender?.let { record -> SideEffect { record(suggestion, interactive) } }
            Text(
                suggestion.label,
                modifier =
                    Modifier.fillMaxWidth()
                        .height(56.dp)
                        .then(
                            if (interactive && onClick != null)
                                Modifier.clickable(onClick = onClick)
                            else Modifier,
                        ),
            )
        }
    }

    private fun settlePopupMotion() {
        compose.mainClock.advanceTimeBy(OkouMotion.pressMillis.toLong() + 32)
        compose.waitForIdle()
    }

    private fun SemanticsNodeInteraction.bottomInWindow(): Float =
        fetchSemanticsNode().boundsInWindow.bottom

    private fun View.hasFlag(flag: Int): Boolean =
        ((layoutParams as WindowManager.LayoutParams).flags and flag) != 0

    private fun triggerPopup(update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
    }

    private fun drawPopupFrame() {
        advanceFrame()
        compose.waitForIdle()
    }
}

@Composable
private fun Swatch(color: Color, tag: String) {
    Box(Modifier.size(48.dp).background(color).testTag(tag))
}
