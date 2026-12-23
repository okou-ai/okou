package ai.okou.android

import ai.okou.android.artifacts.ArtifactActionFeedback
import ai.okou.android.artifacts.ArtifactExportFeedback
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationQueueModal
import ai.okou.android.chat.CreateProjectDialog
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.FirstInputDestinationSheet
import ai.okou.android.chat.ProjectCreationEditor
import ai.okou.android.connectors.ConnectorCloseAction
import ai.okou.android.connectors.ConnectorReadFeedbackHost
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.instructions.PersonalInstructionsSettings
import ai.okou.android.preferences.TimezonePicker
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.ModelPickerSheet
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets as PlatformInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.IntState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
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
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h480dp")
class SettingsChoiceListTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val restoration = StateRestorationTester(compose)
    private val windowWidth = mutableIntStateOf(360)
    private val windowHeight = mutableIntStateOf(480)

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customRowsKeepBaselineHeightAndUseListItemPaddingWhenTextWraps() {
        val fontScale = mutableFloatStateOf(1f)
        val choice = "Follow the system appearance"
        val setting = "Notifications"
        val supporting = "Follow device notification rules"
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale.floatValue)) {
                OkouTheme(false) {
                    Column {
                        SettingsChoiceRow(
                            choice,
                            selected = true,
                            enabled = true,
                            onClick = {},
                            modifier = Modifier.testTag("choice"),
                        )
                        SettingsRow(
                            setting,
                            leading = null,
                            modifier = Modifier.testTag("setting"),
                            supportingText = supporting,
                        )
                    }
                }
            }
        }

        val choiceRow = compose.onNodeWithTag("choice")
        val settingsRow = compose.onNodeWithTag("setting")
        val baselineChoice = choiceRow.getUnclippedBoundsInRoot()
        val baselineSettings = settingsRow.getUnclippedBoundsInRoot()
        assertEquals(56.dp, baselineChoice.bottom - baselineChoice.top)
        assertEquals(72.dp, baselineSettings.bottom - baselineSettings.top)

        compose.runOnIdle { fontScale.floatValue = 2f }
        val choiceBounds = choiceRow.getUnclippedBoundsInRoot()
        val settingsBounds = settingsRow.getUnclippedBoundsInRoot()
        val choiceLabel =
            compose.onNodeWithText(choice, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val title =
            compose.onNodeWithText(setting, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val description =
            compose.onNodeWithText(supporting, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(choiceBounds.bottom - choiceBounds.top > 56.dp)
        assertTrue(settingsBounds.bottom - settingsBounds.top > 72.dp)
        assertEquals(16.dp, choiceLabel.left - choiceBounds.left)
        assertEquals(15.dp, choiceLabel.top - choiceBounds.top)
        assertEquals(15.dp, choiceBounds.bottom - choiceLabel.bottom)
        assertEquals(16.dp, title.left - settingsBounds.left)
        assertEquals(15.dp, title.top - settingsBounds.top)
        assertEquals(15.dp, settingsBounds.bottom - description.bottom)
    }

    @Test
    fun opensAtTheSelectionAndOnlySavesWhenTheFocusedChoiceIsActivated() = withTouchModeDisabled {
        val selected = mutableIntStateOf(17)
        val submissions = mutableListOf<Int>()
        show(selected) { submissions.add(it) }
        open()
        compose.onNodeWithText("Choose entry").assertIsDisplayed()
        option(17).assertIsDisplayed().assertIsSelected().assertIsFocused()
        option(0).assertDoesNotExist()

        compose.runOnIdle { selected.intValue = 2 }
        option(17).assertIsDisplayed().assertIsNotSelected().assertIsFocused()
        option(17).press(Key.DirectionDown)
        option(18).assertIsFocused().assertIsNotSelected()
        compose.onNodeWithText("Choose entry").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }

        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Choose entry").assertIsDisplayed()
        option(18).assertIsDisplayed().assertIsFocused()
        option(2).assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }

        option(18).press(Key.Enter)
        compose.onNodeWithText("Choose entry").assertDoesNotExist()
        compose.onNodeWithText("Settings entry").assertIsFocused()
        compose.runOnIdle { assertEquals(listOf(18), submissions) }
    }

    @Test
    fun focusesTheFirstAvailableChoiceWhenTheSavedValueIsMissing() = withTouchModeDisabled {
        val submissions = mutableListOf<Int>()
        show(mutableIntStateOf(-1)) { submissions.add(it) }
        open()
        option(0).assertIsDisplayed().assertIsNotSelected().assertIsFocused()
        compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }
    }

    @Test
    fun retainsKeyboardFocusAcrossAdaptiveModalChanges() = withTouchModeDisabled {
        val submissions = mutableListOf<Int>()
        show(mutableIntStateOf(17)) { submissions.add(it) }
        open()
        compose.onNodeWithTag("compact-panel-top-app-bar").assertDoesNotExist()
        option(17).assertIsFocused().press(Key.DirectionDown)
        option(18).assertIsFocused()

        compose.runOnIdle { windowWidth.intValue = 900 }

        option(18).assertIsDisplayed().assertIsFocused().assertIsNotSelected()
        option(18).press(Key.DirectionDown)
        option(19).assertIsFocused()

        compose.runOnIdle { windowHeight.intValue = 479 }
        val bar = compose.onNodeWithTag("compact-panel-top-app-bar").assertIsDisplayed()
        val divider =
            compose
                .onNodeWithTag("compact-panel-divider")
                .assertIsDisplayed()
                .assertHeightIsEqualTo(1.dp)
        val barBounds = bar.getUnclippedBoundsInRoot()
        val dividerBounds = divider.getUnclippedBoundsInRoot()
        assertEquals(barBounds.left, dividerBounds.left)
        assertEquals(barBounds.right, dividerBounds.right)
        option(19).assertIsDisplayed().assertIsFocused().assertIsNotSelected()
        compose.runOnIdle {
            windowWidth.intValue = 360
            windowHeight.intValue = 480
        }

        option(19).assertIsDisplayed().assertIsFocused().assertIsNotSelected()
        bar.assertDoesNotExist()
        option(19).press(Key.Enter)
        compose.onNodeWithText("Settings entry").assertIsFocused()
        compose.runOnIdle { assertEquals(listOf(19), submissions) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h320dp")
    fun shortTimeZonePanelRevealsTheSavedZoneAndRestoresFocusOnBack() = withTouchModeDisabled {
        windowWidth.intValue = 320
        windowHeight.intValue = 320
        val zone = "Asia/Shanghai"
        val selections = mutableListOf<String>()
        setAdaptiveContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                TimezonePicker(zone, { selections.add(it) })
            }
        }
        val trigger = compose.onNode(hasText("Time zone") and hasText("Shanghai (UTC+8)"))
        trigger.focus().press(Key.Enter)
        val bar = compose.onNodeWithTag("compact-panel-top-app-bar").assertIsDisplayed()
        val saved = compose.onNode(hasText("Shanghai (UTC+8)") and isSelectable())
        saved.assertIsDisplayed().assertIsSelected().assertIsFocused()
        val divider = compose.onNodeWithTag("compact-panel-divider").getUnclippedBoundsInRoot()
        assertEquals(8.dp, saved.getUnclippedBoundsInRoot().top - divider.bottom)
        val barBounds = bar.getUnclippedBoundsInRoot()
        val list = compose.onNode(hasScrollToIndexAction())
        val scroll = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val initial = scroll.value()
        list.performScrollToIndex(0)
        compose.waitUntil(5_000) { scroll.value() < initial }
        assertEquals(barBounds, bar.getUnclippedBoundsInRoot())
        compose.onNodeWithContentDescription("Back").performClick()
        bar.assertDoesNotExist()
        trigger.assertIsFocused()
        compose.runOnIdle { assertTrue(selections.isEmpty()) }
    }

    @Test
    fun modelPickerRetainsTheFocusedOptionAcrossWindowShapes() = withTouchModeDisabled {
        val first = model("first")
        val second = model("second")
        val choices = mutableStateOf(listOf(first, second))
        val selected = mutableStateOf(first.id)
        val submissions = mutableListOf<String?>()
        setAdaptiveContent {
            ModelPickerSheet(
                title = "Model picker",
                choices = choices.value,
                selectedId = selected.value,
                effort = null,
                fast = false,
                select = {
                    submissions.add(it)
                    if (it != null) selected.value = it
                },
                selectEffort = {},
                selectFast = {},
                dismiss = {},
            )
        }
        val firstRow = compose.onNode(hasText(first.label) and isSelectable())
        val secondRow = compose.onNode(hasText(second.label) and isSelectable())
        compose.onNodeWithTag("chat-model-list").assertIsFocused().press(Key.Enter)
        firstRow.assertIsSelected().assertIsFocused()
        firstRow.press(Key.DirectionDown)
        secondRow.assertIsFocused().assertIsNotSelected()

        compose.runOnIdle { windowWidth.intValue = 900 }
        secondRow.assertIsDisplayed().assertIsFocused().assertIsNotSelected()
        firstRow.assertIsSelected()
        compose.runOnIdle { windowHeight.intValue = 400 }
        secondRow.assertIsDisplayed().assertIsFocused().assertIsNotSelected()

        compose.runOnIdle {
            choices.value = listOf(first, second.copy(canSelect = false))
            windowWidth.intValue = 360
            windowHeight.intValue = 480
        }
        secondRow.assertIsNotEnabled()
        firstRow.assertIsFocused().assertIsSelected()
        compose.runOnIdle { assertEquals(emptyList<String?>(), submissions) }

        firstRow.press(Key.DirectionUp)
        val auto = compose.onNode(hasText("Okou") and isSelectable()).assertIsFocused()
        auto.assertIsNotSelected().press(Key.Enter)
        compose.runOnIdle { assertEquals(listOf<String?>(null), submissions) }
    }

    @Test
    fun pickerRowDefersFallbackFocusUntilTargetArrivesInSameInputMode(): Unit =
        withTouchModeDisabled {
            val visible = mutableStateOf(true)
            val fallbackReady = mutableStateOf(false)
            val awaitingFallback = mutableStateOf(true)
            val currentMode = mutableStateOf(InputMode.Keyboard)
            setAdaptiveContent(currentMode) {
                val fallback = remember { FocusRequester() }
                Column {
                    if (fallbackReady.value) {
                        SettingsRow(
                            "Related setting",
                            leading = {},
                            modifier = Modifier.focusRequester(fallback),
                            onClick = {},
                        )
                    }
                    SettingsPickerRow(
                        "Settings entry",
                        value = null,
                        leading = {},
                        visible = visible.value,
                        fallbackFocus = fallback.takeIf { fallbackReady.value },
                        awaitFallbackFocus = awaitingFallback.value,
                    ) {}
                }
            }

            compose.onNodeWithText("Settings entry").focus(assertSuccess = true).assertIsFocused()

            compose.runOnIdle { visible.value = false }
            compose.onNodeWithText("Settings entry").assertDoesNotExist()
            compose.onNodeWithText("Related setting").assertDoesNotExist()

            compose.runOnIdle {
                fallbackReady.value = true
                awaitingFallback.value = false
            }
            compose.onNodeWithText("Related setting").assertIsFocused()

            compose.runOnIdle {
                fallbackReady.value = false
                awaitingFallback.value = true
                visible.value = true
            }
            compose.onNodeWithText("Settings entry").focus(assertSuccess = true).assertIsFocused()

            compose.runOnIdle { visible.value = false }
            compose.runOnIdle { currentMode.value = InputMode.Touch }
            compose.runOnIdle {
                currentMode.value = InputMode.Keyboard
                fallbackReady.value = true
                awaitingFallback.value = false
            }
            compose.onNodeWithText("Related setting").assertIsDisplayed().assertIsNotFocused()
        }

    @Test
    fun disabledSettingsTriggerClosesWithoutReopeningWhenReenabled(): Unit = withTouchModeDisabled {
        val enabled = mutableStateOf(true)
        show(value = "Option 0", enabled = { enabled.value }, options = listOf(0, 1))

        open()
        compose.onNodeWithText("Choose entry").assertIsDisplayed()

        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText("Choose entry").assertDoesNotExist()

        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithText("Choose entry").assertDoesNotExist()
        compose.onNodeWithText("Settings entry").assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w440dp-h800dp")
    fun artifactExportRejectionPreemptsSavedAndDoesNotRequeueIt() {
        val saved =
            mutableStateOf<Pair<String, ArtifactSaveResult>?>(
                "preview" to ArtifactSaveResult.Saved,
            )
        val failure = mutableStateOf<FeedbackReceipt<Int>?>(null)
        val snackbar = SnackbarHostState()
        compose.setContent {
            OkouTheme {
                ArtifactExportFeedback(
                    snackbar,
                    failure.value,
                    dismissFailure = { failure.value = null },
                    saveResult = saved.value,
                    dismissSaveResult = { if (saved.value == it) saved.value = null },
                    copyResult = null,
                    dismissCopied = {},
                )
                ArtifactActionFeedback(snackbar)
            }
        }
        val savedMessage = textOf(MediaR.string.artifact_saved)
        val failureMessage = textOf(MediaR.string.artifact_share_denied)
        savedMessage.assertIsDisplayed()

        compose.runOnIdle { failure.value = FeedbackReceipt(MediaR.string.artifact_share_denied) }
        failureMessage.assertIsDisplayed()
        savedMessage.assertDoesNotExist()
        compose.runOnIdle { snackbar.currentSnackbarData?.dismiss() }
        failureMessage.assertDoesNotExist()
        savedMessage.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w440dp-h800dp")
    fun connectorPaneShowsBothEligibleReadRoundsInConfirmationOrder() {
        val announcements = PaneReadAnnouncements()
        val (older, newer) = readNoticePair()
        val notices = mutableStateOf(listOf(newer, older))
        compose.setContent {
            OkouTheme {
                ConnectorReadFeedbackHost(notices.value, announcements, Modifier)
            }
        }
        val first = textOf(older.message)
        val second = textOf(newer.message)
        first.assertIsDisplayed()
        second.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_300)
        second.assertIsDisplayed()

        // A successful refresh retires the active notice immediately.
        compose.runOnIdle { notices.value = listOf(older) }
        first.assertDoesNotExist()
        second.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w440dp-h800dp")
    fun paneReadFeedbackQueuesNoticesGatedByInteractiveAndRetiresChildScopeWithoutDroppingParentRetain() {
        val announcements = PaneReadAnnouncements()
        val (older, newer) = readNoticePair()
        val notices = mutableStateOf(listOf(newer, older))
        val interactive = mutableStateOf(false)
        val childScope = mutableStateOf(0)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                    key(childScope.value) {
                        val snackbar =
                            rememberPaneReadFeedback(
                                announcements = announcements,
                                notices = notices.value,
                                retainOrders = null,
                            )
                        WorkspaceFeedbackHost(snackbar, Modifier, manageTimeout = false)
                    }
                }
            }
        }
        val first = textOf(older.message)
        val second = textOf(newer.message)
        first.assertDoesNotExist()
        second.assertDoesNotExist()

        compose.runOnIdle { interactive.value = true }
        first.assertIsDisplayed()
        second.assertDoesNotExist()

        compose.mainClock.advanceTimeBy(5_300)
        second.assertIsDisplayed()

        // Exiting the child scope retires displayed and waiting notices while preserving
        // any unrelated orders the parent still retains.
        compose.runOnIdle {
            announcements.dismiss(99L)
            announcements.retain(listOf(1L, 2L, 99L))
            notices.value = listOf(older.copy(order = 10), newer.copy(order = 11))
        }
        first.assertIsDisplayed()
        compose.runOnIdle { childScope.value++ }
        first.assertDoesNotExist()
        second.assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(announcements.contains(99L))
            assertTrue(announcements.contains(10L))
            assertTrue(announcements.contains(11L))
            assertFalse(announcements.contains(12L))
        }

        // A new round in the remounted scope still announces normally.
        compose.runOnIdle { notices.value = listOf(newer.copy(order = 12)) }
        second.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w440dp-h800dp")
    fun nonInteractiveRememberPaneReadFeedbackDoesNotPruneDismissedOrders() {
        val announcements = PaneReadAnnouncements()
        announcements.dismiss(42L)
        val interactive = mutableStateOf(false)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                    val snackbar =
                        rememberPaneReadFeedback(
                            announcements = announcements,
                            notices = emptyList(),
                        )
                    WorkspaceFeedbackHost(snackbar, Modifier, manageTimeout = false)
                }
            }
        }
        compose.runOnIdle { assertTrue(announcements.contains(42L)) }
        compose.runOnIdle { interactive.value = true }
        compose.runOnIdle { assertFalse(announcements.contains(42L)) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h260dp")
    fun shortProjectDialogKeepsItsTitleAndCanSubmitAtLargeTextSize() = largeText {
        val editor = ProjectCreationEditor(restoreFocus = false)
        var submitted: String? = null
        compose.setContent {
            OkouTheme {
                CreateProjectDialog(editor, null, create = { submitted = it }, dismiss = {})
            }
        }

        compose.onNodeWithText("New project").assertIsDisplayed()
        compose.onNodeWithContentDescription("Project name").performTextReplacement("Field notes")
        compose.onNodeWithText("Create").performScrollTo().assertIsDisplayed().performClick()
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
        withTouchModeDisabled {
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
            compose.onNodeWithTag("chat-model-list").performClick()
            compose
                .onNode(hasText("Model 12") and isSelectable())
                .assertIsSelected()
                .assertIsDisplayed()
            compose.onNodeWithText("Chat models").assertIsDisplayed()
            back.performClick()
            compose.onNodeWithTag("chat-model-list").assertTextContains("Model 12")
            back
                .performSemanticsAction(SemanticsActions.RequestFocus)
                .assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithTag("model-picker").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h440dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactModelSaveFeedbackLeavesShortChoicesAvailable() =
        showModelSaveFeedback { label, fail ->
            val row = compose.onNodeWithTag("chat-model-list").assertIsDisplayed()
            val rowBounds = row.getUnclippedBoundsInRoot()
            pickModel(label)
            val notice = compose.onNodeWithText(fail(true)).assertIsDisplayed()
            row.assertTextContains("Okou")
            assertEquals(rowBounds, row.getUnclippedBoundsInRoot())
            val noticeBounds = notice.getUnclippedBoundsInRoot()
            assertTrue(
                "Notice $noticeBounds covers the model row $rowBounds",
                noticeBounds.top >= rowBounds.bottom,
            )
        }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun phoneModelSaveFeedbackKeepsSheetBoundsAndScrollsShortChoicesClear() =
        showModelSaveFeedback { label, fail ->
            val picker = compose.onNodeWithTag("model-picker")
            val initialPickerBounds = picker.getUnclippedBoundsInRoot()
            val row = compose.onNodeWithTag("chat-model-list").assertIsDisplayed()
            pickModel(label)
            val notice = compose.onNodeWithText(fail(true)).assertIsDisplayed()
            assertEquals(initialPickerBounds, picker.getUnclippedBoundsInRoot())
            row.assertTextContains("Okou")
            val noticeBounds = notice.getUnclippedBoundsInRoot()
            val rowBounds = row.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(
                "Notice $noticeBounds covers $rowBounds",
                noticeBounds.bottom <= rowBounds.top || rowBounds.bottom <= noticeBounds.top,
            )
            pickModel(label)
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h180dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ultraShortModelSaveFeedbackKeepsBackUncoveredAndScrollsChoicesAndNotice() = largeText {
        var dismissed = false
        showModelSaveFeedback(dismiss = { dismissed = true }) { label, fail ->
            val failure = fail(false)
            val back = compose.onNodeWithContentDescription("Back").assertIsDisplayed()
            val backBounds = back.getUnclippedBoundsInRoot()
            compose.onNodeWithTag("chat-model-list").performScrollTo()
            pickModel(label)
            val notice = compose.onNodeWithText(failure)
            notice.performScrollTo().assertIsDisplayed()
            assertTrue(
                "Notice ${notice.getUnclippedBoundsInRoot()} covers Back $backBounds",
                notice.getUnclippedBoundsInRoot().top >= backBounds.bottom,
            )
            back.performTouchInput { click() }
            compose.runOnIdle { assertTrue(dismissed) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h260dp")
    fun compactFullScreenPanelsExposeBackDismissal() {
        val step = mutableIntStateOf(0)
        var dismissedStep = -1
        val editor = ProjectCreationEditor(restoreFocus = false)
        compose.setContent {
            OkouTheme {
                when (step.intValue) {
                    0 ->
                        PersonalInstructionsSettings(
                            model = null,
                            dismiss = { dismissedStep = 0 },
                        )
                    1 ->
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
                            dismiss = { dismissedStep = 1 },
                            select = {},
                            nameProject = {},
                        )
                    2 ->
                        ConversationQueueModal(
                            entries = emptyList(),
                            controls = null,
                            snackbar = null,
                            position = rememberLazyListState(),
                            onDismiss = { dismissedStep = 2 },
                        )
                    3 ->
                        SettingsSheet(
                            title = "Google Calendar",
                            onDismiss = { dismissedStep = 3 },
                            pinActions = true,
                            fullScreenInShortWindow = true,
                        ) {}
                }
            }
        }

        for (current in 0..3) {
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
    @Config(qualifiers = "en-rUS-w480dp-h260dp")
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

    private fun model(id: String) =
        DefaultModelChoice(id, "Model $id", canSelect = true, emptyList(), null, null)

    private fun show(
        selected: IntState = mutableIntStateOf(0),
        value: String? = null,
        enabled: () -> Boolean = { true },
        options: List<Int> = (0..23).toList(),
        onSelect: (Int) -> Unit = {},
    ) = setAdaptiveContent {
        SettingsPickerRow("Settings entry", value, leading = {}, enabled = enabled()) { dismiss ->
            SettingsChoiceSheet(
                "Choose entry",
                dismiss,
                options,
                selected.intValue,
                Int::toString,
            ) { option, position ->
                SettingsChoiceRow(
                    "Option $option",
                    option == selected.intValue,
                    enabled = true,
                    onClick = {
                        dismiss()
                        onSelect(option)
                    },
                    modifier = position,
                )
            }
        }
    }

    private fun setAdaptiveContent(
        mode: androidx.compose.runtime.State<InputMode> = mutableStateOf(InputMode.Keyboard),
        content: @Composable () -> Unit,
    ) {
        val keyboard = testInputModeManager({ mode.value })
        restoration.setContent {
            val window = LocalWindowInfo.current
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalInputModeManager provides keyboard,
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val containerSize: IntSize
                            get() =
                                with(density) {
                                    IntSize(
                                        windowWidth.intValue.dp.roundToPx(),
                                        windowHeight.intValue.dp.roundToPx(),
                                    )
                                }
                    },
            ) {
                OkouTheme(dark = false, content = content)
            }
        }
    }

    private fun open() = compose.onNodeWithText("Settings entry").focus().press(Key.Enter)

    private fun option(index: Int) = compose.onNode(hasText("Option $index") and isSelectable())

    private fun SemanticsNodeInteraction.focus(assertSuccess: Boolean = false) =
        if (assertSuccess)
            performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        else performSemanticsAction(SemanticsActions.RequestFocus)

    /** Opens the model list and picks [label], which returns to the form that names it. */
    private fun pickModel(label: String) {
        compose.onNodeWithTag("chat-model-list").performTouchInput { click() }
        val _ =
            compose.onNode(hasText(label) and isSelectable()).performScrollTo().performTouchInput {
                click()
            }
        val _ = compose.onNodeWithTag("chat-model-list").assertTextContains(label)
    }

    private fun SemanticsNodeInteraction.press(key: Key) {
        performKeyInput { pressKey(key) }
    }

    private fun readNoticePair() =
        PaneReadNotice(1, ConnectorsR.string.connector_refresh_failed) to
            PaneReadNotice(2, UiR.string.connector_accounts_failed)

    private fun textOf(id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    private fun showModelSaveFeedback(
        dismiss: () -> Unit = {},
        body: (label: String, fail: (clearSelection: Boolean) -> String) -> Unit,
    ) {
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
                    dismiss = dismiss,
                    snackbar = snackbar,
                )
            }
        }
        body(choice.label) { clearSelection ->
            compose.runOnIdle {
                if (clearSelection) selected.value = null
                compose.activity.lifecycleScope.launch { snackbar.showFeedbackFailure(failure) }
            }
            failure
        }
    }

    private fun largeText(block: () -> Unit) =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            block()
        }
}
