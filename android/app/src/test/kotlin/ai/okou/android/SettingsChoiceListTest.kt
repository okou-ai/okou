package ai.okou.android

import ai.okou.android.preferences.TimezonePicker
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.ModelPickerSheet
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.IntState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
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
                            leading = {},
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
        val title = compose.onNodeWithText(setting).getUnclippedBoundsInRoot()
        val description = compose.onNodeWithText(supporting).getUnclippedBoundsInRoot()
        assertTrue(choiceBounds.bottom - choiceBounds.top > 56.dp)
        assertTrue(settingsBounds.bottom - settingsBounds.top > 72.dp)
        assertEquals(16.dp, choiceLabel.left - choiceBounds.left)
        assertEquals(10.dp, choiceLabel.top - choiceBounds.top)
        assertEquals(10.dp, choiceBounds.bottom - choiceLabel.bottom)
        assertEquals(16.dp, title.left - settingsBounds.left)
        assertEquals(10.dp, title.top - settingsBounds.top)
        assertEquals(10.dp, settingsBounds.bottom - description.bottom)
    }

    @Test
    fun opensAtTheSelectionAndOnlySavesWhenTheFocusedChoiceIsActivated() = keyboard {
        val selected = mutableIntStateOf(17)
        val submissions = mutableListOf<Int>()
        show(selected) { submissions.add(it) }
        open()
        compose.onNodeWithText("Choose entry").assertIsDisplayed()
        option(17).assertIsDisplayed().assertIsSelected().assertIsFocused()
        option(0).assertDoesNotExist()

        compose.runOnIdle { selected.intValue = 2 }
        option(17).assertIsDisplayed().assertIsNotSelected().assertIsFocused()
        option(17).performKeyInput { pressKey(Key.DirectionDown) }
        option(18).assertIsFocused().assertIsNotSelected()
        compose.onNodeWithText("Choose entry").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }

        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Choose entry").assertIsDisplayed()
        option(18).assertIsDisplayed().assertIsFocused()
        option(2).assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }

        option(18).performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithText("Choose entry").assertDoesNotExist()
        compose.onNodeWithText("Settings entry").assertIsFocused()
        compose.runOnIdle { assertEquals(listOf(18), submissions) }
    }

    @Test
    fun focusesTheFirstAvailableChoiceWhenTheSavedValueIsMissing() = keyboard {
        val submissions = mutableListOf<Int>()
        show(mutableIntStateOf(-1)) { submissions.add(it) }
        open()
        option(0).assertIsDisplayed().assertIsNotSelected().assertIsFocused()
        compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }
    }

    @Test
    fun retainsKeyboardFocusAcrossAdaptiveModalChanges() = keyboard {
        val submissions = mutableListOf<Int>()
        show(mutableIntStateOf(17)) { submissions.add(it) }
        open()
        compose.onNodeWithTag("compact-panel-top-app-bar").assertDoesNotExist()
        option(17).assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        option(18).assertIsFocused()

        compose.runOnIdle { windowWidth.intValue = 900 }

        option(18).assertIsDisplayed().assertIsFocused().assertIsNotSelected()
        option(18).performKeyInput { pressKey(Key.DirectionDown) }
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
        option(19).performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithText("Settings entry").assertIsFocused()
        compose.runOnIdle { assertEquals(listOf(19), submissions) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h320dp")
    fun shortTimeZonePanelRevealsTheSavedZoneAndRestoresFocusOnBack() = keyboard {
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
        trigger.performSemanticsAction(SemanticsActions.RequestFocus).performKeyInput {
            pressKey(Key.Enter)
        }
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
    fun modelPickerRetainsTheFocusedOptionAcrossWindowShapes() = keyboard {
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
        firstRow.assertIsSelected().assertIsFocused()
        firstRow.performKeyInput { pressKey(Key.DirectionDown) }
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

        firstRow.performKeyInput { pressKey(Key.DirectionUp) }
        val auto = compose.onNode(hasText("Okou") and isSelectable()).assertIsFocused()
        auto.assertIsNotSelected().performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle { assertEquals(listOf<String?>(null), submissions) }
    }

    @Test
    fun pickerRowDefersFallbackFocusUntilTargetArrivesInSameInputMode() = keyboard {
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

        compose.onNodeWithText("Settings entry").performSemanticsAction(
            SemanticsActions.RequestFocus,
        ) {
            assertTrue(it())
        }
        compose.onNodeWithText("Settings entry").assertIsFocused()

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
        compose.onNodeWithText("Settings entry").performSemanticsAction(
            SemanticsActions.RequestFocus,
        ) {
            assertTrue(it())
        }
        compose.onNodeWithText("Settings entry").assertIsFocused()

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
    fun disabledSettingsTriggerClosesWithoutReopeningWhenReenabled() = keyboard {
        val enabled = mutableStateOf(true)
        setAdaptiveContent {
            SettingsPickerRow(
                "Settings entry",
                value = "Option 0",
                leading = {},
                enabled = enabled.value,
            ) { dismiss ->
                SettingsChoiceSheet(
                    "Choose entry",
                    dismiss,
                    listOf(0, 1),
                    0,
                    Int::toString,
                ) { option, position ->
                    SettingsChoiceRow(
                        "Option $option",
                        option == 0,
                        enabled = true,
                        onClick = dismiss,
                        modifier = position,
                    )
                }
            }
        }

        open()
        compose.onNodeWithText("Choose entry").assertIsDisplayed()

        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText("Choose entry").assertDoesNotExist()

        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithText("Choose entry").assertDoesNotExist()
        compose.onNodeWithText("Settings entry").assertIsFocused()
    }

    private fun model(id: String) =
        DefaultModelChoice(id, "Model $id", canSelect = true, emptyList(), null, null)

    private fun show(selected: IntState, onSelect: (Int) -> Unit) = setAdaptiveContent {
        SettingsPickerRow("Settings entry", null, leading = {}) { dismiss ->
            SettingsChoiceSheet(
                "Choose entry",
                dismiss,
                (0..23).toList(),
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
        val keyboard =
            object : InputModeManager {
                override val inputMode: InputMode
                    get() = mode.value

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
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

    private fun open() {
        compose
            .onNodeWithText("Settings entry")
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.Enter) }
    }

    private fun option(index: Int) = compose.onNode(hasText("Option $index") and isSelectable())

    private fun keyboard(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            block()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
