package ai.okou.android.settings

import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.settings.WorkspaceBillingCategory as Category
import ai.okou.android.settings.WorkspaceCreditBreakdownItem as BreakdownItem
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

internal class CreditBalanceLayoutTest : SettingsLayoutFixture() {

    private val fixedNow = Instant.parse("2026-12-20T00:00:00Z").toEpochMilliseconds()

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-420dpi")
    fun creditBalanceRendersTierBreakdownNeverExpiresOverdraftAndPausedAutoRecharge() {
        var openedMemberBalances = false
        compose.setScaledContent {
            CreditBalance(
                workspace = "Acme",
                state = sampleState(pausedAutoRecharge = true),
                waitingForWorkspace = false,
                onOpenMemberBalances = { openedMemberBalances = true },
                nowMillis = { fixedNow },
            )
        }

        text("Personal usage pack").performScrollTo().assertIsDisplayed()
        text("860", substring = true).performScrollTo().assertIsDisplayed()
        text("Bonus credits").assertTextEquals("Bonus credits", "60")
        text("Workspace balance").performScrollTo().assertIsDisplayed()
        assertTeamPlanRow(stacked = false)
        assertScrollableDetails(
            "Pro plan",
            "Leftover credits from previous plan",
            "Paused",
            "Paused after consecutive payment failures.",
            "Never expires",
            "25 credits covered a previous overdraft.",
        )

        compose
            .onNode(hasClickAction())
            .assertTextEquals("Member balances")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertTrue(openedMemberBalances)
    }

    private fun assertScrollableDetails(vararg labels: String) {
        for (label in labels) text(label, substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun memberBalancesShowsZeroCreditMemberAndExpandsAdditionsWithoutDuplicateHeading() {
        compose.setScaledContent { MemberBalances() }

        assertScrollableDetails("Alex Chen", "林 明")
        text("No active usage pack credits").performScrollTo().assertIsDisplayed()
        text("Credit additions (1)")
            .performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
            .performClick()
        text("Credit additions (1)")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        text("+800", substring = true).performScrollTo().assertIsDisplayed()
        // Expanded disclosure must not repeat a standalone "Credit additions" heading inside.
        text("Credit additions").assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun expandedMemberAdditionsFollowTheCardWidthWithinAWiderWindow() {
        val cardWidth = mutableStateOf(312.dp)
        compose.setScaledContent { Column(Modifier.width(cardWidth.value)) { MemberBalances() } }

        text("Credit additions (1)").performScrollTo().performClick()
        val label = text("Purchased", useUnmergedTree = true)
        val amount = text("+800", useUnmergedTree = true)
        assertEquals(label.getUnclippedBoundsInRoot().top, amount.getUnclippedBoundsInRoot().top)

        compose.runOnIdle { cardWidth.value = 311.dp }
        val stackedLabel = label.getUnclippedBoundsInRoot()
        val stackedAmount = amount.getUnclippedBoundsInRoot()
        assertTrue(stackedAmount.top >= stackedLabel.bottom)
        assertEquals(stackedLabel.left, stackedAmount.left)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun memberCardsStayVisibleWhenProfilesArriveWhileCreditsArePending() {
        val clock = TestTimeSource()
        val sample = sampleState(pausedAutoRecharge = false)
        val state =
            mutableStateOf(
                sample.copy(
                    orgMembers = SettingsRead(initialReadStartedAt = clock.markNow()),
                    memberCredits = SettingsRead(),
                ),
            )
        clock += ContentReadFeedbackDelayMillis.milliseconds
        var card = Color.Unspecified
        compose.mainClock.autoAdvance = false
        compose.setScaledContent {
            card = LocalOkouColors.current.groupedRow
            Column(Modifier.testTag("balances").background(Color.Magenta)) {
                MemberBalances(state.value)
            }
        }
        fun assertCardVisible() {
            val pixels = compose.onNodeWithTag("balances").captureToImage().toPixelMap()
            // The bottom card's padding stays painted even when the shimmer crosses its text.
            assertEquals(card, pixels[pixels.width / 2, pixels.height - 8])
        }
        assertCardVisible()
        fun show(next: CreditBalanceState) {
            compose.runOnIdle { Snapshot.withMutableSnapshot { state.value = next } }
            compose.mainClock.advanceTimeByFrame()
        }
        show(sample.copy(memberCredits = SettingsRead(initialReadStartedAt = clock.markNow())))
        assertCardVisible()
        text("Alex Chen").assertDoesNotExist()
        show(sample)
        text("Alex Chen").assertIsDisplayed()
    }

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
    fun narrowWidthAndLargeTextStackCleanlyInLightAndDarkThemes() = assertNarrowBalanceLayout()

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-392dpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun stackedBalancesAlignAtFractionalDensityWithLargeText() = assertNarrowBalanceLayout()

    private fun assertNarrowBalanceLayout() {
        val dark = mutableStateOf(false)
        val clock = TestTimeSource()
        val loaded = sampleState(pausedAutoRecharge = false)
        val state =
            mutableStateOf(
                loaded.copy(
                    workspaceCredits = SettingsRead(initialReadStartedAt = clock.markNow()),
                ),
            )
        clock += ContentReadFeedbackDelayMillis.milliseconds
        compose.setScaledContent(dark = { dark.value }) {
            CreditBalance(
                workspace = "Acme",
                state = state.value,
                waitingForWorkspace = false,
                onOpenMemberBalances = {},
                nowMillis = { fixedNow },
            )
        }

        val placeholderValue =
            compose
                .onAllNodesWithTag("credit-balance-placeholder-value", useUnmergedTree = true)
                .onFirst()
                .performScrollTo()
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val description =
            compose
                .onAllNodesWithTag("credit-balance-placeholder-description", useUnmergedTree = true)
                .onFirst()
                .getUnclippedBoundsInRoot()
        assertEquals(description.left, placeholderValue.left)
        assertTrue(description.bottom <= placeholderValue.top)
        compose.runOnIdle { state.value = loaded }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            assertTeamPlanRow(stacked = true, dark = isDark)
            assertEquals(
                placeholderValue.left,
                text("2,000", useUnmergedTree = true).getUnclippedBoundsInRoot().left,
            )
            assertNavigationTitleFits("Member balances")
            compose.assertNoVisualOverflow("Team plan", "Pro plan", "Auto-recharge")
        }
    }

    private fun assertNavigationTitleFits(title: String) {
        text(title).assertHasClickAction()
        val layout = compose.textLayouts(title).single()
        val visible = text(title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // Compose can reconstruct a wider semantics paragraph. Check the lines and viewport.
        assertFalse("$title overflowed vertically", layout.didOverflowHeight)
        for (line in 0 until layout.lineCount) {
            assertFalse("$title was ellipsized", layout.isLineEllipsized(line))
            assertTrue(
                "$title line $line extends beyond ${layout.size}",
                layout.getLineLeft(line) >= -1f &&
                    layout.getLineRight(line) <= layout.size.width + 1f,
            )
        }
        assertEquals(title.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertEquals("$title width was clipped", layout.size.width.toFloat(), visible.width, 1f)
        assertEquals("$title height was clipped", layout.size.height.toFloat(), visible.height, 1f)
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

    private fun assertTeamPlanRow(stacked: Boolean, dark: Boolean = false) {
        val description = "Monthly plan credits, resets each billing cycle"
        val row =
            text("Team plan")
                .performScrollTo()
                .assertIsDisplayed()
                .assertTextEquals("Team plan", description, "2,000")

        fun bounds(text: String) = text(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

        val label = bounds("Team plan")
        val value = bounds("2,000")
        val supporting = bounds(description)
        assertTrue(label.left > row.getUnclippedBoundsInRoot().left)
        assertEquals(label.left, supporting.left)
        assertTrue(supporting.top >= label.bottom)
        if (stacked) {
            assertTrue(value.top >= supporting.bottom)
            assertEquals(label.left, value.left)
            // The dot stays beside the title even when the description wraps onto multiple lines.
            val pixels = row.captureToImage().toPixelMap()
            val x = with(compose.density) { 5.dp.roundToPx() }
            val y = with(compose.density) { ((label.bottom - label.top) / 2).roundToPx() }
            assertEquals(creditBalanceCategoryColor(Category.PLAN, "team", dark), pixels[x, y])
        } else {
            assertTrue(value.left >= label.right)
            assertEquals(label.top, value.top)
        }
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
