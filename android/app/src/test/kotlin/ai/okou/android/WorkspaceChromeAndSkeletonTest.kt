package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.settings.*
import ai.okou.android.state.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceChromeAndSkeletonTest : ActivityFileFixture() {
    @Test
    fun workspaceSearchInputDisabledBlocksEditingAndCustomClearLabel() {
        val state = TextFieldState("Calendar")
        var cleared = false
        compose.setOkouContent {
            WorkspaceSearchInput(
                state = state,
                label = "Search connectors",
                clearLabel = "Clear filter",
                enabled = false,
                onClear = { cleared = true },
                modifier = Modifier.testTag("disabled_search"),
            )
        }
        tag("disabled_search").assertIsDisplayed().assertIsNotEnabled()
        desc("Clear filter").assertIsDisplayed().assertIsNotEnabled().performClick()
        compose.runOnIdle {
            assertFalse(cleared)
            assertEquals("Calendar", state.text.toString())
        }
    }

    @Test
    fun featureSwitchToolbarRestoresKeyboardFocusAfterMenuAndResetDialogDismiss() {
        val catalog = sampleFeatureCatalog()
        val service =
            object : FeatureSwitchService {
                override suspend fun labFeatureSwitches() = catalog

                override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
                    EffectiveFeatureSwitches(emptyMap())

                override suspend fun resetFeatureSwitches() = Unit
            }
        withFixtureScope(Dispatchers.Main) { scope ->
            val model = FeatureSwitchSettings(scope, service, { true }, {}, {}, {})
            val nextModel = FeatureSwitchSettings(scope, service, { true }, {}, {}, {})
            var activeModel by mutableStateOf(model)
            var hostFocused by mutableStateOf(true)
            lateinit var focusManager: FocusManager
            compose.setOkouContent {
                focusManager = LocalFocusManager.current
                val window = LocalWindowInfo.current
                CompositionLocalProvider(
                    LocalInputModeManager provides WorkspaceKeyboardInputModeManager,
                    LocalWindowInfo provides
                        object : WindowInfo by window {
                            override val isWindowFocused: Boolean
                                get() = hostFocused
                        },
                ) {
                    FeatureSwitchToolbar(activeModel, workspace = "Personal", enabled = true)
                }
            }
            compose.runOnIdle { model.show() }
            waitMainIdle(5_000) { model.state.value.catalog.value != null }
            val more = desc(compose.activity.getString(UiR.string.chat_more_actions))
            more.focus(assertSuccess = false).assertIsFocused()
            more.clickAndExpect { text("Reset all").assertIsDisplayed().press(Key.Escape) }
            compose.waitForIdle()
            more.assertIsFocused().performClick()
            text("Reset all").assertDisplayedAndClick()
            assertDisplayed("Reset all feature switches?")
            compose.runOnIdle {
                focusManager.clearFocus(force = true)
                hostFocused = false
            }
            more.assertIsNotFocused()
            text("Cancel").clickAndSettle()
            assertMissing("Reset all feature switches?")
            more.assertIsNotFocused()
            compose.runOnIdle { hostFocused = true }
            more.assertIsFocused().clickAndExpect { assertDisplayed("Reset all") }
            updateAndSettle { activeModel = nextModel }
            assertMissing("Reset all")
        }
    }

    private fun sampleFeatureCatalog() =
        LabFeatureSwitchCatalog(
            listOf(
                LabFeatureSwitch(
                    key = "futureFeature",
                    enabled = false,
                    maintainer = "owner@example.test",
                    description = "A test feature",
                    rolloutStage = FeatureSwitchRolloutStage.BETA,
                ),
            ),
        )
}
