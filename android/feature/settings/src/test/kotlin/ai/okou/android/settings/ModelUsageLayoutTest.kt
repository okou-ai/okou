package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.feature.settings.R
import ai.okou.android.formatShortDateTime
import ai.okou.android.push.NotificationPostResult
import ai.okou.android.push.PushDiagnosticEvent
import ai.okou.android.push.PushDiagnosticSnapshot
import ai.okou.android.push.PushRegistrationOutcome
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.util.Locale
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
    fun narrowWidthAndLargeTextWrapModelLabelAndMetrics() {
        val longModel = "Claude Sonnet 4 Extended Context Preview"
        renderUsage(sampleUsage(modelLabel = longModel), fontScale = 2f, widthDp = 320)
        // Open the inline bucket detail strip for the first non-zero bucket (09:00) so stacked
        // detail strip rows are also verified at 320dp + 200% font scale.
        val chart = compose.onNodeWithContentDescription("Today: 125K tokens").performScrollTo()
        chart.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        chart.performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("09:00").performScrollTo().assertIsDisplayed()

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
                    "Text '$text'[$index] overflowed (w=${layout.didOverflowWidth}, h=${layout.didOverflowHeight}, lines=${layout.lineCount}, size=${layout.size})",
                    layout.hasVisualOverflow,
                )
            }
        }
    }

    private fun renderUsage(
        usage: ModelUsageSnapshot,
        fontScale: Float? = null,
        widthDp: Int? = null,
    ) {
        compose.setContent {
            val columnModifier =
                Modifier.let { if (widthDp != null) it.width(widthDp.dp) else it }
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp)
            val content: @Composable () -> Unit = {
                OkouTheme {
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
            }
            if (fontScale != null) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                    content = content,
                )
            } else {
                content()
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

    @Test
    fun tokenAndAxisFormattersFollowCompactThresholds() {
        assertEquals("0", formatTokenCount(0.0, Locale.US))
        assertEquals("9,999", formatTokenCount(9_999.0, Locale.US))
        assertEquals("10K", formatTokenCount(10_000.0, Locale.US))
        assertEquals("12.5K", formatTokenCount(12_500.0, Locale.US))
        assertEquals("1.2M", formatTokenCount(1_200_000.0, Locale.US))

        assertEquals("0", formatAxisTokenCount(0.0, Locale.US))
        assertEquals("500", formatAxisTokenCount(500.0, Locale.US))
        assertEquals("1K", formatAxisTokenCount(1_000.0, Locale.US))
        assertEquals("2.5K", formatAxisTokenCount(2_500.0, Locale.US))
    }

    @Test
    fun checkingAndMissingRecordsStayDistinctFromObservedOutcomes() {
        val device = mutableStateOf<DevicePushStatus?>(null)
        val events = mutableStateOf(PushDiagnosticSnapshot())
        compose.setContent {
            OkouTheme {
                Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    PushDiagnosticsContent(device.value, events.value)
                }
            }
        }
        compose.onNodeWithText("Google Play services").assertExists()
        compose.onNodeWithText("App notifications").assertExists()
        compose.onNodeWithText("Chat runs channel").assertExists()
        compose.onAllNodesWithText("Checking…").assertCountEquals(3)
        compose.onAllNodesWithText("No record").assertCountEquals(2)
        compose.runOnIdle {
            device.value =
                DevicePushStatus(false, false, R.string.settings_push_diagnostics_channel_missing)
            events.value =
                PushDiagnosticSnapshot(
                    registration =
                        PushDiagnosticEvent(1_765_000_000_000L, PushRegistrationOutcome.Registered),
                    receipt =
                        PushDiagnosticEvent(
                            1_764_999_000_000L,
                            NotificationPostResult.ForegroundSuppressed,
                        ),
                )
        }
        compose.onNodeWithText("Unavailable").assertExists()
        compose.onNodeWithText("Off").assertExists()
        compose.onNodeWithText("Not created").assertExists()
        compose.onNodeWithText("Registered").assertExists()
        compose.onNodeWithText("Skipped while workspace was in the foreground").assertExists()
        compose.runOnIdle {
            device.value = DevicePushStatus(true, true, R.string.settings_notifications_on)
        }
        val registrationLabels =
            listOf(
                PushRegistrationOutcome.NotRegistered to "Not registered",
                PushRegistrationOutcome.PermissionDenied to "Blocked by system settings",
                PushRegistrationOutcome.Unavailable to "Unavailable",
                PushRegistrationOutcome.Failed to "Registration sync failed",
            )
        for ((outcome, label) in registrationLabels) {
            compose.runOnIdle {
                events.value =
                    PushDiagnosticSnapshot(
                        registration = PushDiagnosticEvent(1_765_000_000_000L, outcome),
                    )
            }
            compose.onNodeWithText(label).assertExists()
        }
        val receiptLabels =
            listOf(
                NotificationPostResult.Posted to "Posted to notification tray",
                NotificationPostResult.Blocked to "Blocked by system settings",
                NotificationPostResult.SessionRejected to "Skipped for current session",
            )
        for ((outcome, label) in receiptLabels) {
            compose.runOnIdle {
                events.value =
                    PushDiagnosticSnapshot(
                        receipt = PushDiagnosticEvent(1_765_000_000_000L, outcome),
                    )
            }
            compose.onNodeWithText(label).assertExists()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowLargeTextKeepsCompleteDeviceValuesAndEvents() {
        val expectedTime =
            formatShortDateTime(
                compose.activity,
                compose.activity.resources.configuration.locales[0],
                1_765_000_000_000L,
            )
        setNarrowLargeTextContent {
            PushDiagnosticsContent(
                DevicePushStatus(true, false, R.string.settings_push_diagnostics_channel_missing),
                PushDiagnosticSnapshot(
                    receipt =
                        PushDiagnosticEvent(
                            1_765_000_000_000L,
                            NotificationPostResult.ForegroundSuppressed,
                        ),
                ),
            )
        }
        for (text in
            listOf(
                "Google Play services",
                "Available",
                "App notifications",
                "Off",
                "Chat runs channel",
                "Not created",
                "Push handling",
                expectedTime,
                "Skipped while workspace was in the foreground",
            )) {
            assertReadableWithoutOverflow(text)
        }
        compose.onNodeWithText("App notifications", useUnmergedTree = true).performScrollTo()
        val label =
            compose
                .onNodeWithText("App notifications", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        val value = compose.onNodeWithText("Off", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(value.top >= label.bottom)
        assertEquals(label.left, value.left)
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
        val row = compose.onNodeWithText("futureFeature")
        row.assertIsOff().performClick()
        row.assertIsOn().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(pending = null) }
        row.assertIsOff().assertIsEnabled()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun featureSwitchTechnicalKeyAndDescriptionWrapAtNarrowWidthAndLargeText() {
        val key = "aFutureFeatureSwitchWithALongTechnicalName"
        val description =
            "A server-added feature with a complete description that remains readable at large font sizes."
        val catalog =
            LabFeatureSwitchCatalog(
                listOf(
                    LabFeatureSwitch(
                        key,
                        true,
                        "owner@example.test",
                        description,
                        FeatureSwitchRolloutStage.BETA,
                    ),
                ),
            )
        setNarrowLargeTextContent {
            FeatureSwitchContent(FeatureSwitchState(SettingsRead(catalog)), true, 700.dp) { _, _ ->
            }
        }
        for (text in listOf(key, description)) {
            assertReadableWithoutOverflow(text)
        }
    }

    private fun setNarrowLargeTextContent(content: @Composable ColumnScope.() -> Unit) {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2f)) {
                OkouTheme {
                    Column(
                        Modifier.width(320.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                        content = content,
                    )
                }
            }
        }
    }

    private fun assertReadableWithoutOverflow(text: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose
            .onNodeWithText(text, useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
        val layout = layouts.single()
        assertEquals(text, layout.layoutInput.text.text)
        assertFalse(
            "Complete text must remain readable: $text; " +
                "size=${layout.size}, constraints=${layout.layoutInput.constraints}, " +
                "lines=${layout.lineCount}, widthOverflow=${layout.didOverflowWidth}, " +
                "heightOverflow=${layout.didOverflowHeight}",
            layout.hasVisualOverflow,
        )
    }
}
