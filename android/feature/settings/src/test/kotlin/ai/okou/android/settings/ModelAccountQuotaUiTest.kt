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
import androidx.compose.runtime.Composable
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

    @Composable
    private fun RenderAccounts(
        state: WorkspaceSettingsState,
        modifier: Modifier = Modifier,
    ) {
        Column(modifier) {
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

    private fun setAccountContent(state: () -> WorkspaceSettingsState) {
        compose.setContent {
            OkouTheme(dark = false) { RenderAccounts(state(), Modifier.width(360.dp)) }
        }
    }

    private fun fiveHour(used: Double = 20.0, resetAt: String? = null) =
        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
            usedPercent = used,
            remainingPercent = 100.0 - used,
            resetAt = resetAt,
            windowSeconds = 18_000.0,
        )

    private fun weekly(used: Double = 40.0, resetAt: String? = null) =
        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
            usedPercent = used,
            remainingPercent = 100.0 - used,
            resetAt = resetAt,
            windowSeconds = 604_800.0,
        )

    private fun modelWindow(key: String, label: String, used: Double, resetAt: String? = null) =
        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem(
            usedPercent = used,
            remainingPercent = 100.0 - used,
            resetAt = resetAt,
            windowSeconds = 604_800.0,
            key = key,
            label = label,
        )

    private fun claudeState(
        fiveHour: RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour? = fiveHour(),
        weekly: RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly? = weekly(),
        modelWindows:
            List<RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem>? =
            null,
    ) =
        WorkspaceSettingsState(
            accounts =
                SettingsRead(
                    listOf(
                        claudeAccount(
                            RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                                fiveHour = fiveHour,
                                weekly = weekly,
                                modelWindows = modelWindows,
                            ),
                        ),
                    ),
                ),
        )

    @Test
    fun claudeAccountDisplaysModelWeeklyWindowFullWidthBelowOverallRow() {
        val state =
            claudeState(
                fiveHour = fiveHour(20.0, "2025-12-06T08:46:40Z"),
                weekly = weekly(40.0, "2025-12-09T12:00:00Z"),
                modelWindows = listOf(modelWindow("fable", "Fable", 55.0, "2025-12-10T10:00:00Z")),
            )
        setAccountContent { state }

        listOf("5-hour quota", "80%", "Weekly quota", "60%", "Fable weekly quota", "45%").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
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
        val state =
            claudeState(
                fiveHour = fiveHour(20.0, "2025-12-06T08:46:40Z"),
                weekly = weekly(40.0, "2025-12-09T12:00:00Z"),
                modelWindows =
                    listOf(
                        modelWindow("fable", "Fable", 55.0, "2025-12-10T10:00:00Z"),
                        modelWindow("sonnet", "Sonnet", 70.0, "2025-12-11T10:00:00Z"),
                    ),
            )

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
                    RenderAccounts(
                        state,
                        Modifier.width(width.intValue.dp)
                            .padding(horizontal = 24.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            }
        }

        val labels =
            listOf("5-hour quota", "Weekly quota", "Fable weekly quota", "Sonnet weekly quota")
        val wideBars = labels.map {
            compose.onNodeWithContentDescription(it).getUnclippedBoundsInRoot()
        }
        val fableLabelWide = compose.onNodeWithText("Fable weekly quota").getUnclippedBoundsInRoot()
        assertTrue(wideBars[0].right <= wideBars[1].left)
        assertTrue(wideBars[2].right <= wideBars[3].left)
        assertTrue(fableLabelWide.top >= wideBars[0].bottom)
        assertEquals(wideBars[0].left, wideBars[2].left)
        assertEquals(wideBars[1].right, wideBars[3].right)

        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val stackedBars = labels.map {
                compose.onNodeWithContentDescription(it).getUnclippedBoundsInRoot()
            }
            val stackedLabels = labels.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
            stackedBars.drop(1).forEach { bar ->
                assertEquals(stackedBars[0].left, bar.left)
                assertEquals(stackedBars[0].right, bar.right)
            }
            stackedLabels.zipWithNext().forEach { (prev, next) ->
                assertTrue(prev.bottom <= next.top)
            }
            labels.forEach { compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
        }
    }

    @Test
    fun sharedWeeklyPoolClampingUpdatesRenderedPercentagesWithoutClampingOverallWindows() {
        val state =
            mutableStateOf(
                claudeState(
                    fiveHour = fiveHour(20.0),
                    weekly = weekly(40.0),
                    modelWindows = listOf(modelWindow("fable", "Fable", 100.0)),
                ),
            )
        setAccountContent { state.value }

        compose.onNodeWithText("80%").assertIsDisplayed()
        compose.onNodeWithText("60%").assertIsDisplayed()
        compose.onAllNodesWithText("0%").assertCountEquals(1)

        compose.runOnIdle {
            state.value =
                claudeState(
                    fiveHour = fiveHour(20.0),
                    weekly = weekly(100.0),
                    modelWindows = listOf(modelWindow("fable", "Fable", 45.0)),
                )
        }
        compose.onAllNodesWithText("0%").assertCountEquals(3)
        compose.onNodeWithText("80%").assertDoesNotExist()
        compose.onNodeWithText("55%").assertDoesNotExist()
    }

    @Test
    fun accountsWithoutModelWindowsKeepOneAndTwoWindowLayoutsUnchanged() {
        val state = mutableStateOf(claudeState(fiveHour = fiveHour(25.0), weekly = weekly(50.0)))
        setAccountContent { state.value }

        val shortDual =
            compose.onNodeWithContentDescription("5-hour quota").getUnclippedBoundsInRoot()
        val weeklyDual =
            compose.onNodeWithContentDescription("Weekly quota").getUnclippedBoundsInRoot()
        assertTrue(shortDual.right <= weeklyDual.left)
        compose.onNodeWithText("Fable weekly quota").assertDoesNotExist()

        compose.runOnIdle {
            state.value =
                claudeState(fiveHour = null, weekly = weekly(50.0), modelWindows = emptyList())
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
