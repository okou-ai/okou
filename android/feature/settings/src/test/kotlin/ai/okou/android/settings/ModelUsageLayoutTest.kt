package ai.okou.android.settings

import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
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
        renderUsage(
            sampleUsage()
                .copy(
                    totals = ModelUsageTotals(0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
                    models = emptyList(),
                    buckets = emptyList(),
                ),
        )
        compose.onNodeWithText("Total tokens", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("—", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNodeWithText("No subscription token usage in this time range.")
            .assertIsDisplayed()
        compose.onNodeWithText("By model").assertDoesNotExist()
    }

    @Test
    fun emptySeriesWithPositiveTotalsShowsEmptyStateInsteadOfBarlessChart() {
        renderUsage(sampleUsage().copy(models = emptyList()))
        compose
            .onNodeWithText("No subscription token usage in this time range.")
            .assertIsDisplayed()
        compose.onNodeWithContentDescription("Today: 125K tokens").assertDoesNotExist()
        compose.onNodeWithText("By model").assertDoesNotExist()
    }

    @Test
    fun tapChartInspectsEmptyIntervalAndTogglesClosed() {
        renderUsage(sampleUsage())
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
        renderUsage(
            sampleUsage(modelLabel = longModel),
            dark = { dark.value },
            fontScale = 2f,
            widthDp = 320,
        )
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

    private fun renderUsage(
        usage: ModelUsageSnapshot,
        dark: (() -> Boolean)? = null,
        fontScale: Float? = null,
        widthDp: Int? = null,
    ) {
        compose.setContent {
            val columnModifier =
                Modifier.let { if (widthDp != null) it.width(widthDp.dp) else it }
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp)
            val content: @Composable () -> Unit = {
                Column(columnModifier, verticalArrangement = Arrangement.spacedBy(24.dp)) {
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
            val themed: @Composable () -> Unit = {
                if (dark != null) OkouTheme(dark = dark(), content = content)
                else OkouTheme(content = content)
            }
            if (fontScale != null) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                    content = themed,
                )
            } else {
                themed()
            }
        }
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
                        listOf(
                            ModelUsageBucketModel(
                                modelKey = "claude-sonnet-4",
                                totalTokens = total,
                                inputTokens = input,
                                outputTokens = output,
                                cacheReadTokens = cacheRead,
                                cacheWriteTokens = cacheWrite,
                                requests = requests,
                            ),
                        )
                    } else emptyList(),
            )
        return ModelUsageSnapshot(
            period =
                ModelUsagePeriod(
                    "2026-12-13T00:00:00Z",
                    "2026-12-13T23:59:59Z",
                ),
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
}
