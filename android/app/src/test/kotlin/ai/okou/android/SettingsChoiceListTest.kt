package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.settings.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w360dp-h480dp")
internal class SettingsChoiceListTest : ActivityComposeFixture() {
    private val restoration by lazy { StateRestorationTester(compose) }
    private val windowWidth = mutableIntStateOf(360)
    private val windowHeight = mutableIntStateOf(480)

    @Test
    fun focusesTheFirstAvailableChoiceWhenTheSavedValueIsMissing() =
        withTouchMode(false) {
            val submissions = mutableListOf<Int>()
            show(mutableIntStateOf(-1)) { submissions.add(it) }
            open()
            option(0).assertIsDisplayed().assertIsNotSelected().assertIsFocused()
            onIdle { assertEquals(emptyList<Int>(), submissions) }
        }

    @Test
    fun disabledSettingsTriggerClosesWithoutReopeningWhenReenabled(): Unit =
        withTouchMode(false) {
            val enabled = mutableStateOf(true)
            show(value = "Option 0", enabled = { enabled.value }, options = listOf(0, 1))
            open()
            text("Choose entry").assertIsDisplayed()
            compose.runOnIdle { enabled.value = false }
            text("Choose entry").assertDoesNotExist()
            compose.runOnIdle { enabled.value = true }
            text("Choose entry").assertDoesNotExist()
            text("Settings entry").assertIsFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w440dp-h800dp")
    fun artifactExportRejectionPreemptsSavedAndDoesNotRequeueIt() {
        val saved =
            mutableStateOf<Pair<String, ArtifactSaveResult>?>("preview" to ArtifactSaveResult.Saved)
        val failure = mutableStateOf<FeedbackReceipt<Int>?>(null)
        val snackbar = SnackbarHostState()
        compose.setOkouContent {
            ArtifactExportFeedback(
                snackbar,
                failure.value,
                dismissFailure = { failure.value = null },
                saveResult = saved.value,
                dismissSaveResult = { if (saved.value == it) saved.value = null },
            )
            ArtifactActionFeedback(snackbar)
        }
        val savedMessage = textOf(MediaR.string.artifact_saved)
        val failureMessage = textOf(MediaR.string.artifact_share_denied)
        savedMessage.assertIsDisplayed()
        onIdle { failure.value = FeedbackReceipt(MediaR.string.artifact_share_denied) }
        assertDisplayedWithout(failureMessage, savedMessage)
        compose.runOnIdle { snackbar.currentSnackbarData?.dismiss() }
        assertMissing(failureMessage, savedMessage)
    }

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

    private fun open() = text("Settings entry").focus(assertSuccess = false).press(Key.Enter)

    private fun option(index: Int) = node(hasText("Option $index") and isSelectable())

    private fun textOf(id: Int) = text(compose.activity.getString(id))
}
