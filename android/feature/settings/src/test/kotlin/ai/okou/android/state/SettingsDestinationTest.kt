package ai.okou.android.state

import ai.okou.android.state.SettingsDestination.*
import org.junit.Assert.*
import org.junit.Test

internal class SettingsDestinationTest {
    @Test
    fun instructionsDismissesWithoutAddingAnotherOverviewScreen() {
        assertEquals(Overview, Instructions.screen)
        assertTrue(Instructions.isOverlay)
        assertEquals(1, Overview.depth)
        assertEquals(Overview.depth, Instructions.depth)
        assertTrue(Instructions.ancestors(false).isEmpty())
        assertEquals(Overview, Instructions.backDestination(false))
        assertNull(Overview.backDestination(false))
        assertTrue(Instructions.belongsToOverviewOrigin(Instructions))
        assertFalse(Instructions.belongsToOverviewOrigin(Overview))
    }

    @Test
    fun overviewPagesReturnToOverviewUnlessOpenedDirectly() {
        for (page in
            listOf(
                ModelAccounts,
                ModelUsage,
                CreditBalance,
                CreditUsage,
                Account,
                ProactiveServices,
                BuiltInTools,
                DeveloperOptions,
                OpenSourceLicenses,
            )) {
            assertEquals(page, page.screen)
            assertEquals(2, page.depth)
            assertEquals(listOf(Overview), page.ancestors(false))
            assertEquals(Overview, page.backDestination(false))
            assertTrue(page.ancestors(true).isEmpty())
            assertNull(page.backDestination(true))
            assertTrue(page.belongsToOverviewOrigin(page))
        }
    }

    @Test
    fun nestedPagesAlwaysPreviewAndReturnToTheirOwnParent() {
        for ((page, parent) in
            listOf(
                OpenSourceLicenseDetail to OpenSourceLicenses,
                FeatureSwitches to DeveloperOptions,
                MemberCreditBalances to CreditBalance,
            )) {
            assertEquals(3, page.depth)
            assertEquals(listOf(Overview, parent), page.ancestors(false))
            assertEquals(listOf(parent), page.ancestors(true))
            assertEquals(parent, page.backDestination(false))
            assertEquals(parent, page.backDestination(true))
            assertTrue(page.belongsToOverviewOrigin(parent))
            assertFalse(page.belongsToOverviewOrigin(Account))
        }
    }

    @Test
    fun directReturnSurvivesOnlyTheSupportedNestedActions() {
        assertTrue(MemberCreditBalances.preservesDirectReturnFrom(CreditBalance))
        assertTrue(CreditBalance.preservesDirectReturnFrom(MemberCreditBalances))
        assertTrue(MemberCreditBalances.preservesDirectReturn)
        assertFalse(CreditUsage.preservesDirectReturnFrom(CreditBalance))
        assertFalse(CreditBalance.preservesDirectReturn)
        assertTrue(OpenSourceLicenseDetail.preservesDirectReturnFrom(OpenSourceLicenses))
        assertTrue(OpenSourceLicenseDetail.preservesDirectReturn)
        assertFalse(OpenSourceLicenses.preservesDirectReturnFrom(OpenSourceLicenseDetail))
        assertFalse(FeatureSwitches.preservesDirectReturnFrom(DeveloperOptions))
        assertFalse(FeatureSwitches.preservesDirectReturn)
    }
}
