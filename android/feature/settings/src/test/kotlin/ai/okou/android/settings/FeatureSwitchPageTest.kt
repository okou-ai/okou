package ai.okou.android.settings

import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.OkouTheme
import ai.okou.android.settings.FeatureSwitchRolloutStage.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

internal class FeatureSwitchPageTest : SettingsLayoutFixture() {
    private val state = mutableStateOf(FeatureSwitchState())

    private fun switch(
        key: String,
        stage: FeatureSwitchRolloutStage = BETA,
        owner: String = "Team",
        description: String = "Preview",
    ) = LabFeatureSwitch(key, false, owner, description, stage)

    private fun catalog(items: List<LabFeatureSwitch>) =
        FeatureSwitchState(SettingsRead(LabFeatureSwitchCatalog(items)))

    private fun render() {
        compose.setContent {
            OkouTheme {
                FeatureSwitchContent(state.value, actionsEnabled = true) { key, enabled ->
                    state.value =
                        state.value.copy(pending = FeatureSwitchChange.Toggle(key, enabled))
                }
            }
        }
    }

    @Test
    fun featureSwitchesStopLoadingWhenWorkspaceVerificationFailsBeforeDebugAccessResolves() {
        val failed = mutableStateOf(false)
        compose.setContent {
            OkouTheme {
                FeatureSwitchPage(
                    model = null,
                    actionsEnabled = false,
                    startupReadFailed = failed.value,
                )
            }
        }
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        val skeleton = compose.onNodeWithTag("feature-switches-skeleton")
        skeleton.assertIsDisplayed()

        compose.runOnIdle { failed.value = true }
        text("Couldn’t load").assertIsDisplayed()
        skeleton.assertDoesNotExist()
        desc("Search feature switches").assertIsDisplayed().assertIsNotEnabled()
        text("Maintainer: All maintainers").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun aLateCatalogKeepsTheAccessSkeletonUntilEmptyIsConfirmed() {
        compose.mainClock.autoAdvance = false
        render()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        val skeleton = compose.onNodeWithTag("feature-switches-skeleton")
        skeleton.assertIsDisplayed()
        val input = desc("Search feature switches")
        val initial = input.assertIsNotEnabled().getUnclippedBoundsInRoot()
        compose.runOnIdle {
            state.value =
                FeatureSwitchState(SettingsRead(initialReadStartedAt = TestTimeSource().markNow()))
        }
        compose.mainClock.advanceTimeBy(48)
        skeleton.assertIsDisplayed()
        text("No matching feature switches").assertDoesNotExist()
        compose.runOnIdle { state.value = catalog(emptyList()) }
        compose.mainClock.advanceTimeBy(48)
        skeleton.assertDoesNotExist()
        text("No matching feature switches").assertIsDisplayed()
        assertEquals(initial, input.assertIsEnabled().getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h1100dp-mdpi")
    fun aMaintainerFilterKeepsStagesInOrderAndSearchWorksThroughRollback() {
        state.value =
            catalog(
                listOf(
                    switch("hidden", INTERNAL, owner = "Other"),
                    switch("staff", INTERNAL),
                    switch("Zebra", RELEASED),
                    switch("betaPreview", BETA, description = "New"),
                    switch("alpha", ALPHA),
                    switch("apple", RELEASED),
                ),
            )
        render()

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
        text("apple").assertIsOff().performClick()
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
        fun flags(first: Int) = catalog((first..50).map { switch("flag$it") })
        state.value = flags(10)
        render()
        text("flag50").assertDoesNotExist()
        text("flag10").performClick()
        desc("Search feature switches").performTextInput("preview")
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToKey("flag30")
        val anchor = text("flag30")
        val before = anchor.assertIsDisplayed().assertIsNotEnabled().getUnclippedBoundsInRoot().top
        compose.runOnIdle { state.value = flags(1) }
        assertEquals(
            before,
            anchor.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot().top,
        )
        list.performScrollToIndex(0)
        desc("Search feature switches").assertTextEquals("preview")
        text("flag1").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun anInsertionBelowTheVisibleStageHeadingKeepsTheFirstSwitchInPlace() {
        val rows = listOf(switch("released", RELEASED)) + (10..30).map { switch("flag$it") }
        state.value = catalog(rows)
        render()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToKey(BETA)
        text("Beta").assertIsDisplayed()
        val first = text("flag10")
        val before = first.assertIsDisplayed().getUnclippedBoundsInRoot().top

        compose.runOnIdle { state.value = catalog(rows + switch("flag01")) }
        assertEquals(before, first.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        list.performScrollToKey("flag01")
        text("flag01").assertIsDisplayed()
    }
}
