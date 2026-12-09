package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRow
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.updates.AppUpdateSettings
import ai.okou.android.updates.UpdateCheck
import ai.okou.android.updates.UpdateTransfer
import ai.okou.android.updates.UpdateUiState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class SettingsDetailLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun googleAiSectionAppearsWheneverLinkedWithoutPilotGate() {
        val chatGpt =
            RecoverySubscriptionsSubscriptionsItem(
                id = "chatgpt",
                isActive = true,
                type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                needsReconnect = false,
                lastRefreshErrorCode = null,
            )
        val googleAi =
            chatGpt.copy(
                id = "google",
                type = RecoverySubscriptionsSubscriptionsItemType.ANTIGRAVITY,
                accountEmail = "google@example.test",
                needsReconnect = true,
            )
        val state = mutableStateOf(WorkspaceSettingsState())
        compose.setContent {
            OkouTheme(dark = false) {
                Column {
                    ModelAccounts(
                        "Test workspace",
                        state.value,
                        560.dp,
                        activateAccount = {},
                        openOnWeb = {},
                    )
                }
            }
        }
        compose.onNodeWithText("ChatGPT").assertExists()
        compose.onNodeWithText("Claude").assertExists()
        compose.onNodeWithText("Google AI").assertDoesNotExist()

        compose.runOnIdle {
            state.value = WorkspaceSettingsState(accounts = SettingsRead(listOf(googleAi)))
        }
        compose.onNodeWithText("No model accounts connected").assertDoesNotExist()
        val claudeOnlyGoogle = compose.onNodeWithText("Claude").getUnclippedBoundsInRoot()
        val googleOnly = compose.onNodeWithText("Google AI").getUnclippedBoundsInRoot()
        assertTrue(googleOnly.top >= claudeOnlyGoogle.bottom)
        compose.onNodeWithText("google@example.test").assertExists()
        compose.onNodeWithText("Reconnect on Web").assertExists()

        compose.runOnIdle {
            state.value = WorkspaceSettingsState(accounts = SettingsRead(listOf(chatGpt, googleAi)))
        }
        val claude = compose.onNodeWithText("Claude").getUnclippedBoundsInRoot()
        val google = compose.onNodeWithText("Google AI").getUnclippedBoundsInRoot()
        assertTrue(google.top >= claude.bottom)
        compose.onNodeWithText("google@example.test").assertExists()

        compose.runOnIdle {
            state.value = state.value.copy(accounts = SettingsRead(listOf(chatGpt)))
        }
        compose.onNodeWithText("Google AI").assertDoesNotExist()
        compose.onNodeWithText("No accounts connected").assertExists()
    }

    @Test
    fun settingsValuesAdaptWhileModelAccountStatusStaysBelowTheName() {
        val width = mutableIntStateOf(311)
        val fontScale = mutableFloatStateOf(1.3f)
        val account =
            RecoverySubscriptionsSubscriptionsItem(
                id = "test-account",
                isActive = true,
                type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                accountEmail = "test@example.com",
                needsReconnect = false,
                lastRefreshErrorCode = null,
            )
        val state = WorkspaceSettingsState(accounts = SettingsRead(listOf(account)))
        compose.setContent {
            val window = LocalWindowInfo.current
            val density = Density(LocalDensity.current.density, fontScale.floatValue)
            val windowSize =
                with(density) {
                    IntSize(400.dp.roundToPx(), 800.dp.roundToPx())
                }
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val containerSize = windowSize
                    },
            ) {
                OkouTheme(dark = false) {
                    Column(Modifier.width(width.intValue.dp)) {
                        SettingsGroup {
                            SettingsRow("Language", leading = {}, value = "English")
                            SettingsDetailRow("Purchased credits", "1,234,567.89")
                            AppUpdateSettings(
                                UpdateUiState(
                                    installedVersion = "1.0.0",
                                    check = UpdateCheck.Checked,
                                    transfer = UpdateTransfer.Idle,
                                    sdk = 35,
                                ),
                                open = {},
                            )
                            SettingsRow(
                                "Inline override",
                                leading = {},
                                value = "Inline",
                                valueBelowTitle = false,
                            )
                            SettingsRow(
                                "Stacked override",
                                leading = {},
                                value = "Below",
                                valueBelowTitle = true,
                            )
                        }
                        ModelAccounts(
                            "Test workspace",
                            state,
                            560.dp,
                            activateAccount = {},
                            openOnWeb = {},
                        )
                    }
                }
            }
        }

        assertPlacement("Language", "English", stacked = true)
        assertPlacement("Purchased credits", "1,234,567.89", stacked = true)
        assertPlacement("App updates", "Up to date", stacked = true)
        assertPlacement("test@example.com", "Currently in use", stacked = true)
        assertPlacement("Inline override", "Inline", stacked = false)
        compose.onNodeWithTag("content-empty-illustration").assertDoesNotExist()

        compose.runOnIdle { width.intValue = 312 }
        assertPlacement("Language", "English", stacked = false)
        assertPlacement("Purchased credits", "1,234,567.89", stacked = false)
        assertPlacement("App updates", "Up to date", stacked = false)
        assertPlacement("test@example.com", "Currently in use", stacked = true)
        assertPlacement("Stacked override", "Below", stacked = true)

        compose.runOnIdle { fontScale.floatValue = 1.31f }
        assertPlacement("Language", "English", stacked = true)
        assertPlacement("Purchased credits", "1,234,567.89", stacked = true)
        assertPlacement("App updates", "Up to date", stacked = true)
        assertPlacement("test@example.com", "Currently in use", stacked = true)
    }

    private fun assertPlacement(title: String, value: String, stacked: Boolean) {
        val titleBounds =
            compose.onNodeWithText(title, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val valueBounds =
            compose.onNodeWithText(value, useUnmergedTree = true).getUnclippedBoundsInRoot()
        if (stacked) {
            assertEquals(titleBounds.left, valueBounds.left)
            assertTrue("$value belongs below $title", valueBounds.top >= titleBounds.bottom)
        } else {
            assertTrue("$value belongs beside $title", valueBounds.left >= titleBounds.right)
            assertTrue(
                "$value belongs on the same row as $title",
                valueBounds.top < titleBounds.bottom,
            )
        }
    }
}
