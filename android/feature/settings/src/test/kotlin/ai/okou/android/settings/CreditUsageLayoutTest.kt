package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.settings.CreditUsageKind as Kind
import ai.okou.android.settings.CreditUsagePagination as Pagination
import androidx.compose.ui.test.*
import org.junit.Test
import org.robolectric.annotation.*

internal class CreditUsageLayoutTest : SettingsLayoutFixture() {

    @Test
    fun adminTeamTabShowsNoBillingPeriodEmptyState() {
        renderUsage(teamState(TeamUsageSnapshot(null, emptyList())), showTeamTab = true)

        text("My usage").assertIsDisplayed()
        text("Team usage").assertIsDisplayed()
        text("No active billing period.").assertIsDisplayed()
        text("Team usage appears once a billing period starts.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "de-w400dp-h800dp-mdpi")
    fun unavailableThreadUsesLocalizedCopyEvenWhenServerSendsEnglishLiteral() {
        renderUsage(sampleMineState(unavailableTitle = "Unavailable thread"), showTeamTab = false)

        text("Nicht verfügbarer Thread", substring = true).performScrollTo().assertIsDisplayed()
        text("Unavailable thread", substring = true).assertDoesNotExist()
    }

    @Test
    fun clampedMemberTabSelectsMyRange() {
        renderUsage(CreditUsageState(CreditUsageTab.Team, timezone = "UTC"), showTeamTab = false)

        text("Today").assertIsSelected()
        text("Billing period").assertIsNotSelected()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi", fontScale = 2f)
    fun narrowWidthAndLargeTextStackUsageRowsCleanly() {
        renderUsage(sampleMineState(), showTeamTab = true)
        for (label in listOf("Total credits", "Models", "Quarterly forecast")) {
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
            compose.assertNoVisualOverflow(label)
        }
    }

    private fun renderUsage(
        state: CreditUsageState,
        showTeamTab: Boolean,
        onOpenChat: (String) -> Unit = {},
    ) = compose.setContent {
        OkouTheme {
            CreditUsageContent(
                workspaceName = "Acme",
                state = state,
                showTeamTab = showTeamTab,
                orgMembers =
                    listOf(WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen")),
                onSelectTab = {},
                onSelectRange = {},
                onOpenChat = onOpenChat,
            )
        }
    }

    private fun teamState(snapshot: TeamUsageSnapshot) =
        CreditUsageState(CreditUsageTab.Team, timezone = "UTC", teamData = SettingsRead(snapshot))

    private fun breakdown(kind: Kind, provider: CreditUsageProviderBreakdown) =
        CreditUsageKindBreakdown(kind, provider.credits, listOf(provider))

    private fun sonnet(credits: Double) =
        breakdown(Kind.MODEL, usageProvider("claude-sonnet-4", credits, "model", "Claude Sonnet 4"))

    private fun sampleMineState(loadMoreFailed: Boolean = false, unavailableTitle: String? = null) =
        CreditUsageState(
            timezone = "UTC",
            myData = SettingsRead(samplePage(unavailableTitle)),
            loadMoreFailed = loadMoreFailed,
        )

    private fun samplePage(
        unavailableTitle: String? = null,
        total: Int = 25,
    ): CreditUsageRecordPage {
        val search = breakdown(Kind.OTHER, usageProvider("exa", 20.0, "web-search"))
        val image = breakdown(Kind.IMAGE, usageProvider("gpt-image-2", 30.0, "image"))
        val forecast =
            CreditUsageRecordRow(
                "thread-1",
                "Quarterly forecast",
                credits = 120.5,
                tokens = 45_000.0,
                breakdown = listOf(sonnet(100.5), search),
                lastActivityAt = "2026-12-13T10:00:00Z",
            )
        val unavailable =
            CreditUsageRecordRow(
                null,
                unavailableTitle,
                credits = 30.0,
                tokens = 8_000.0,
                breakdown = listOf(image),
                lastActivityAt = "2026-12-13T09:00:00Z",
            )
        return CreditUsageRecordPage(
            ModelUsagePeriod("2026-12-13T00:00:00Z", "2026-12-13T23:59:59Z"),
            listOf(forecast, unavailable),
            totalCredits = 150.5,
            pagination = Pagination(page = 1, pageSize = 20, total = total),
        )
    }
}
