package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.LabFeatureSwitches
import ai.okou.android.api.generated.LabFeatureSwitchesItemsItem
import ai.okou.android.api.generated.LabFeatureSwitchesItemsItemRolloutStage
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class FeatureSwitchLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unsuccessfulReconciliationShowsConfirmedValueAndKeepsEditingDisabled() {
        val item =
            LabFeatureSwitchesItemsItem(
                "futureFeature",
                false,
                "owner@example.test",
                "A server feature",
                LabFeatureSwitchesItemsItemRolloutStage.BETA,
            )
        val state =
            mutableStateOf(FeatureSwitchState(SettingsRead(LabFeatureSwitches(listOf(item)))))
        compose.setContent {
            OkouTheme {
                Column {
                    FeatureSwitchContent("Test workspace", state.value, true, 700.dp) { key, enabled
                        ->
                        state.value =
                            state.value.copy(pending = FeatureSwitchChange.Toggle(key, enabled))
                    }
                }
            }
        }
        val row = compose.onNodeWithText("futureFeature")
        row.assertIsOff().performClick()
        row.assertIsOn().assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(catalog = state.value.catalog.copy(unavailable = true))
        }
        row.assertIsOff().assertIsNotEnabled()
        compose
            .onNodeWithText("Awaiting server confirmation. Reopen this page to check again.")
            .assertExists()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun technicalKeyAndDescriptionWrapAtNarrowWidthAndLargeTextInBothThemes() {
        val dark = mutableStateOf(false)
        val key = "aFutureFeatureSwitchWithALongTechnicalName"
        val description =
            "A server-added feature with a complete description that remains readable at large font sizes."
        val catalog =
            LabFeatureSwitches(
                listOf(
                    LabFeatureSwitchesItemsItem(
                        key,
                        true,
                        "owner@example.test",
                        description,
                        LabFeatureSwitchesItemsItemRolloutStage.BETA,
                    ),
                ),
            )
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme(dark = dark.value) {
                    Column(
                        Modifier.width(320.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        FeatureSwitchContent(
                            "Test workspace",
                            FeatureSwitchState(SettingsRead(catalog)),
                            true,
                            700.dp,
                        ) { _, _ ->
                        }
                    }
                }
            }
        }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            for (text in listOf(key, description)) {
                val layouts = mutableListOf<TextLayoutResult>()
                compose
                    .onNodeWithText(text, useUnmergedTree = true)
                    .performScrollTo()
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                        assertTrue(it(layouts))
                    }
                assertFalse(layouts.single().hasVisualOverflow)
            }
        }
    }
}
