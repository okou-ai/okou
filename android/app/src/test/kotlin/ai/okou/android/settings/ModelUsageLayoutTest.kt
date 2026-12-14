package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.UsageSubscriptionTokens
import ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItem
import ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItemByModelItem
import ai.okou.android.api.generated.UsageSubscriptionTokensGranularity
import ai.okou.android.api.generated.UsageSubscriptionTokensModelsItem
import ai.okou.android.api.generated.UsageSubscriptionTokensPeriod
import ai.okou.android.api.generated.UsageSubscriptionTokensTotals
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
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
class ModelUsageLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun emptyRangeShowsEmDashAndHidesModelSection() {
        val emptyUsage =
            UsageSubscriptionTokens(
                period =
                    UsageSubscriptionTokensPeriod(
                        "2026-12-13T00:00:00Z",
                        "2026-12-13T23:59:59Z",
                    ),
                granularity = UsageSubscriptionTokensGranularity.HOUR,
                timezone = "UTC",
                totals = UsageSubscriptionTokensTotals(0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
                models = emptyList(),
                buckets = emptyList(),
            )
        compose.setContent {
            OkouTheme {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    ModelUsageContent(
                        workspaceName = "Acme",
                        state =
                            ModelUsageState(
                                selectedRange = ModelUsageRange.Today,
                                timezone = "UTC",
                                data = SettingsRead(emptyUsage),
                            ),
                        onSelectRange = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Total tokens", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("—", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithText("No subscription token usage in this time range.")
            .assertIsDisplayed()
        compose.onNodeWithText("By model").assertDoesNotExist()
    }

    @Test
    fun emptySeriesWithPositiveTotalsShowsEmptyStateInsteadOfBarlessChart() {
        val barless = sampleUsage().copy(models = emptyList())
        compose.setContent {
            OkouTheme {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    ModelUsageContent(
                        workspaceName = "Acme",
                        state =
                            ModelUsageState(
                                selectedRange = ModelUsageRange.Today,
                                timezone = "UTC",
                                data = SettingsRead(barless),
                            ),
                        onSelectRange = {},
                    )
                }
            }
        }
        compose
            .onNodeWithText("No subscription token usage in this time range.")
            .assertIsDisplayed()
        compose.onNodeWithContentDescription("Today: 125K tokens").assertDoesNotExist()
        compose.onNodeWithText("By model").assertDoesNotExist()
    }

    @Test
    fun tapChartInspectsEmptyIntervalAndTogglesClosed() {
        val usage = sampleUsage()
        compose.setContent {
            OkouTheme {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    ModelUsageContent(
                        workspaceName = "Acme",
                        state =
                            ModelUsageState(
                                selectedRange = ModelUsageRange.Today,
                                timezone = "UTC",
                                data = SettingsRead(usage),
                            ),
                        onSelectRange = {},
                    )
                }
            }
        }
        val chart = compose.onNodeWithContentDescription("Today: 125K tokens").performScrollTo()
        // Center of 3 buckets selects the middle zero-usage bucket ("10:00").
        chart.performTouchInput { click(center) }
        compose.onNodeWithText("10:00").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No usage in this interval.").performScrollTo().assertIsDisplayed()

        // Tapping the same bucket again toggles the detail strip closed.
        compose
            .onNodeWithContentDescription("Today: 125K tokens. 10:00: 0 tokens")
            .performScrollTo()
            .performTouchInput { click(center) }
        compose.onNodeWithText("No usage in this interval.").assertDoesNotExist()
        compose.onNodeWithContentDescription("Today: 125K tokens").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowWidthAndLargeTextWrapModelLabelAndMetricsInBothThemes() {
        val dark = mutableStateOf(false)
        val longModel = "Claude Sonnet 4 Extended Context Preview"
        val usage = sampleUsage(modelLabel = longModel)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme(dark = dark.value) {
                    Column(
                        Modifier.width(320.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        ModelUsageContent(
                            workspaceName = "Acme",
                            state =
                                ModelUsageState(
                                    selectedRange = ModelUsageRange.Today,
                                    timezone = "UTC",
                                    data = SettingsRead(usage),
                                ),
                            onSelectRange = {},
                        )
                    }
                }
            }
        }
        // Open the inline bucket detail strip for the first non-zero bucket (09:00) so stacked
        // detail strip rows are also verified at 320dp + 200% font scale.
        val chart = compose.onNodeWithContentDescription("Today: 125K tokens").performScrollTo()
        chart.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        chart.performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("09:00").performScrollTo().assertIsDisplayed()

        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            for (text in listOf("Total tokens", "Cache hit rate", "09:00", longModel)) {
                val nodes = compose.onAllNodesWithText(text, useUnmergedTree = true)
                val count = nodes.fetchSemanticsNodes().size
                assertTrue("Expected at least one node for '$text'", count >= 1)
                for (index in 0 until count) {
                    val layouts = mutableListOf<TextLayoutResult>()
                    nodes[index].performScrollTo().assertIsDisplayed().performSemanticsAction(
                        SemanticsActions.GetTextLayoutResult,
                    ) {
                        assertTrue(it(layouts))
                    }
                    val layout = layouts.single()
                    assertFalse(
                        "Text '$text'[$index] overflowed (dark=$isDark, w=${layout.didOverflowWidth}, h=${layout.didOverflowHeight}, lines=${layout.lineCount}, size=${layout.size})",
                        layout.hasVisualOverflow,
                    )
                }
            }
        }
    }

    private fun sampleUsage(modelLabel: String = "Claude Sonnet 4") =
        UsageSubscriptionTokens(
            period =
                UsageSubscriptionTokensPeriod(
                    "2026-12-13T00:00:00Z",
                    "2026-12-13T23:59:59Z",
                ),
            granularity = UsageSubscriptionTokensGranularity.HOUR,
            timezone = "UTC",
            totals =
                UsageSubscriptionTokensTotals(
                    totalTokens = 125_000.0,
                    inputTokens = 20_000.0,
                    outputTokens = 15_000.0,
                    cacheReadTokens = 80_000.0,
                    cacheWriteTokens = 10_000.0,
                    requests = 12.0,
                ),
            models =
                listOf(
                    UsageSubscriptionTokensModelsItem(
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
                    UsageSubscriptionTokensBucketsItem(
                        bucketStart = "2026-12-13T09:00:00Z",
                        bucketKey = "b0",
                        label = "09:00",
                        totalTokens = 75_000.0,
                        requests = 7.0,
                        byModel =
                            listOf(
                                UsageSubscriptionTokensBucketsItemByModelItem(
                                    modelKey = "claude-sonnet-4",
                                    totalTokens = 75_000.0,
                                    inputTokens = 12_000.0,
                                    outputTokens = 9_000.0,
                                    cacheReadTokens = 48_000.0,
                                    cacheWriteTokens = 6_000.0,
                                    requests = 7.0,
                                ),
                            ),
                    ),
                    UsageSubscriptionTokensBucketsItem(
                        bucketStart = "2026-12-13T10:00:00Z",
                        bucketKey = "b1",
                        label = "10:00",
                        totalTokens = 0.0,
                        requests = 0.0,
                        byModel = emptyList(),
                    ),
                    UsageSubscriptionTokensBucketsItem(
                        bucketStart = "2026-12-13T11:00:00Z",
                        bucketKey = "b2",
                        label = "11:00",
                        totalTokens = 50_000.0,
                        requests = 5.0,
                        byModel =
                            listOf(
                                UsageSubscriptionTokensBucketsItemByModelItem(
                                    modelKey = "claude-sonnet-4",
                                    totalTokens = 50_000.0,
                                    inputTokens = 8_000.0,
                                    outputTokens = 6_000.0,
                                    cacheReadTokens = 32_000.0,
                                    cacheWriteTokens = 4_000.0,
                                    requests = 5.0,
                                ),
                            ),
                    ),
                ),
        )
}
