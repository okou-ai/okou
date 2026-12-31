package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.push.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.time.TestTimeSource
import org.junit.Assert.*
import org.junit.Test

internal class ModelUsageLayoutTest : SettingsLayoutFixture() {

    @Test
    fun fastUsageReadKeepsTheFilterInPlaceAndNeverAnnouncesLoading() {
        val state =
            mutableStateOf(
                ModelUsageState(
                    data = SettingsRead(initialReadStartedAt = TestTimeSource().markNow()),
                ),
            )
        compose.mainClock.autoAdvance = false
        compose.setScaledContent {
            ModelUsageContent(workspaceName = "Acme", state = state.value, onSelectRange = {})
        }
        val loading = desc("Refreshing model usage")
        val filter = text("Today")
        val bounds = filter.assertIsEnabled().getUnclippedBoundsInRoot()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis / 2)
        loading.assertDoesNotExist()

        compose.runOnIdle {
            Snapshot.withMutableSnapshot {
                state.value = ModelUsageState(timezone = "UTC", data = SettingsRead(sampleUsage()))
            }
        }
        compose.mainClock.advanceTimeByFrame()
        desc("Today: 125K tokens").assertExists()
        loading.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis)
        loading.assertDoesNotExist()
        assertEquals(bounds, filter.getUnclippedBoundsInRoot())
    }

    @Test
    fun usageReadInheritsTheRemainingAccessDelay() {
        val waiting = mutableStateOf(true)
        val state = mutableStateOf(ModelUsageState())
        compose.mainClock.autoAdvance = false
        compose.setScaledContent(widthDp = 320, fontScale = 2f) {
            ModelUsageContent(
                workspaceName = "Acme",
                state = state.value,
                waitingForAccess = waiting.value,
                onSelectRange = {},
            )
        }
        val loading = desc("Refreshing model usage")
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis / 2)
        loading.assertDoesNotExist()
        val filter = text("Today")
        val bounds = filter.assertIsNotEnabled().getUnclippedBoundsInRoot()

        compose.runOnIdle { Snapshot.withMutableSnapshot { waiting.value = false } }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(bounds, filter.assertIsEnabled().getUnclippedBoundsInRoot())
        compose.runOnIdle {
            Snapshot.withMutableSnapshot {
                state.value =
                    ModelUsageState(
                        data = SettingsRead(initialReadStartedAt = TestTimeSource().markNow()),
                    )
            }
        }
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis / 2 + 48)
        loading.assertIsDisplayed()
        assertEquals(bounds, filter.getUnclippedBoundsInRoot())

        compose.runOnIdle {
            Snapshot.withMutableSnapshot {
                state.value = ModelUsageState(timezone = "UTC", data = SettingsRead(sampleUsage()))
            }
        }
        compose.mainClock.advanceTimeByFrame()
        loading.assertDoesNotExist()
        desc("Today: 125K tokens").assertExists()
        assertEquals(bounds, filter.getUnclippedBoundsInRoot())
    }

    @Test
    fun emptySeriesWithPositiveTotalsShowsEmptyStateInsteadOfBarlessChart() {
        renderUsage(sampleUsage().copy(models = emptyList()))
        text("No subscription token usage in this time range.").assertIsDisplayed()
        desc("Today: 125K tokens").assertDoesNotExist()
        text("By model").assertDoesNotExist()
    }

    @Test
    fun changingLocaleUpdatesTheSelectedDescriptionAndDetailsTogether() {
        val locales = mutableStateOf(LocaleList("en-US"))
        val state = ModelUsageState(timezone = "UTC", data = SettingsRead(sampleUsage()))
        compose.setScaledContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(locales.value)) {
                ModelUsageContent(workspaceName = "Acme", state = state, onSelectRange = {})
            }
        }
        desc("Today: 125K tokens").performScrollTo().performTouchInput {
            click(percentOffset(0.2f, 0.5f))
        }
        desc("Today: 125K tokens. 09:00: 75K tokens").assertExists()
        text("75K tokens · Cache 72.7%").assertExists()

        compose.runOnIdle { locales.value = LocaleList("zh-Hans-CN") }
        desc("今天：12.5万 tokens。09:00：7.5万 tokens").assertExists()
        text("7.5万 tokens · 缓存 72.7%").assertExists()
        text("7.5万").assertExists()
    }

    @Test
    fun rtlDragSelectsTheLastIntervalAndHighlightKeepsTheSelection() {
        val state = ModelUsageState(timezone = "UTC", data = SettingsRead(sampleUsage()))
        compose.setScaledContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.LayoutDirection(LayoutDirection.Rtl),
            ) {
                ModelUsageContent(workspaceName = "Acme", state = state, onSelectRange = {})
            }
        }
        desc("Today: 125K tokens").performScrollTo().performTouchInput { swipeLeft() }
        val selected = desc("Today: 125K tokens. 11:00: 50K tokens")
        selected.assertExists()
        val model = compose.onNode(hasText("Claude Sonnet 4") and hasClickAction())
        model.performScrollTo().performClick().assertIsSelected()
        selected.assertExists()
        text("50K tokens · Cache 72.7%").assertExists()
        model.performClick().assertIsNotSelected()
    }

    @Test
    fun keyboardSelectionRestoresChartFocusOnEscapeAndClose() =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            renderUsage(sampleUsage())
            val chart = desc("Today: 125K tokens")
            chart.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
            chart.assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
            desc("Today: 125K tokens. 09:00: 75K tokens").performKeyInput {
                pressKey(Key.DirectionRight)
            }
            desc("Today: 125K tokens. 10:00: 0 tokens").assertExists()
            text("0 tokens").assertExists()
            val close = desc("Close")
            close.performSemanticsAction(SemanticsActions.RequestFocus)
            close.assertIsFocused().performKeyInput { pressKey(Key.Escape) }
            chart.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            desc("Today: 125K tokens. 09:00: 75K tokens").assertExists()
            close.performSemanticsAction(SemanticsActions.RequestFocus)
            close.assertIsFocused().performClick()
            chart.assertIsFocused()
            close.assertDoesNotExist()
        }

    @Test
    fun intervalWithOnlyOutputShowsFourModelsAndTheirOverflowWithoutACacheRate() {
        val models =
            listOf(40, 30, 20, 17, 10, 8).map { count ->
                val tokens = count * 1_000.0
                ModelUsageModelSummary(
                    "m$count",
                    "Model $count",
                    tokens,
                    0.0,
                    tokens,
                    0.0,
                    0.0,
                    1.0,
                )
            }
        val usage = sampleUsage()
        val bucket =
            usage.buckets
                .first()
                .copy(
                    totalTokens = 125_000.0,
                    requests = 6.0,
                    byModel =
                        models.map {
                            ModelUsageBucketModel(
                                it.modelKey,
                                it.totalTokens,
                                0.0,
                                it.outputTokens,
                                0.0,
                                0.0,
                                1.0,
                            )
                        },
                )
        renderUsage(
            usage.copy(
                totals = ModelUsageTotals(125_000.0, 0.0, 125_000.0, 0.0, 0.0, 6.0),
                models = models,
                buckets = listOf(bucket),
            ),
        )
        desc("Today: 125K tokens").performScrollTo().performTouchInput { click(center) }
        desc("Today: 125K tokens. 09:00: 125K tokens").assertExists()
        text("125K tokens").assertExists()
        // Only the top four appear in both the detail strip and the full model list.
        compose.onAllNodesWithText("Model 17").assertCountEquals(2)
        compose.onAllNodesWithText("Model 10").assertCountEquals(1)
        text("Other models (2)").performScrollTo().assertIsDisplayed()
        text("18K").performScrollTo().assertIsDisplayed()
    }

    private fun renderUsage(
        usage: ModelUsageSnapshot,
        fontScale: Float? = null,
        widthDp: Int? = null,
    ) =
        compose.setScaledContent(widthDp = widthDp, fontScale = fontScale) {
            val modelUsageState = ModelUsageState(timezone = "UTC", data = SettingsRead(usage))
            ModelUsageContent(workspaceName = "Acme", state = modelUsageState, onSelectRange = {})
        }

    private fun sampleUsage(modelLabel: String = "Claude Sonnet 4"): ModelUsageSnapshot {
        fun bucket(
            hour: String,
            key: String,
            total: Double = 0.0,
            input: Double = 0.0,
            output: Double = 0.0,
            cacheRead: Double = 0.0,
            cacheWrite: Double = 0.0,
            requests: Double = 0.0,
        ) =
            ModelUsageBucket(
                bucketStart = "2026-12-13T$hour:00Z",
                bucketKey = key,
                label = hour,
                totalTokens = total,
                requests = requests,
                byModel =
                    if (total > 0.0) {
                        val modelUsageBucketModel =
                            ModelUsageBucketModel(
                                modelKey = "claude-sonnet-4",
                                totalTokens = total,
                                inputTokens = input,
                                outputTokens = output,
                                cacheReadTokens = cacheRead,
                                cacheWriteTokens = cacheWrite,
                                requests = requests,
                            )
                        listOf(modelUsageBucketModel)
                    } else emptyList(),
            )
        return ModelUsageSnapshot(
            period = ModelUsagePeriod("2026-12-13T00:00:00Z", "2026-12-13T23:59:59Z"),
            granularity = ModelUsageGranularity.HOUR,
            timezone = "UTC",
            totals =
                ModelUsageTotals(
                    totalTokens = 125_000.0,
                    inputTokens = 20_000.0,
                    outputTokens = 15_000.0,
                    cacheReadTokens = 80_000.0,
                    cacheWriteTokens = 10_000.0,
                    requests = 12.0,
                ),
            models =
                listOf(
                    ModelUsageModelSummary(
                        modelKey = "claude-sonnet-4",
                        label = modelLabel,
                        totalTokens = 125_000.0,
                        inputTokens = 20_000.0,
                        outputTokens = 15_000.0,
                        cacheReadTokens = 80_000.0,
                        cacheWriteTokens = 10_000.0,
                        requests = 12.0,
                    ),
                ),
            buckets =
                listOf(
                    bucket("09:00", "b0", 75_000.0, 12_000.0, 9_000.0, 48_000.0, 6_000.0, 7.0),
                    bucket("10:00", "b1"),
                    bucket("11:00", "b2", 50_000.0, 8_000.0, 6_000.0, 32_000.0, 4_000.0, 5.0),
                ),
        )
    }

    @Test
    fun tokenAndAxisFormattersFollowCompactThresholds() {
        val formats = ModelUsageNumberFormats(Locale.US)
        assertEquals("0", formats.tokenCount(0.0))
        assertEquals("9,999", formats.tokenCount(9_999.0))
        assertEquals("10,000", formats.tokenCount(9_999.5))
        assertEquals("10K", formats.tokenCount(10_000.0))
        assertEquals("12.5K", formats.tokenCount(12_500.0))
        assertEquals("12.6K", formats.tokenCount(12_599.0))
        assertEquals("1.2M", formats.tokenCount(1_200_000.0))

        assertEquals("0", formats.axisTokenCount(0.0))
        assertEquals("500", formats.axisTokenCount(500.0))
        assertEquals("1,000", formats.axisTokenCount(999.5))
        assertEquals("1K", formats.axisTokenCount(1_000.0))
        assertEquals("2.5K", formats.axisTokenCount(2_500.0))
        assertEquals("2,500", formats.tokenCount(2_500.0))
    }

    @Test
    fun featureSwitchesStopLoadingWhenWorkspaceVerificationFailsBeforeDebugAccessResolves() {
        val failed = mutableStateOf(false)
        compose.setContent {
            OkouTheme {
                Column {
                    FeatureSwitchPage(
                        model = null,
                        actionsEnabled = false,
                        viewportHeight = 700.dp,
                        startupReadFailed = failed.value,
                    )
                }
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
    fun failedFeatureSwitchToggleRestoresTheConfirmedValueAndReenablesEditing() {
        val item =
            LabFeatureSwitch(
                "futureFeature",
                false,
                "owner@example.test",
                "A server feature",
                FeatureSwitchRolloutStage.BETA,
            )
        val state =
            mutableStateOf(FeatureSwitchState(SettingsRead(LabFeatureSwitchCatalog(listOf(item)))))
        compose.setContent {
            OkouTheme {
                Column {
                    FeatureSwitchContent(state.value, true, 700.dp) { key, enabled ->
                        state.value =
                            state.value.copy(pending = FeatureSwitchChange.Toggle(key, enabled))
                    }
                }
            }
        }
        val row = text("futureFeature")
        row.assertIsOff().performClick()
        row.assertIsOn().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(pending = null) }
        row.assertIsOff().assertIsEnabled()
    }
}
