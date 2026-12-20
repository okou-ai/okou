package ai.okou.android.settings

import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CreditUsagePresentationTest {
    @Test
    fun neverExpiresMatchesAutoRechargeAndHundredYearHorizon() {
        val now = Instant.parse("2026-12-20T00:00:00Z").toEpochMilliseconds()
        assertTrue(isCreditGrantNeverExpires("auto_recharge", "2027-01-01T00:00:00Z", now))
        assertTrue(isCreditGrantNeverExpires("top_up", "2128-01-01T00:00:00Z", now))
        assertFalse(isCreditGrantNeverExpires("subscription", "2027-01-01T00:00:00Z", now))
        assertFalse(isCreditGrantNeverExpires("subscription", "invalid-date", now))
    }

    @Test
    fun earliestUsagePackExpiryPicksSoonestRemainingNonPerpetualGrant() {
        val now = Instant.parse("2026-12-20T00:00:00Z").toEpochMilliseconds()
        val grants =
            listOf(
                UsagePackCreditGrant(
                    id = "g-zero",
                    grantType = UsagePackGrantType.PURCHASED,
                    amount = 100,
                    remaining = 0,
                    createdAt = "2026-11-01T00:00:00Z",
                    expiresAt = "2026-12-21T00:00:00Z",
                ),
                UsagePackCreditGrant(
                    id = "g-perpetual",
                    grantType = UsagePackGrantType.PURCHASED,
                    amount = 100,
                    remaining = 100,
                    createdAt = "2026-11-01T00:00:00Z",
                    expiresAt = "2130-01-01T00:00:00Z",
                ),
                UsagePackCreditGrant(
                    id = "g-later",
                    grantType = UsagePackGrantType.PURCHASED,
                    amount = 200,
                    remaining = 150,
                    createdAt = "2026-12-01T00:00:00Z",
                    expiresAt = "2027-02-01T00:00:00Z",
                ),
                UsagePackCreditGrant(
                    id = "g-sooner",
                    grantType = UsagePackGrantType.PURCHASED,
                    amount = 100,
                    remaining = 50,
                    createdAt = "2026-11-15T00:00:00Z",
                    expiresAt = "2027-01-10T00:00:00Z",
                ),
            )
        assertEquals(
            Instant.parse("2027-01-10T00:00:00Z"),
            earliestUsagePackExpiry(grants, UsagePackGrantType.PURCHASED, now),
        )
        assertNull(earliestUsagePackExpiry(grants, UsagePackGrantType.BONUS, now))
    }

    @Test
    fun mergeWorkspaceBreakdownDistinguishesTeamAndProTiersAndDropsZero() {
        val merged =
            mergeWorkspaceBreakdownItems(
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
                        WorkspaceBillingCategory.PLAN,
                        "Team extra",
                        500.0,
                        "team",
                    ),
                    WorkspaceCreditBreakdownItem(WorkspaceBillingCategory.FREE, "Free", 0.0, null),
                    WorkspaceCreditBreakdownItem(
                        WorkspaceBillingCategory.PAYASYOUGO,
                        "Top up",
                        400.0,
                        null,
                    ),
                ),
            )
        assertEquals(3, merged.size)
        assertEquals(WorkspaceBillingCategory.PLAN to "team", merged[0].category to merged[0].tier)
        assertEquals(2500.0, merged[0].credits, 0.001)
        assertEquals(WorkspaceBillingCategory.PLAN to "pro", merged[1].category to merged[1].tier)
        assertEquals(350.0, merged[1].credits, 0.001)
        assertEquals(WorkspaceBillingCategory.PAYASYOUGO, merged[2].category)
        assertEquals(400.0, merged[2].credits, 0.001)
    }

    @Test
    fun mergeMemberCreditBalancesIncludesZeroBalanceMembersAndDeduplicatesEmail() {
        val members =
            listOf(
                WorkspaceMemberProfile("u1", "alex@okou.ai", "Alex", "Chen"),
                WorkspaceMemberProfile("u2", "sam@okou.ai", null, null),
            )
        val credits =
            listOf(
                UsagePackMemberCredits(
                    memberId = "u1",
                    totalCredits = 860,
                    purchasedCredits = 800,
                    bonusCredits = 60,
                ),
            )
        val merged = mergeMemberCreditBalances(members, credits)
        assertEquals(2, merged.size)
        assertEquals("Alex Chen", merged[0].displayName)
        assertEquals("alex@okou.ai", merged[0].secondaryEmail)
        assertEquals(860L, merged[0].totalCredits)
        assertEquals("sam@okou.ai", merged[1].displayName)
        assertNull(merged[1].secondaryEmail)
        assertEquals(0L, merged[1].totalCredits)
        assertEquals("A", memberMonogramInitial(merged[0].displayName, "alex@okou.ai"))
        assertEquals("S", memberMonogramInitial(merged[1].displayName, "sam@okou.ai"))
    }

    @Test
    fun buildCreditUsageDisplaySegmentsMovesDataSearchFromOtherToConnectorOnce() {
        val breakdown =
            listOf(
                CreditUsageKindBreakdown(
                    kind = CreditUsageKind.MODEL,
                    credits = 50.0,
                    providers =
                        listOf(
                            CreditUsageProviderBreakdown(
                                provider = "auto",
                                displayName = null,
                                credits = 30.0,
                                usageKinds = listOf(CreditUsageKindCount("model", 30.0)),
                            ),
                            CreditUsageProviderBreakdown(
                                provider = "claude-sonnet-4",
                                displayName = "Claude Sonnet 4",
                                credits = 20.0,
                                usageKinds = listOf(CreditUsageKindCount("model", 20.0)),
                            ),
                        ),
                ),
                CreditUsageKindBreakdown(
                    kind = CreditUsageKind.OTHER,
                    credits = 25.0,
                    providers =
                        listOf(
                            CreditUsageProviderBreakdown(
                                provider = "exa",
                                credits = 15.0,
                                usageKinds = listOf(CreditUsageKindCount("web-search", 15.0)),
                            ),
                            CreditUsageProviderBreakdown(
                                provider = "custom-tool",
                                credits = 10.0,
                                usageKinds = listOf(CreditUsageKindCount("other", 10.0)),
                            ),
                        ),
                ),
            )

        val segments = buildCreditUsageDisplaySegments(breakdown)
        assertEquals(
            listOf(CreditUsageKind.MODEL, CreditUsageKind.OTHER, CreditUsageKind.CONNECTOR),
            segments.map { it.kind },
        )
        assertEquals(50.0, segments[0].credits, 0.001)
        assertEquals(
            CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.AppName),
            segments[0].rows[0].label,
        )
        assertEquals(CreditUsageDisplayLabel.Name("Claude Sonnet 4"), segments[0].rows[1].label)

        assertEquals(10.0, segments[1].credits, 0.001)
        assertEquals(CreditUsageDisplayLabel.Name("Custom Tool"), segments[1].rows.single().label)

        assertEquals(15.0, segments[2].credits, 0.001)
        assertEquals(
            CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.DataSearch),
            segments[2].rows.single().label,
        )
    }

    @Test
    fun imageAndVideoUsageAliasesResolveCatalogLabels() {
        val rows =
            buildCreditUsageDisplayRows(
                listOf(
                    CreditUsageDisplayEntry(
                        kind = "image",
                        provider = "nano-banana-3",
                        credits = 10.0,
                    ),
                    CreditUsageDisplayEntry(
                        kind = "image",
                        provider = "seedream-5.5",
                        credits = 20.0,
                    ),
                    CreditUsageDisplayEntry(
                        kind = "image",
                        provider = "flux-3.1-image",
                        credits = 30.0,
                    ),
                    CreditUsageDisplayEntry(
                        kind = "video",
                        provider = "dreamina-seedance-2-5-260628",
                        credits = 40.0,
                    ),
                ),
            )
        assertEquals(
            listOf("Nano Banana 3", "Seedream 5.5", "FLUX 3.1 Image", "Seedance 2.5"),
            rows.map { (it.label as CreditUsageDisplayLabel.Name).value },
        )
    }
}
