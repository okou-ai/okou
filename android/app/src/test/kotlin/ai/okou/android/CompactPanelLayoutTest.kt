package ai.okou.android

import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationQueueModal
import ai.okou.android.chat.CreateProjectSheet
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.FirstInputDestinationSheet
import ai.okou.android.chat.ProjectCreationEditor
import ai.okou.android.connectors.ConnectorCloseAction
import ai.okou.android.instructions.PersonalInstructionsSettings
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.ModelPickerSheet
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets as PlatformInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w480dp-h260dp")
class CompactPanelLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun shortProjectFormKeepsItsTitleAndCanSubmitAtLargeTextSize() = largeText {
        val editor = ProjectCreationEditor(restoreFocus = false)
        var submitted: String? = null
        compose.setContent {
            OkouTheme {
                CreateProjectSheet(editor, null, create = { submitted = it }, dismiss = {})
            }
        }

        val bar = compose.onNodeWithTag("compact-panel-top-app-bar")
        val before = bar.getUnclippedBoundsInRoot()
        compose.onNodeWithText("New Project").assertIsDisplayed()
        compose.onNodeWithContentDescription("Project name").performTextReplacement("Field notes")
        compose.onNodeWithText("Create").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(before, bar.getUnclippedBoundsInRoot())
        compose.runOnIdle { assertEquals("Field notes", submitted) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h180dp")
    fun shortModelPickerKeepsItsSelectionAndOffersKeyboardBackAtLargeTextSize() = largeText {
        val selected = mutableStateOf<String?>("model-12")
        val open = mutableStateOf(true)
        val choices =
            (1..12).map {
                DefaultModelChoice("model-$it", "Model $it", true, emptyList(), null, null)
            }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.setContent {
                OkouTheme {
                    if (open.value) {
                        ModelPickerSheet(
                            title = "Model",
                            choices = choices,
                            selectedId = selected.value,
                            effort = null,
                            fast = false,
                            select = { selected.value = it },
                            selectEffort = {},
                            selectFast = {},
                            dismiss = { open.value = false },
                        )
                    }
                }
            }
            val back = compose.onNodeWithContentDescription("Back")
            back.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).assertIsDisplayed()
            compose.onNodeWithText("Model 12").assertIsSelected().assertIsDisplayed()
            compose.onNodeWithText("Model").assertIsDisplayed()
            back
                .performSemanticsAction(SemanticsActions.RequestFocus)
                .assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithTag("model-picker").assertDoesNotExist()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h440dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactModelSaveFeedbackLeavesShortChoicesAvailable() {
        val choice = DefaultModelChoice("model", "Another model", true, emptyList(), null, null)
        val selected = mutableStateOf<String?>(null)
        val snackbar = SnackbarHostState()
        val failure = compose.activity.getString(R.string.chat_model_save_failed)
        compose.setContent {
            OkouTheme {
                ModelPickerSheet(
                    title = "Model",
                    choices = listOf(choice),
                    selectedId = selected.value,
                    effort = null,
                    fast = false,
                    select = { selected.value = it },
                    selectEffort = {},
                    selectFast = {},
                    dismiss = {},
                    snackbar = snackbar,
                )
            }
        }
        val row = compose.onNodeWithText(choice.label).assertIsDisplayed()
        val rowBounds = row.getUnclippedBoundsInRoot()
        row.performTouchInput { click() }.assertIsSelected()
        compose.runOnIdle {
            selected.value = null
            compose.activity.lifecycleScope.launch { snackbar.showFeedbackFailure(failure) }
        }
        val notice = compose.onNodeWithText(failure).assertIsDisplayed()
        row.assertIsNotSelected()
        assertEquals(rowBounds, row.getUnclippedBoundsInRoot())
        val noticeBounds = notice.getUnclippedBoundsInRoot()
        row.performTouchInput { click() }.assertIsSelected()
        assertTrue(
            "Notice $noticeBounds covers the model row $rowBounds",
            noticeBounds.top >= rowBounds.bottom,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun phoneModelSaveFeedbackKeepsSheetBoundsAndScrollsShortChoicesClear() {
        val choice = DefaultModelChoice("model", "Another model", true, emptyList(), null, null)
        val selected = mutableStateOf<String?>(null)
        val snackbar = SnackbarHostState()
        val failure = compose.activity.getString(R.string.chat_model_save_failed)
        compose.setContent {
            OkouTheme {
                ModelPickerSheet(
                    title = "Model",
                    choices = listOf(choice),
                    selectedId = selected.value,
                    effort = null,
                    fast = false,
                    select = { selected.value = it },
                    selectEffort = {},
                    selectFast = {},
                    dismiss = {},
                    snackbar = snackbar,
                )
            }
        }
        val picker = compose.onNodeWithTag("model-picker")
        val initialPickerBounds = picker.getUnclippedBoundsInRoot()
        val row = compose.onNodeWithText(choice.label).assertIsDisplayed()
        row.performTouchInput { click() }.assertIsSelected()
        compose.runOnIdle {
            selected.value = null
            compose.activity.lifecycleScope.launch { snackbar.showFeedbackFailure(failure) }
        }
        val notice = compose.onNodeWithText(failure).assertIsDisplayed()
        assertEquals(initialPickerBounds, picker.getUnclippedBoundsInRoot())
        row.assertIsNotSelected()
        row.performScrollTo().assertIsDisplayed()
        assertTrue(
            "Notice ${notice.getUnclippedBoundsInRoot()} still covers ${row.getUnclippedBoundsInRoot()}",
            row.getUnclippedBoundsInRoot().bottom <= notice.getUnclippedBoundsInRoot().top,
        )
        row.performTouchInput { click() }.assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h180dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ultraShortModelSaveFeedbackKeepsBackUncoveredAndScrollsChoicesAndNotice() = largeText {
        val choice = DefaultModelChoice("model", "Another model", true, emptyList(), null, null)
        val selected = mutableStateOf<String?>(null)
        var dismissed = false
        val snackbar = SnackbarHostState()
        val failure = compose.activity.getString(R.string.chat_model_save_failed)
        compose.setContent {
            OkouTheme {
                ModelPickerSheet(
                    title = "Model",
                    choices = listOf(choice),
                    selectedId = selected.value,
                    effort = null,
                    fast = false,
                    select = { selected.value = it },
                    selectEffort = {},
                    selectFast = {},
                    dismiss = { dismissed = true },
                    snackbar = snackbar,
                )
            }
        }
        compose.runOnIdle {
            compose.activity.lifecycleScope.launch { snackbar.showFeedbackFailure(failure) }
        }
        val back = compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        val backBounds = back.getUnclippedBoundsInRoot()
        val row = compose.onNodeWithText(choice.label)
        row.performScrollTo().assertIsDisplayed().performTouchInput { click() }.assertIsSelected()
        val notice = compose.onNodeWithText(failure)
        notice.performScrollTo().assertIsDisplayed()
        assertTrue(
            "Notice ${notice.getUnclippedBoundsInRoot()} covers Back $backBounds",
            notice.getUnclippedBoundsInRoot().top >= backBounds.bottom,
        )
        back.performTouchInput { click() }
        compose.runOnIdle { assertTrue(dismissed) }
    }

    @Test
    fun compactFullScreenPanelsExposeBackDismissal() {
        val step = mutableIntStateOf(0)
        var dismissedStep = -1
        val editor = ProjectCreationEditor(restoreFocus = false)
        compose.setContent {
            OkouTheme {
                when (step.intValue) {
                    0 ->
                        CreateProjectSheet(
                            editor = editor,
                            phase = null,
                            create = {},
                            dismiss = { dismissedStep = 0 },
                            useNameOnly = true,
                        )
                    1 ->
                        PersonalInstructionsSettings(
                            model = null,
                            dismiss = { dismissedStep = 1 },
                        )
                    2 ->
                        FirstInputDestinationSheet(
                            projects =
                                listOf(
                                    ConfirmedProject(
                                        id = "p-1",
                                        name = "Roadmap",
                                        createdAt = "2026-01-01T00:00:00Z",
                                        updatedAt = "2026-01-01T00:00:00Z",
                                    ),
                                ),
                            selected = DraftSendDestination(),
                            dismiss = { dismissedStep = 2 },
                            select = {},
                            nameProject = {},
                        )
                    3 ->
                        ConversationQueueModal(
                            entries = emptyList(),
                            controls = null,
                            snackbar = null,
                            position = rememberLazyListState(),
                            onDismiss = { dismissedStep = 3 },
                        )
                    4 ->
                        SettingsSheet(
                            title = "Google Calendar",
                            onDismiss = { dismissedStep = 4 },
                            pinActions = true,
                            fullScreenInShortWindow = true,
                        ) {}
                }
            }
        }

        for (current in 0..4) {
            compose.runOnIdle {
                dismissedStep = -1
                step.intValue = current
            }
            compose.onNodeWithTag("compact-panel-top-app-bar").assertIsDisplayed()
            val back = compose.onNodeWithContentDescription("Back")
            back.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).assertIsDisplayed()
            back.performClick()
            compose.runOnIdle { assertEquals(current, dismissedStep) }
        }
    }

    @Test
    fun compactFullScreenModalsApplySafeDrawingInsetsOnce() {
        val mode = mutableIntStateOf(0)
        lateinit var panelView: View
        compose.setContent {
            OkouTheme {
                if (mode.intValue == 0) {
                    SettingsModal(onDismiss = {}, fullScreen = true) {
                        val view = LocalView.current
                        SideEffect { panelView = view }
                        CompactPanelTopAppBar("Queue (0)", back = {})
                    }
                } else {
                    SettingsSheet(
                        title = "Permissions",
                        onDismiss = {},
                        modifier = Modifier.testTag("compact-panel"),
                        actions = { ConnectorCloseAction({}) },
                        pinActions = true,
                        fullScreenInShortWindow = true,
                    ) {
                        val view = LocalView.current
                        SideEffect { panelView = view }
                        Box(Modifier.fillMaxWidth().height(24.dp).testTag("compact-panel-body"))
                    }
                }
            }
        }
        val insets =
            with(compose.density) {
                val status = PlatformInsets.Type.statusBars()
                val navigation = PlatformInsets.Type.navigationBars()
                val cutout = PlatformInsets.Type.displayCutout()
                PlatformInsets.Builder()
                    .setInsets(status, Insets.of(0, 24.dp.roundToPx(), 0, 0))
                    .setInsets(navigation, Insets.of(0, 0, 0, 32.dp.roundToPx()))
                    .setInsets(cutout, Insets.of(36.dp.roundToPx(), 0, 0, 0))
                    .setVisible(status or navigation or cutout, true)
                    .build()
            }
        val bar = compose.onNodeWithTag("compact-panel-top-app-bar")
        for (current in 0..1) {
            compose.runOnIdle { mode.intValue = current }
            compose.runOnIdle { panelView.dispatchApplyWindowInsets(insets) }
            val window = compose.onNode(isDialog()).getUnclippedBoundsInRoot()
            val barBounds = bar.getUnclippedBoundsInRoot()
            assertEquals(window.top + 24.dp, barBounds.top)
            assertEquals(window.left + 36.dp, barBounds.left)
            assertEquals(window.right, barBounds.right)
            val divider =
                compose
                    .onNodeWithTag("compact-panel-divider")
                    .assertHeightIsEqualTo(1.dp)
                    .getUnclippedBoundsInRoot()
            assertEquals(barBounds.bottom, divider.top)
            assertEquals(barBounds.left, divider.left)
            assertEquals(barBounds.right, divider.right)
            compose.onNodeWithContentDescription("Back").assertIsDisplayed()
            if (current == 1) {
                val bounds = compose.onNodeWithTag("compact-panel").getUnclippedBoundsInRoot()
                val body = compose.onNodeWithTag("compact-panel-body").getUnclippedBoundsInRoot()
                assertEquals(barBounds.left + 16.dp, body.left)
                assertEquals(barBounds.right - 16.dp, body.right)
                assertTrue(body.top >= divider.bottom)
                val close =
                    compose.onNodeWithText("Close").assertIsDisplayed().getUnclippedBoundsInRoot()
                assertEquals(window.bottom - 32.dp, bounds.bottom)
                assertEquals(12.dp, bounds.bottom - close.bottom)
            }
        }
    }

    private fun largeText(block: () -> Unit) {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            block()
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }
}
