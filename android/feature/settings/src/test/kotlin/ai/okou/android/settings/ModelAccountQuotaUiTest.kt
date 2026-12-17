package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsage
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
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
class ModelAccountQuotaUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val fixedNowMillis = 1_765_000_000_000L // 2025-12-06T05:46:40Z

    @Test
    fun claudeAccountDisplaysModelWeeklyWindowFullWidthBelowOverallRow() {
        val usage =
            RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                fiveHour =
                    RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
                        usedPercent = 20.0,
                        remainingPercent = 80.0,
                        resetAt = "2025-12-06T08:46:40Z",
                        windowSeconds = 18_000.0,
                    ),
                weekly =
                    RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
                        usedPercent = 40.0,
                        remainingPercent = 60.0,
                        resetAt = "2025-12-09T12:00:00Z",
                        windowSeconds = 604_800.0,
                    ),
                modelWindows =
                    listOf(
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem(
                            usedPercent = 55.0,
                            remainingPercent = 45.0,
                            resetAt = "2025-12-10T10:00:00Z",
                            windowSeconds = 604_800.0,
                            key = "fable",
                            label = "Fable",
                        ),
                    ),
            )
        val claude = claudeAccount(usage)

        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(360.dp)) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = WorkspaceSettingsState(accounts = SettingsRead(listOf(claude))),
                        viewportHeight = 800.dp,
                        activateAccount = {},
                        openOnWeb = {},
                        nowMillis = { fixedNowMillis },
                    )
                }
            }
        }

        compose.onNodeWithText("5-hour quota").assertIsDisplayed()
        compose.onNodeWithText("80%").assertIsDisplayed()
        compose.onNodeWithText("Weekly quota").assertIsDisplayed()
        compose.onNodeWithText("60%").assertIsDisplayed()
        compose.onNodeWithText("Fable weekly quota").assertIsDisplayed()
        compose.onNodeWithText("45%").assertIsDisplayed()
        compose.onAllNodesWithText("Resets", substring = true).assertCountEquals(3)

        val shortBar =
            compose.onNodeWithContentDescription("5-hour quota").getUnclippedBoundsInRoot()
        val weeklyBar =
            compose.onNodeWithContentDescription("Weekly quota").getUnclippedBoundsInRoot()
        val fableBar =
            compose.onNodeWithContentDescription("Fable weekly quota").getUnclippedBoundsInRoot()
        val fableLabel = compose.onNodeWithText("Fable weekly quota").getUnclippedBoundsInRoot()

        assertTrue(shortBar.right <= weeklyBar.left)
        assertTrue(fableLabel.top >= shortBar.bottom)
        assertTrue(fableLabel.top >= weeklyBar.bottom)
        assertEquals(shortBar.left, fableBar.left)
        assertEquals(weeklyBar.right, fableBar.right)
    }

    @Test
    fun fourQuotaWindowsRenderInTwoByTwoGridAndStackAtNarrowLargeFontInBothThemes() {
        val width = mutableIntStateOf(360)
        val fontScale = mutableFloatStateOf(1.0f)
        val dark = mutableStateOf(false)
        val usage =
            RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                fiveHour =
                    RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
                        usedPercent = 20.0,
                        remainingPercent = 80.0,
                        resetAt = "2025-12-06T08:46:40Z",
                        windowSeconds = 18_000.0,
                    ),
                weekly =
                    RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
                        usedPercent = 40.0,
                        remainingPercent = 60.0,
                        resetAt = "2025-12-09T12:00:00Z",
                        windowSeconds = 604_800.0,
                    ),
                modelWindows =
                    listOf(
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem(
                            usedPercent = 55.0,
                            remainingPercent = 45.0,
                            resetAt = "2025-12-10T10:00:00Z",
                            windowSeconds = 604_800.0,
                            key = "fable",
                            label = "Fable",
                        ),
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem(
                            usedPercent = 70.0,
                            remainingPercent = 30.0,
                            resetAt = "2025-12-11T10:00:00Z",
                            windowSeconds = 604_800.0,
                            key = "sonnet",
                            label = "Sonnet",
                        ),
                    ),
            )
        val state = WorkspaceSettingsState(accounts = SettingsRead(listOf(claudeAccount(usage))))

        compose.setContent {
            val window = LocalWindowInfo.current
            val density = Density(LocalDensity.current.density, fontScale.floatValue)
            val windowSize =
                with(density) { IntSize(width.intValue.dp.roundToPx(), 800.dp.roundToPx()) }
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val containerSize = windowSize
                    },
            ) {
                OkouTheme(dark = dark.value) {
                    Column(
                        Modifier.width(width.intValue.dp)
                            .padding(horizontal = 24.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        ModelAccounts(
                            workspace = "Test workspace",
                            state = state,
                            viewportHeight = 800.dp,
                            activateAccount = {},
                            openOnWeb = {},
                            nowMillis = { fixedNowMillis },
                        )
                    }
                }
            }
        }

        val shortQuota = compose.onNodeWithContentDescription("5-hour quota")
        val weeklyQuota = compose.onNodeWithContentDescription("Weekly quota")
        val fableQuota = compose.onNodeWithContentDescription("Fable weekly quota")
        val sonnetQuota = compose.onNodeWithContentDescription("Sonnet weekly quota")

        val shortWide = shortQuota.getUnclippedBoundsInRoot()
        val weeklyWide = weeklyQuota.getUnclippedBoundsInRoot()
        val fableWide = fableQuota.getUnclippedBoundsInRoot()
        val sonnetWide = sonnetQuota.getUnclippedBoundsInRoot()
        val fableLabelWide = compose.onNodeWithText("Fable weekly quota").getUnclippedBoundsInRoot()
        assertTrue(shortWide.right <= weeklyWide.left)
        assertTrue(fableWide.right <= sonnetWide.left)
        assertTrue(fableLabelWide.top >= shortWide.bottom)
        assertEquals(shortWide.left, fableWide.left)
        assertEquals(weeklyWide.right, sonnetWide.right)

        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val shortStacked = shortQuota.getUnclippedBoundsInRoot()
            val weeklyStacked = weeklyQuota.getUnclippedBoundsInRoot()
            val fableStacked = fableQuota.getUnclippedBoundsInRoot()
            val sonnetStacked = sonnetQuota.getUnclippedBoundsInRoot()
            val shortLabel = compose.onNodeWithText("5-hour quota").getUnclippedBoundsInRoot()
            val weeklyLabel = compose.onNodeWithText("Weekly quota").getUnclippedBoundsInRoot()
            val fableLabel = compose.onNodeWithText("Fable weekly quota").getUnclippedBoundsInRoot()
            val sonnetLabel =
                compose.onNodeWithText("Sonnet weekly quota").getUnclippedBoundsInRoot()

            assertEquals(shortStacked.left, weeklyStacked.left)
            assertEquals(shortStacked.right, weeklyStacked.right)
            assertEquals(shortStacked.left, fableStacked.left)
            assertEquals(shortStacked.right, fableStacked.right)
            assertEquals(shortStacked.left, sonnetStacked.left)
            assertEquals(shortStacked.right, sonnetStacked.right)
            assertTrue(shortLabel.bottom <= weeklyLabel.top)
            assertTrue(weeklyLabel.bottom <= fableLabel.top)
            assertTrue(fableLabel.bottom <= sonnetLabel.top)

            compose.onNodeWithText("5-hour quota").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Weekly quota").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Fable weekly quota").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Sonnet weekly quota").performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun sharedWeeklyPoolClampingUpdatesRenderedPercentagesWithoutClampingOverallWindows() {
        val modelExhausted =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour =
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
                            usedPercent = 20.0,
                            remainingPercent = 80.0,
                            resetAt = null,
                            windowSeconds = 18_000.0,
                        ),
                    weekly =
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
                            usedPercent = 40.0,
                            remainingPercent = 60.0,
                            resetAt = null,
                            windowSeconds = 604_800.0,
                        ),
                    modelWindows =
                        listOf(
                            RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem(
                                usedPercent = 100.0,
                                remainingPercent = 0.0,
                                resetAt = null,
                                windowSeconds = 604_800.0,
                                key = "fable",
                                label = "Fable",
                            ),
                        ),
                ),
            )
        val weeklyExhausted =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour =
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
                            usedPercent = 20.0,
                            remainingPercent = 80.0,
                            resetAt = null,
                            windowSeconds = 18_000.0,
                        ),
                    weekly =
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
                            usedPercent = 100.0,
                            remainingPercent = 0.0,
                            resetAt = null,
                            windowSeconds = 604_800.0,
                        ),
                    modelWindows =
                        listOf(
                            RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem(
                                usedPercent = 45.0,
                                remainingPercent = 55.0,
                                resetAt = null,
                                windowSeconds = 604_800.0,
                                key = "fable",
                                label = "Fable",
                            ),
                        ),
                ),
            )
        val state =
            mutableStateOf(
                WorkspaceSettingsState(accounts = SettingsRead(listOf(modelExhausted))),
            )

        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(360.dp)) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = state.value,
                        viewportHeight = 800.dp,
                        activateAccount = {},
                        openOnWeb = {},
                        nowMillis = { fixedNowMillis },
                    )
                }
            }
        }

        compose.onNodeWithText("80%").assertIsDisplayed()
        compose.onNodeWithText("60%").assertIsDisplayed()
        compose.onAllNodesWithText("0%").assertCountEquals(1)

        compose.runOnIdle {
            state.value = WorkspaceSettingsState(accounts = SettingsRead(listOf(weeklyExhausted)))
        }
        compose.onAllNodesWithText("0%").assertCountEquals(3)
        compose.onNodeWithText("80%").assertDoesNotExist()
        compose.onNodeWithText("55%").assertDoesNotExist()
    }

    @Test
    fun accountsWithoutModelWindowsKeepOneAndTwoWindowLayoutsUnchanged() {
        val twoWindows =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour =
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
                            usedPercent = 25.0,
                            remainingPercent = 75.0,
                            resetAt = null,
                            windowSeconds = 18_000.0,
                        ),
                    weekly =
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
                            usedPercent = 50.0,
                            remainingPercent = 50.0,
                            resetAt = null,
                            windowSeconds = 604_800.0,
                        ),
                    modelWindows = null,
                ),
            )
        val oneWindow =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour = null,
                    weekly =
                        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
                            usedPercent = 50.0,
                            remainingPercent = 50.0,
                            resetAt = null,
                            windowSeconds = 604_800.0,
                        ),
                    modelWindows = emptyList(),
                ),
            )
        val state =
            mutableStateOf(WorkspaceSettingsState(accounts = SettingsRead(listOf(twoWindows))))

        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(360.dp)) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = state.value,
                        viewportHeight = 800.dp,
                        activateAccount = {},
                        openOnWeb = {},
                        nowMillis = { fixedNowMillis },
                    )
                }
            }
        }

        val shortDual =
            compose.onNodeWithContentDescription("5-hour quota").getUnclippedBoundsInRoot()
        val weeklyDual =
            compose.onNodeWithContentDescription("Weekly quota").getUnclippedBoundsInRoot()
        assertTrue(shortDual.right <= weeklyDual.left)
        compose.onNodeWithText("Fable weekly quota").assertDoesNotExist()

        compose.runOnIdle {
            state.value = WorkspaceSettingsState(accounts = SettingsRead(listOf(oneWindow)))
        }
        compose.onNodeWithContentDescription("5-hour quota").assertDoesNotExist()
        val weeklySingle =
            compose.onNodeWithContentDescription("Weekly quota").getUnclippedBoundsInRoot()
        assertEquals(shortDual.left, weeklySingle.left)
        assertEquals(weeklyDual.right, weeklySingle.right)
    }

    private fun claudeAccount(usage: RecoverySubscriptionsSubscriptionsItemSubscriptionUsage) =
        RecoverySubscriptionsSubscriptionsItem(
            id = "claude-active",
            isActive = true,
            type = RecoverySubscriptionsSubscriptionsItemType.CLAUDE_CODE_OAUTH_TOKEN,
            framework = RecoverySubscriptionsSubscriptionsItemFramework.CLAUDE_CODE,
            createdAt = "2025-12-01T00:00:00Z",
            updatedAt = "2025-12-01T00:00:00Z",
            accountEmail = "claude@example.test",
            planType = "max",
            subscriptionUsage = usage,
            needsReconnect = false,
            lastRefreshErrorCode = null,
        )
}
