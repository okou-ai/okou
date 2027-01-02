package ai.okou.android.settings

import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.OkouTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

internal class FeatureSwitchPageTest : SettingsLayoutFixture() {
    @Test
    fun switchingFromTheAccessCheckToALateCatalogDoesNotRestartLoading() {
        val state = mutableStateOf(FeatureSwitchState())
        compose.setContent {
            OkouTheme {
                FeatureSwitchContent(state.value, actionsEnabled = true) { _, _ ->
                    error("unexpected write")
                }
            }
        }
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        val skeleton = compose.onNodeWithTag("feature-switches-skeleton")
        skeleton.assertIsDisplayed()
        val input = desc("Search feature switches")
        val initial = input.assertIsNotEnabled().getUnclippedBoundsInRoot()
        compose.runOnIdle {
            state.value =
                FeatureSwitchState(SettingsRead(initialReadStartedAt = TestTimeSource().markNow()))
        }
        skeleton.assertIsDisplayed()
        text("No matching feature switches").assertDoesNotExist()
        compose.runOnIdle {
            state.value = FeatureSwitchState(SettingsRead(LabFeatureSwitchCatalog(emptyList())))
        }
        skeleton.assertDoesNotExist()
        text("No matching feature switches").assertIsDisplayed()
        assertEquals(initial, input.assertIsEnabled().getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h1100dp-mdpi")
    fun searchAndMaintainerFilterKeepStageOrderAndPendingActionsSeparate() {
        val catalog =
            LabFeatureSwitchCatalog(
                listOf(
                    LabFeatureSwitch(
                        "hidden",
                        false,
                        "Other",
                        "Preview",
                        FeatureSwitchRolloutStage.INTERNAL,
                    ),
                    LabFeatureSwitch(
                        "staff",
                        false,
                        "Team",
                        "Preview",
                        FeatureSwitchRolloutStage.INTERNAL,
                    ),
                    LabFeatureSwitch(
                        "Zebra",
                        false,
                        "Team",
                        "Preview",
                        FeatureSwitchRolloutStage.RELEASED,
                    ),
                    LabFeatureSwitch(
                        "betaPreview",
                        false,
                        "Team",
                        "New",
                        FeatureSwitchRolloutStage.BETA,
                    ),
                    LabFeatureSwitch(
                        "alpha",
                        false,
                        "Team",
                        "Preview",
                        FeatureSwitchRolloutStage.ALPHA,
                    ),
                    LabFeatureSwitch(
                        "apple",
                        false,
                        "Team",
                        "Preview",
                        FeatureSwitchRolloutStage.RELEASED,
                    ),
                ),
            )
        val state = mutableStateOf(FeatureSwitchState(SettingsRead(catalog)))
        compose.setContent {
            OkouTheme {
                FeatureSwitchContent(state.value, actionsEnabled = true) { key, enabled ->
                    state.value =
                        state.value.copy(pending = FeatureSwitchChange.Toggle(key, enabled))
                }
            }
        }

        text("Maintainer: All maintainers").performClick()
        text("Team").performClick()
        text("hidden").assertDoesNotExist()
        val order =
            listOf(
                "Released",
                "apple",
                "Zebra",
                "Beta",
                "betaPreview",
                "Alpha",
                "alpha",
                "Internal",
                "staff",
            )
        val positions = order.map { text(it).assertIsDisplayed().getUnclippedBoundsInRoot().top }
        assertEquals(positions.sorted(), positions)
        text("apple").performClick()
        text("apple").assertIsOn().assertIsNotEnabled()
        val input = desc("Search feature switches")
        input.assertIsEnabled().performTextInput("  PREVIEW  ")
        text("betaPreview").assertIsDisplayed().assertIsNotEnabled()
        text("hidden").assertDoesNotExist()
        input.performTextReplacement("no matches")
        text("No matching feature switches").assertIsDisplayed()
        input.performTextReplacement("team")
        text("apple").assertIsOn().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(pending = null) }
        input.assertIsFocused().assertTextEquals("team")
        text("Maintainer: Team").assertIsDisplayed()
        text("apple").assertIsOff().assertIsEnabled()
    }

    @Test
    fun aRefreshKeepsTheVisibleSwitchAndSearchAfterScrollingDuringASave() {
        fun read(first: Int) =
            SettingsRead(
                LabFeatureSwitchCatalog(
                    (first..50).map {
                        LabFeatureSwitch(
                            "flag$it",
                            false,
                            "Team",
                            "Preview",
                            FeatureSwitchRolloutStage.BETA,
                        )
                    },
                ),
            )
        val state = mutableStateOf(FeatureSwitchState(read(10)))
        compose.setContent {
            OkouTheme {
                FeatureSwitchContent(state.value, actionsEnabled = true) { key, enabled ->
                    state.value =
                        state.value.copy(pending = FeatureSwitchChange.Toggle(key, enabled))
                }
            }
        }

        text("flag10").performClick()
        desc("Search feature switches").performTextInput("preview")
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToKey("switch:flag30")
        val anchor = text("flag30")
        val before = anchor.assertIsDisplayed().assertIsNotEnabled().getUnclippedBoundsInRoot().top
        compose.runOnIdle { state.value = FeatureSwitchState(read(1)) }
        assertEquals(
            before,
            anchor.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot().top,
        )
        list.performScrollToIndex(0)
        desc("Search feature switches").assertTextEquals("preview")
        text("flag1").assertIsDisplayed().assertIsEnabled()
    }
}
