package ai.okou.android.settings

import ai.okou.android.OkouTheme
import android.content.Intent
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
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
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class CreditBalanceLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val fixedNow = Instant.parse("2026-12-20T00:00:00Z").toEpochMilliseconds()

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-420dpi")
    fun creditBalanceRendersTierBreakdownNeverExpiresOverdraftAndPausedAutoRecharge() {
        var openedMemberBalances = false
        var openedCreditUsage = false
        renderContent {
            CreditBalance(
                workspace = "Acme",
                state = sampleState(pausedAutoRecharge = true),
                waitingForWorkspace = false,
                onOpenMemberBalances = { openedMemberBalances = true },
                onOpenCreditUsage = { openedCreditUsage = true },
                nowMillis = { fixedNow },
            )
        }

        compose.onNodeWithText("Personal usage pack").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("860", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Member balances").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Workspace balance").performScrollTo().assertIsDisplayed()
        assertTeamPlanRow(stacked = false)
        compose.onNodeWithText("Pro plan", substring = true).performScrollTo().assertIsDisplayed()
        compose
            .onNodeWithText("Leftover credits from previous plan", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Paused", substring = true).performScrollTo().assertIsDisplayed()
        compose
            .onNodeWithText("Paused after consecutive payment failures.", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose
            .onNodeWithText("Never expires", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose
            .onNodeWithText("25 credits covered a previous overdraft.", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        compose.onNodeWithText("Member balances").performScrollTo().performClick()
        assertTrue(openedMemberBalances)
        compose.onNodeWithText("Credit usage").performScrollTo().performClick()
        assertTrue(openedCreditUsage)
    }

    @Test
    fun memberBalancesShowsZeroCreditMemberAndExpandsAdditionsWithoutDuplicateHeading() {
        renderContent {
            MemberCreditBalancesPage(
                workspace = "Acme",
                state = sampleState(pausedAutoRecharge = false),
                waitingForWorkspace = false,
                nowMillis = { fixedNow },
            )
        }

        compose.onNodeWithText("Alex Chen", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("林 明", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No active usage pack credits").performScrollTo().assertIsDisplayed()
        compose
            .onNodeWithText("Credit additions (1)")
            .performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
            .performClick()
        compose
            .onNodeWithText("Credit additions (1)")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        compose.onNodeWithText("+800", substring = true).performScrollTo().assertIsDisplayed()
        // Expanded disclosure must not repeat a standalone "Credit additions" heading inside.
        compose.onNodeWithText("Credit additions").assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun expandedMemberAdditionsFollowTheCardWidthWithinAWiderWindow() {
        val cardWidth = mutableStateOf(312.dp)
        renderContent {
            Column(Modifier.width(cardWidth.value)) {
                MemberCreditBalancesPage(
                    workspace = "Acme",
                    state = sampleState(pausedAutoRecharge = false),
                    waitingForWorkspace = false,
                    nowMillis = { fixedNow },
                )
            }
        }

        compose.onNodeWithText("Credit additions (1)").performScrollTo().performClick()
        val label = compose.onNodeWithText("Purchased", useUnmergedTree = true)
        val amount = compose.onNodeWithText("+800", useUnmergedTree = true)
        assertEquals(label.getUnclippedBoundsInRoot().top, amount.getUnclippedBoundsInRoot().top)

        compose.runOnIdle { cardWidth.value = 311.dp }
        val stackedLabel = label.getUnclippedBoundsInRoot()
        val stackedAmount = amount.getUnclippedBoundsInRoot()
        assertTrue(stackedAmount.top >= stackedLabel.bottom)
        assertEquals(stackedLabel.left, stackedAmount.left)
    }

    @Test
    fun memberBalancesWaitsOrShowsErrorInsteadOfFabricatingZerosWhenMemberCreditsUnconfirmed() {
        val sample = sampleState(pausedAutoRecharge = false)
        val unavailable = mutableStateOf(false)
        renderContent {
            MemberCreditBalancesPage(
                workspace = "Acme",
                state =
                    sample.copy(
                        memberCredits = SettingsRead(value = null, unavailable = unavailable.value),
                    ),
                waitingForWorkspace = false,
                nowMillis = { fixedNow },
            )
        }

        compose.onNodeWithText("Alex Chen", substring = true).assertDoesNotExist()
        compose.onNodeWithText("No active usage pack credits").assertDoesNotExist()

        compose.runOnIdle { unavailable.value = true }
        compose.onNodeWithText("Couldn’t load", substring = true).assertIsDisplayed()
        compose.onNodeWithText("No active usage pack credits").assertDoesNotExist()
    }

    @Test
    fun creditBalanceAndMemberBalancesShareOneSystemTimeFormatReceiver() {
        val showMembers = mutableStateOf(false)
        renderContent {
            if (showMembers.value) {
                MemberCreditBalancesPage(
                    workspace = "Acme",
                    state = sampleState(pausedAutoRecharge = false),
                    waitingForWorkspace = false,
                    nowMillis = { fixedNow },
                )
            } else {
                CreditBalance(
                    workspace = "Acme",
                    state = sampleState(pausedAutoRecharge = false),
                    waitingForWorkspace = false,
                    onOpenMemberBalances = {},
                    onOpenCreditUsage = {},
                    nowMillis = { fixedNow },
                )
            }
        }
        compose.waitForIdle()
        val timeReceiversOnBalance =
            Shadows.shadowOf(compose.activity.application).registeredReceivers.count {
                it.intentFilter.hasAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
        assertEquals(1, timeReceiversOnBalance)

        compose.runOnIdle { showMembers.value = true }
        compose.onNodeWithText("Credit additions (1)").performScrollTo().performClick()
        compose.waitForIdle()
        val timeReceiversOnMembers =
            Shadows.shadowOf(compose.activity.application).registeredReceivers.count {
                it.intentFilter.hasAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
        assertEquals(1, timeReceiversOnMembers)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-392dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowWidthAndLargeTextStackCleanlyInLightAndDarkThemes() {
        val dark = mutableStateOf(false)
        renderContent(dark = { dark.value }, fontScale = 2f, widthDp = 320) {
            CreditBalance(
                workspace = "Acme",
                state = sampleState(pausedAutoRecharge = false),
                waitingForWorkspace = false,
                onOpenMemberBalances = {},
                onOpenCreditUsage = {},
                nowMillis = { fixedNow },
            )
        }

        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            assertTeamPlanRow(stacked = true)
            for (text in listOf("Team plan", "Pro plan", "Auto-recharge", "Credit usage")) {
                val nodes = compose.onAllNodesWithText(text, useUnmergedTree = true)
                val count = nodes.fetchSemanticsNodes().size
                assertTrue("Expected node for '$text'", count >= 1)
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun memberBalancesStackCleanlyAndKeepMonogramInsideCircleAtLargeFontScale() {
        val dark = mutableStateOf(false)
        renderContent(dark = { dark.value }, fontScale = 2f, widthDp = 320) {
            MemberCreditBalancesPage(
                workspace = "Acme",
                state = sampleState(pausedAutoRecharge = false),
                waitingForWorkspace = false,
                nowMillis = { fixedNow },
            )
        }

        val maxAvatarPx = (40f * compose.activity.resources.displayMetrics.density).toInt()
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            for (text in
                listOf(
                    "Alex Chen",
                    "林 明",
                    "Credit additions (1)",
                    "No active usage pack credits",
                    "A",
                    "林",
                )) {
                val nodes = compose.onAllNodesWithText(text, useUnmergedTree = true)
                val count = nodes.fetchSemanticsNodes().size
                assertTrue("Expected node for '$text'", count >= 1)
                for (index in 0 until count) {
                    val layouts = mutableListOf<TextLayoutResult>()
                    nodes[index].performScrollTo().assertIsDisplayed().performSemanticsAction(
                        SemanticsActions.GetTextLayoutResult,
                    ) {
                        assertTrue(it(layouts))
                    }
                    val layout = layouts.single()
                    if (text == "A" || text == "林") {
                        compose.onNodeWithText(text).assertDoesNotExist()
                        assertFalse(
                            "Monogram overflowed vertically (dark=$isDark, size=${layout.size})",
                            layout.didOverflowHeight,
                        )
                        val glyphWidth = layout.getLineRight(0) - layout.getLineLeft(0)
                        assertTrue(
                            "Monogram exceeded 40dp circle (dark=$isDark, glyphWidth=$glyphWidth, size=${layout.size}, max=$maxAvatarPx)",
                            glyphWidth < maxAvatarPx &&
                                layout.size.width < maxAvatarPx &&
                                layout.size.height < maxAvatarPx,
                        )
                    } else {
                        assertFalse(
                            "Text '$text'[$index] overflowed (dark=$isDark, w=${layout.didOverflowWidth}, h=${layout.didOverflowHeight}, lines=${layout.lineCount}, size=${layout.size})",
                            layout.hasVisualOverflow,
                        )
                    }
                }
            }
        }
    }

    private fun assertTeamPlanRow(stacked: Boolean) {
        val description = "Monthly plan credits, resets each billing cycle"
        compose
            .onNodeWithText("Team plan")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextEquals("Team plan", description, "2,000")

        fun bounds(text: String) =
            compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

        val label = bounds("Team plan")
        val value = bounds("2,000")
        val supporting = bounds(description)
        assertEquals(label.left, supporting.left)
        if (stacked) {
            assertTrue(value.top >= supporting.bottom)
            assertEquals(label.left, value.left)
        } else {
            assertTrue(value.left >= label.right)
            assertEquals(label.top, value.top)
        }
    }

    private fun renderContent(
        dark: (() -> Boolean)? = null,
        fontScale: Float? = null,
        widthDp: Int? = null,
        body: @Composable () -> Unit,
    ) {
        compose.setContent {
            val columnModifier =
                Modifier.let { if (widthDp != null) it.width(widthDp.dp) else it }
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp)
            val content: @Composable () -> Unit = {
                Column(columnModifier, verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    body()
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

    private fun sampleState(pausedAutoRecharge: Boolean): CreditBalanceState {
        val packGrant =
            UsagePackCreditGrant(
                id = "pack-1",
                grantType = UsagePackGrantType.PURCHASED,
                amount = 800,
                remaining = 800,
                createdAt = "2026-12-01T00:00:00Z",
                expiresAt = "2027-01-31T00:00:00Z",
            )
        val pack =
            UsagePackCredits(
                totalCredits = 860,
                purchasedCredits = 800,
                bonusCredits = 60,
                creditGrants = listOf(packGrant),
                hasUsagePack = true,
            )
        val memberCredits =
            listOf(
                UsagePackMemberCredits(
                    memberId = "user-1",
                    totalCredits = 860,
                    purchasedCredits = 800,
                    bonusCredits = 60,
                    creditGrants = listOf(packGrant),
                ),
            )
        val autoRecharge =
            if (pausedAutoRecharge) {
                WorkspaceAutoRechargeSummary(
                    enabled = false,
                    threshold = 500.0,
                    amount = 2000.0,
                    disabledReason = WorkspaceAutoRechargeDisabledReason.CONSECUTIVE_FAILURES,
                )
            } else {
                WorkspaceAutoRechargeSummary(
                    enabled = true,
                    threshold = 500.0,
                    amount = 2000.0,
                )
            }
        val workspaceSummary =
            WorkspaceCreditSummary(
                credits = 2750.0,
                tier = "team",
                creditBreakdown =
                    listOf(
                        WorkspaceCreditBreakdownItem(
                            WorkspaceBillingCategory.PLAN,
                            "Team",
                            2000.0,
                            "team",
                        ),
                        WorkspaceCreditBreakdownItem(
                            WorkspaceBillingCategory.PLAN,
                            "Pro",
                            350.0,
                            "pro",
                        ),
                        WorkspaceCreditBreakdownItem(
                            WorkspaceBillingCategory.PAYASYOUGO,
                            "Pay as you go",
                            400.0,
                            null,
                        ),
                    ),
                autoRecharge = autoRecharge,
                creditGrants =
                    listOf(
                        WorkspaceCreditGrant(
                            id = "wg-1",
                            source = "auto_recharge",
                            label = "Auto-recharge",
                            amount = 400.0,
                            remaining = 400.0,
                            overdraftApplied = 25L,
                            createdAt = "2026-12-10T00:00:00Z",
                            expiresAt = "2027-12-10T00:00:00Z",
                        ),
                    ),
            )
        val members =
            listOf(
                WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen"),
                WorkspaceMemberProfile("user-2", "lin@okou.ai", "林", "明"),
            )
        return CreditBalanceState(
            usagePack = SettingsRead(pack),
            workspaceCredits = SettingsRead(workspaceSummary),
            memberCredits = SettingsRead(memberCredits),
            orgMembers = SettingsRead(members),
            showWorkspaceCredits = true,
        )
    }
}
