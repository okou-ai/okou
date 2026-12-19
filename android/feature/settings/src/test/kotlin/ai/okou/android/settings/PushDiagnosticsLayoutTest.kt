package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.feature.settings.R
import ai.okou.android.push.NotificationPostResult
import ai.okou.android.push.PushDiagnosticEvent
import ai.okou.android.push.PushDiagnosticSnapshot
import ai.okou.android.push.PushRegistrationOutcome
import android.text.format.DateUtils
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
class PushDiagnosticsLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
            DateUtils.formatDateTime(
                compose.activity,
                1_765_000_000_000L,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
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
