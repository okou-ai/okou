package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.chat.ComposerDestination as Destination
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.*
import android.view.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import java.util.concurrent.atomic.AtomicReference
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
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

    @Test
    fun firstSendTucksTheSelectedChipAndRejectionBringsItBackWithoutMovingTheLayout() {
        val project = mutableStateOf<String?>("Research")
        val applied = AtomicReference<String?>()
        showComposer(
            project,
            onSelect = { error("The exiting chip must not open the picker") },
            layoutDirection = LayoutDirection.Rtl,
        ) {
            applied.set(it)
        }
        val hint = unmergedTag("composer_destination")
        val card = tag("card")
        val transcript = tag("transcript")
        val initialHint = hint.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val initialCard = card.bounds()
        val initialTranscript = transcript.bounds()
        compose.runWithManualClock {
            setDestination(project, applied, null)
            advance(96)
            val exitingBounds =
                hint
                    .assertIsDisplayed()
                    .assertHasNoClickAction()
                    .assert(Matcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
                    .fetchSemanticsNode()
                    .boundsInRoot
            assertEquals(initialHint.right, exitingBounds.right, 1f)
            assertTrue(exitingBounds.width < initialHint.width)
            assertTrue(exitingBounds.bottom > initialHint.bottom)
            hint.performTouchInput { click() }
            advanceAndSettle(160)
            hint.assertDoesNotExist()
            setDestination(project, applied, "Research")
            advance(80)
            val returningBounds = hint.assertHasClickAction().fetchSemanticsNode().boundsInRoot
            assertTrue(returningBounds.bottom > initialHint.bottom)
            advance(160)
            assertEquals(initialHint, hint.fetchSemanticsNode().boundsInRoot)
            assertEquals(initialCard, card.bounds())
            assertEquals(initialTranscript, transcript.bounds())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h320dp")
    fun filterReopenedDuringExitShowsTheNewSelectionAndTakesBack() {
        val state = mutableStateOf(ChatListUiState())
        setScaledContent {
            WorkspaceToolbarActions(
                showFilter = true,
                listState = state,
                selectFilter = { state.value = state.value.withUpdates(filter = it) },
                markAllRead = null,
                filterFocus = remember { FocusRequester() },
                openProjectCreation = null,
            )
        }
        val trigger = tag("chat_list_filter")
        val menu = tag("workspace_popup")
        val unread = node(hasText("Unread") and inTag("workspace_popup"))
        trigger.performClick()
        menu.assertIsDisplayed().assertWidthIsEqualTo(244.dp)
        compose.runWithManualClock {
            unread.assertIsNotSelected().performClick()
            drawPopupFrame()
            menu.assertDoesNotExist()
            val exiting = testPopupWindows().single()
            trigger.assert(stateDesc("Unread")).performClick()
            drawPopupFrame()
            unread.assertIsSelected().assertIsEnabled()
            onIdle {
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    assertTrue(exiting.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_BACK)))
                }
            }
            drawPopupFrame()
            menu.assertDoesNotExist()
        }
        trigger.assertIsDisplayed().assert(stateDesc("Unread"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun switchingBetweenWorkflowAndMentionUpdatesInPlaceWithoutOverlappingPopups() {
        var active by mutableStateOf<TestSuggestion?>(TestSuggestion.Workflow("/release"))
        setPopup({ active })
        tag("composer-workflow-popup").assertIsDisplayed()
        assertEquals(1, testPopupWindows().size)
        compose.runWithManualClock {
            updateAndSettle { active = TestSuggestion.Mention("@Design") }
            drawPopupFrame()
            val message = "Switching suggestion modes must reuse one popup window without overlap"
            assertEquals(message, 1, testPopupWindows().size)
            tag("composer-workflow-popup").assertDoesNotExist()
            assertDisplayed(tag("composer-mention-popup"), text("@Design"))
        }
    }

    private fun showComposer(
        project: State<String?>,
        endInset: Dp = 0.dp,
        onSelect: (() -> Unit)? = null,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        onDestinationApplied: (String?) -> Unit = {},
    ) = compose.setContent {
        val destination =
            project.value?.let { Destination(it, UiR.drawable.okou_ic_folder, endInset, onSelect) }
        CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
            MaterialTheme(colorScheme = lightColorScheme(secondaryContainer = Color.Black)) {
                Column(Modifier.fillMaxSize().background(Color.White)) {
                    Box(Modifier.weight(1f).fillMaxWidth().testTag("transcript"))
                    ComposerDestinationOverlay(destination) {
                        Box(Modifier.fillMaxWidth().height(56.dp).testTag("card"))
                    }
                }
            }
        }
        SideEffect { onDestinationApplied(destination?.name) }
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

    private fun setScaledContent(content: @Composable () -> Unit) = compose.setOkouContent {
        CompositionLocalProvider(LocalPlatformAnimationScale provides motion.state) {
            content()
        }
    }

    private fun setPopup(state: () -> TestSuggestion?, onClick: (() -> Unit)? = null) =
        setScaledContent {
            TestPopup(state(), onClick = onClick)
        }

    @Composable
    private fun TestPopup(
        state: TestSuggestion?,
        onClick: (() -> Unit)? = null,
        onRender: ((TestSuggestion, Boolean) -> Unit)? = null,
    ) =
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

    private fun drawPopupFrame() = nextFrameAndSettle()
}
