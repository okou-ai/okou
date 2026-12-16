package ai.okou.android

import ai.okou.android.api.generated.ComposerWorkflowsItem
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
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
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    val editor = rememberTextFieldState()
                    Box {
                        BasicTextField(
                            state = editor,
                            modifier = Modifier.focusRequester(editorFocus).testTag("editor"),
                        )
                        ComposerSuggestionPopup(
                            state = active,
                            anchor = IntRect(16, 420, 360, 500),
                            heightLimit = 200,
                            tag = TestSuggestion::tag,
                        ) { suggestion, interactive ->
                            SideEffect {
                                lastRenderedLabel = suggestion.label
                                lastRenderedInteractive = interactive
                            }
                            Text(
                                suggestion.label,
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .height(56.dp)
                                        .then(
                                            if (interactive) Modifier.clickable { clicks++ }
                                            else Modifier,
                                        ),
                            )
                        }
                    }
                }
            }
        }

        compose.runOnIdle { assertTrue(editorFocus.requestFocus()) }
        compose.onNodeWithTag("editor").assertIsFocused()
        assertTrue(popupWindows().isEmpty())

        compose.mainClock.autoAdvance = false
        try {
            trigger { active = TestSuggestion.Workflow("/release-check") }
            drawFrame()
            compose.onNodeWithTag("editor").assertIsFocused()
            val openWindow = popupWindows().single()
            val openFlags = popupFlags(openWindow)
            assertTrue(
                "Suggestion popup must remain non-focusable",
                (openFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0,
            )
            assertEquals(
                "Open suggestion popup must remain touchable",
                0,
                openFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            )
            val popupNode = compose.onNodeWithTag("composer-workflow-popup")
            val midEnterBottom = popupNode.fetchSemanticsNode().boundsInWindow.bottom
            assertTrue(
                "Translated popup bottom ($midEnterBottom) must fit inside popup height (${openWindow.height})",
                midEnterBottom <= openWindow.height.toFloat() + 0.5f,
            )

            compose.mainClock.advanceTimeBy(OkouMotion.Short3.toLong() + 32)
            compose.waitForIdle()
            val restingBottom = popupNode.fetchSemanticsNode().boundsInWindow.bottom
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
            val exitingFlags = popupFlags(exitingWindow)
            assertTrue(
                "Exiting suggestion popup must stay non-focusable",
                (exitingFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0,
            )
            assertTrue(
                "Exiting suggestion popup must immediately become non-touchable",
                (exitingFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0,
            )
            assertEquals(
                "Exiting popup must retain the last rendered snapshot instead of flashing empty",
                "/release-check",
                lastRenderedLabel,
            )
            assertEquals(false, lastRenderedInteractive)

            compose.mainClock.advanceTimeBy(OkouMotion.Short3.toLong() + 32)
            compose.waitForIdle()
            assertTrue(
                "Exiting suggestion popup window must tear down after settle",
                popupWindows().isEmpty(),
            )
            assertEquals(0, clicks)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reopeningMidExitReversesSmoothlyFromCurrentProgress() {
        var active by mutableStateOf<TestSuggestion?>(TestSuggestion.Workflow("/first"))
        var clicks = 0
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    ComposerSuggestionPopup(
                        state = active,
                        anchor = IntRect(16, 420, 360, 500),
                        heightLimit = 200,
                        tag = TestSuggestion::tag,
                    ) { suggestion, interactive ->
                        Text(
                            suggestion.label,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .height(56.dp)
                                    .then(
                                        if (interactive) Modifier.clickable { clicks++ }
                                        else Modifier,
                                    ),
                        )
                    }
                }
            }
        }

        val popupNode = compose.onNodeWithTag("composer-workflow-popup")
        popupNode.assertIsDisplayed()
        val restingBottom = popupNode.fetchSemanticsNode().boundsInWindow.bottom

        compose.mainClock.autoAdvance = false
        try {
            trigger { active = null }
            repeat(4) { drawFrame() }
            popupNode.assertDoesNotExist()
            assertEquals(1, popupWindows().size)
            assertTrue(
                (popupFlags(popupWindows().single()) and
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0,
            )

            trigger { active = TestSuggestion.Workflow("/second") }
            drawFrame()
            assertEquals(1, popupWindows().size)
            assertEquals(
                0,
                popupFlags(popupWindows().single()) and
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            )
            compose.onNodeWithText("/second").assertIsDisplayed()
            val reversingBottom = popupNode.fetchSemanticsNode().boundsInWindow.bottom
            assertTrue(
                "Reopened popup should reverse from mid-exit ($reversingBottom > $restingBottom)",
                reversingBottom > restingBottom + 0.5f,
            )

            compose.mainClock.advanceTimeBy(OkouMotion.Short3.toLong() + 32)
            compose.waitForIdle()
            assertTrue(
                abs(popupNode.fetchSemanticsNode().boundsInWindow.bottom - restingBottom) <= 1f,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }

        compose.onNodeWithText("/second").performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun switchingBetweenWorkflowAndMentionUpdatesInPlaceWithoutOverlappingPopups() {
        var active by mutableStateOf<TestSuggestion?>(TestSuggestion.Workflow("/release"))
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    ComposerSuggestionPopup(
                        state = active,
                        anchor = IntRect(16, 420, 360, 500),
                        heightLimit = 200,
                        tag = TestSuggestion::tag,
                    ) { suggestion, _ ->
                        Text(suggestion.label, Modifier.fillMaxWidth().height(56.dp))
                    }
                }
            }
        }

        compose.onNodeWithTag("composer-workflow-popup").assertIsDisplayed()
        assertEquals(1, popupWindows().size)

        compose.mainClock.autoAdvance = false
        try {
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reducedMotionOpensAndClosesImmediatelyWithoutExitFrames() {
        scale.floatValue = 0f
        var active by mutableStateOf<TestSuggestion?>(null)
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    ComposerSuggestionPopup(
                        state = active,
                        anchor = IntRect(16, 420, 360, 500),
                        heightLimit = 200,
                        tag = TestSuggestion::tag,
                    ) { suggestion, _ ->
                        Text(suggestion.label, Modifier.fillMaxWidth().height(56.dp))
                    }
                }
            }
        }

        compose.mainClock.autoAdvance = false
        try {
            trigger { active = TestSuggestion.Workflow("/instant") }
            drawFrame()
            val window = popupWindows().single()
            val popupNode = compose.onNodeWithTag("composer-workflow-popup")
            popupNode.assertIsDisplayed()
            val gapPx = with(compose.density) { 8.dp.toPx() }
            assertTrue(
                "Zero animation scale must open directly at resting position",
                abs(
                    (window.height - popupNode.fetchSemanticsNode().boundsInWindow.bottom) - gapPx,
                ) <= 2f,
            )

            trigger { active = null }
            drawFrame()
            popupNode.assertDoesNotExist()
            assertTrue(
                "Zero animation scale must drop the suggestion popup immediately",
                popupWindows().isEmpty(),
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun pausingDestinationDropsSuggestionPopupImmediatelyWithoutExitAnimation() {
        var maxState by mutableStateOf(Lifecycle.State.RESUMED)
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    ScopedEntryLifecycleOwner(maxState) {
                        ComposerSuggestionPopup(
                            state = TestSuggestion.Workflow("/paused"),
                            anchor = IntRect(16, 420, 360, 500),
                            heightLimit = 200,
                            tag = TestSuggestion::tag,
                        ) { suggestion, _ ->
                            Text(suggestion.label, Modifier.fillMaxWidth().height(56.dp))
                        }
                    }
                }
            }
        }

        compose.onNodeWithTag("composer-workflow-popup").assertIsDisplayed()
        assertEquals(1, popupWindows().size)

        compose.mainClock.autoAdvance = false
        try {
            trigger { maxState = Lifecycle.State.STARTED }
            drawFrame()
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            assertTrue(
                "Leaving RESUMED must drop the suggestion popup immediately",
                popupWindows().isEmpty(),
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun nonInteractiveWorkflowAndMentionRowsSuppressClicksWhileKeepingLabelsVisible() {
        var workflowClicks = 0
        var mentionClicks = 0
        val workflow =
            ComposerWorkflowsItem(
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
