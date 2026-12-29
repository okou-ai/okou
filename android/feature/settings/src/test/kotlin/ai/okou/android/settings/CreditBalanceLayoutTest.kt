package ai.okou.android.settings

import ai.okou.android.settings.WorkspaceBillingCategory as Category
import ai.okou.android.settings.WorkspaceCreditBreakdownItem as BreakdownItem
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import kotlin.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

internal class CreditBalanceLayoutTest : SettingsLayoutFixture() {

    private val fixedNow = Instant.parse("2026-12-20T00:00:00Z").toEpochMilliseconds()

    @Test
    fun memberBalancesWaitsOrShowsErrorInsteadOfFabricatingZerosWhenMemberCreditsUnconfirmed() {
        val sample = sampleState(pausedAutoRecharge = false)
        val unavailable = mutableStateOf(false)
        compose.setScaledContent {
            MemberBalances(
                sample.copy(
                    memberCredits = SettingsRead(value = null, unavailable = unavailable.value),
                ),
            )
        }

        text("Alex Chen", substring = true).assertDoesNotExist()
        text("No active usage pack credits").assertDoesNotExist()

        compose.runOnIdle { unavailable.value = true }
        text("Couldn’t load", substring = true).assertIsDisplayed()
        text("No active usage pack credits").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun memberBalancesStackCleanlyAndKeepMonogramInsideCircleAtLargeFontScale() {
        compose.setScaledContent { MemberBalances() }
        compose.assertNoVisualOverflow(
            "Alex Chen",
            "林 明",
            "Credit additions (1)",
            "No active usage pack credits",
        )
        compose.assertMonogramInsideCircle("A", expectHiddenFromMergedTree = true)
        compose.assertMonogramInsideCircle("林", expectHiddenFromMergedTree = true)
    }

    @Composable
    private fun ColumnScope.MemberBalances(
        state: CreditBalanceState = sampleState(pausedAutoRecharge = false),
    ) =
        MemberCreditBalancesPage(
            workspace = "Acme",
            state = state,
            waitingForWorkspace = false,
            nowMillis = { fixedNow },
        )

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
        val usagePackMemberCredits =
            UsagePackMemberCredits(
                memberId = "user-1",
                totalCredits = 860,
                purchasedCredits = 800,
                bonusCredits = 60,
                creditGrants = listOf(packGrant),
            )
        val memberCredits = listOf(usagePackMemberCredits)
        val autoRecharge =
            if (pausedAutoRecharge)
                WorkspaceAutoRechargeSummary(
                    enabled = false,
                    threshold = 500.0,
                    amount = 2000.0,
                    disabledReason = WorkspaceAutoRechargeDisabledReason.CONSECUTIVE_FAILURES,
                )
            else WorkspaceAutoRechargeSummary(enabled = true, threshold = 500.0, amount = 2000.0)
        val workspaceSummary =
            WorkspaceCreditSummary(
                credits = 2750.0,
                tier = "team",
                creditBreakdown =
                    listOf(
                        BreakdownItem(Category.PLAN, "Team", 2000.0, "team"),
                        BreakdownItem(Category.PLAN, "Pro", 350.0, "pro"),
                        BreakdownItem(Category.PAYASYOUGO, "Pay as you go", 400.0, null),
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
