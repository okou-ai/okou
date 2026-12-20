package ai.okou.android

import ai.okou.android.chat.ComposerMentionRows
import ai.okou.android.chat.ComposerMentionSource
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerSuggestionPopup
import ai.okou.android.chat.ComposerWorkflowRows
import ai.okou.android.chat.ComposerWorkflowSnapshot
import ai.okou.android.chat.ComposerWorkflowState
import ai.okou.android.chat.MentionCandidate
import ai.okou.android.chat.WorkflowCandidates
import ai.okou.android.chat.WorkflowMatch
import ai.okou.android.workflows.ComposerWorkflow
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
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
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerSuggestionPopupMotionTest {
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

    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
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
        compose.onNodeWithTag("editor").assertIsFocused()
        assertTrue(popupWindows().isEmpty())

        compose.runWithManualClock {
            trigger { active = TestSuggestion.Workflow("/release-check") }
            drawFrame()
            compose.onNodeWithTag("editor").assertIsFocused()
            val openWindow = popupWindows().single()
            assertTrue(
                "Suggestion popup must remain non-focusable",
                openWindow.hasFlag(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE),
            )
            assertFalse(
                "Open suggestion popup must remain touchable",
                openWindow.hasFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            )
            val popupNode = compose.onNodeWithTag("composer-workflow-popup")
            val midEnterBottom = popupNode.bottomInWindow()
            assertTrue(
                "Translated popup bottom ($midEnterBottom) must fit inside popup height (${openWindow.height})",
                midEnterBottom <= openWindow.height.toFloat() + 0.5f,
            )

            settleMotion()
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

            trigger { active = null }
            repeat(2) { drawFrame() }
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            compose.onNodeWithText("/release-check").assertDoesNotExist()
            compose.onNodeWithTag("editor").assertIsFocused()
            val exitingWindow = popupWindows().single()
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

            settleMotion()
            assertTrue(
                "Exiting suggestion popup window must tear down after settle",
                popupWindows().isEmpty(),
            )
            assertEquals(0, clicks)
        }
    }

    @Test
    fun reopeningMidExitReversesSmoothlyFromCurrentProgress() {
        var active by mutableStateOf<TestSuggestion?>(TestSuggestion.Workflow("/first"))
        var clicks = 0
        setPopup({ active }, onClick = { clicks++ })

        val popupNode = compose.onNodeWithTag("composer-workflow-popup")
        popupNode.assertIsDisplayed()
        val restingBottom = popupNode.bottomInWindow()

        compose.runWithManualClock {
            trigger { active = null }
            repeat(4) { drawFrame() }
            popupNode.assertDoesNotExist()
            assertTrue(
                popupWindows().single().hasFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            )

            trigger { active = TestSuggestion.Workflow("/second") }
            drawFrame()
            assertFalse(
                popupWindows().single().hasFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            )
            compose.onNodeWithText("/second").assertIsDisplayed()
            val reversingBottom = popupNode.bottomInWindow()
            assertTrue(
                "Reopened popup should reverse from mid-exit ($reversingBottom > $restingBottom)",
                reversingBottom > restingBottom + 0.5f,
            )

            settleMotion()
            assertTrue(abs(popupNode.bottomInWindow() - restingBottom) <= 1f)
        }

        compose.onNodeWithText("/second").performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun switchingBetweenWorkflowAndMentionUpdatesInPlaceWithoutOverlappingPopups() {
        var active by mutableStateOf<TestSuggestion?>(TestSuggestion.Workflow("/release"))
        setPopup({ active })

        compose.onNodeWithTag("composer-workflow-popup").assertIsDisplayed()
        assertEquals(1, popupWindows().size)

        compose.runWithManualClock {
            trigger { active = TestSuggestion.Mention("@Design") }
            drawFrame()
            assertEquals(
                "Switching suggestion modes must reuse one popup window without overlap",
                1,
                popupWindows().size,
            )
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            compose.onNodeWithTag("composer-mention-popup").assertIsDisplayed()
            compose.onNodeWithText("@Design").assertIsDisplayed()
        }
    }

    @Test
    fun reducedMotionOpensAndClosesImmediatelyWithoutExitFrames() {
        scale.floatValue = 0f
        var active by mutableStateOf<TestSuggestion?>(null)
        setPopup({ active })

        compose.runWithManualClock {
            trigger { active = TestSuggestion.Workflow("/instant") }
            drawFrame()
            val window = popupWindows().single()
            val popupNode = compose.onNodeWithTag("composer-workflow-popup")
            popupNode.assertIsDisplayed()
            val gapPx = with(compose.density) { 8.dp.toPx() }
            assertTrue(
                "Zero animation scale must open directly at resting position",
                abs((window.height - popupNode.bottomInWindow()) - gapPx) <= 2f,
            )

            trigger { active = null }
            drawFrame()
            popupNode.assertDoesNotExist()
            assertTrue(
                "Zero animation scale must drop the suggestion popup immediately",
                popupWindows().isEmpty(),
            )
        }
    }

    @Test
    fun pausingDestinationDropsSuggestionPopupImmediatelyWithoutExitAnimation() {
        var maxState by mutableStateOf(Lifecycle.State.RESUMED)
        setScaledContent {
            ScopedEntryLifecycleOwner(maxState) { TestPopup(TestSuggestion.Workflow("/paused")) }
        }

        compose.onNodeWithTag("composer-workflow-popup").assertIsDisplayed()
        assertEquals(1, popupWindows().size)

        compose.runWithManualClock {
            trigger { maxState = Lifecycle.State.STARTED }
            drawFrame()
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            assertTrue(
                "Leaving RESUMED must drop the suggestion popup immediately",
                popupWindows().isEmpty(),
            )
        }
    }

    @Test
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
            ComposerWorkflowState(
                snapshot = ComposerWorkflowSnapshot(listOf(workflow), recent = emptyList()),
                failed = false,
            )
        val workflowCandidates =
            WorkflowCandidates(all = listOf(WorkflowMatch(workflow, emptyList(), rank = 0)))
        val mentionTarget = ComposerMentionTarget.Project("proj-1", "Design")
        val mentionCandidates = listOf(MentionCandidate(mentionTarget, position = 0, match = null))
        compose.setContent {
            OkouTheme(false) {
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
        }

        val noClickAction =
            SemanticsMatcher("does not have OnClick action") {
                SemanticsActions.OnClick !in it.config
            }
        compose.onNodeWithText("/release-check").assertIsDisplayed().assert(noClickAction)
        compose
            .onNodeWithContentDescription("Design, Project")
            .assertIsDisplayed()
            .assert(noClickAction)
        assertFalse(workflowClicks > 0)
        assertFalse(mentionClicks > 0)
    }

    @Test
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
        val row = compose.onNodeWithContentDescription("Design, Project")
        row.assertIsSelected()
        compose.runOnIdle { keyboard = false }
        row.assertIsDisplayed().assertIsNotSelected()
    }

    private fun setScaledContent(content: @Composable () -> Unit) {
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) { content() }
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

    private fun settleMotion() {
        compose.mainClock.advanceTimeBy(OkouMotion.Short3.toLong() + 32)
        compose.waitForIdle()
    }

    private fun SemanticsNodeInteraction.bottomInWindow(): Float =
        fetchSemanticsNode().boundsInWindow.bottom

    private fun View.hasFlag(flag: Int): Boolean = (popupFlags(this) and flag) != 0

    private fun popupWindows() =
        WindowInspector.getGlobalWindowViews().filter {
            (it.layoutParams as? WindowManager.LayoutParams)?.type ==
                WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
        }

    private fun popupFlags(view: View): Int =
        (view.layoutParams as WindowManager.LayoutParams).flags

    private fun trigger(update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
    }

    private fun drawFrame() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }
}
