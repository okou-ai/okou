package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.api.httpError
import ai.okou.android.settings.CreditUsageKind as Kind
import ai.okou.android.withTouchMode
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Test

internal class CreditUsageBreakdownTest : SettingsLayoutFixture() {

    private inner class BreakdownPage(
        scope: CoroutineScope,
        showTeamTab: Boolean,
        initialMembers: List<WorkspaceMemberProfile>,
        initialRecords: List<CreditUsageRecordRow>,
        initialTeam: List<TeamMemberUsageItem>,
    ) : CreditUsageService {
        val openedChats = mutableListOf<String>()
        val showTeam = mutableStateOf(showTeamTab)
        val timezone = mutableStateOf("UTC")
        val orgMembers = mutableStateOf(initialMembers)
        var adminRevocations = 0
        val period = ModelUsagePeriod("2026-12-01T00:00:00Z", "2026-12-31T23:59:59Z")
        var recordPage = pageOf(initialRecords)
        var teamSnapshot = TeamUsageSnapshot(period = period, members = initialTeam)
        var beforeRecord: suspend () -> Unit = {}
        var beforeMembers: suspend () -> Unit = {}

        val model =
            CreditUsageSettings(
                scope = scope,
                service = this,
                authorized = { true },
                onSessionFailure = { throw it },
                onAdminAccessRevoked = {
                    adminRevocations++
                    showTeam.value = false
                },
                clock = TestTimeSource(),
            )

        fun refresh(update: BreakdownPage.() -> Unit) = compose.runOnIdle {
            update()
            model.refreshIfVisible()
        }

        override suspend fun usageRecord(
            range: ModelUsageRange,
            timezone: String,
            page: Int,
            pageSize: Int,
        ): CreditUsageRecordPage {
            beforeRecord()
            return recordPage
        }

        override suspend fun usageMembers(
            range: ModelUsageRange,
            timezone: String,
        ): TeamUsageSnapshot {
            beforeMembers()
            return teamSnapshot
        }
    }

    private fun withBreakdownPage(
        showTeamTab: Boolean = false,
        initialMembers: List<WorkspaceMemberProfile> = emptyList(),
        initialRecords: List<CreditUsageRecordRow> = emptyList(),
        initialTeam: List<TeamMemberUsageItem> = emptyList(),
        check: (BreakdownPage) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val page =
                BreakdownPage(scope, showTeamTab, initialMembers, initialRecords, initialTeam)
            compose.setContent {
                OkouTheme {
                    CreditUsagePage(
                        workspaceName = "Acme",
                        model = page.model,
                        timezone = page.timezone.value,
                        showTeamTab = page.showTeam.value,
                        orgMembers = page.orgMembers.value,
                        onOpenChat = { page.openedChats += it },
                    )
                }
            }
            check(page)
        } finally {
            scope.cancel()
        }
    }

    private fun openBreakdown(label: String, expected: String = label) {
        text(label).performScrollTo().performClick()
        sheetNode(expected).assertIsDisplayed()
    }

    @Test
    fun accessLossEmptyPeriodAndScopeChangesClearOpenBreakdownSheet() {
        val rowA = threadRow("thread-a", "Quarterly forecast", modelBreakdown(10.0))
        val alexProfile = WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen")
        val alex = memberUsage(alexProfile, modelBreakdown(10.0))

        withBreakdownPage(
            showTeamTab = true,
            initialMembers = listOf(alexProfile),
            initialRecords = listOf(rowA),
            initialTeam = listOf(alex),
        ) { harness ->
            // Range change clears selection even when the new range returns the same thread ID.
            openBreakdown("Quarterly forecast", "Open chat")
            compose.runOnIdle { harness.model.selectRange(ModelUsageRange.Yesterday) }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Yesterday").assertIsDisplayed()

            // Timezone change clears selection even when the new timezone returns the same thread.
            openBreakdown("Quarterly forecast", "Open chat")
            compose.runOnIdle { harness.timezone.value = "Asia/Shanghai" }
            compose.onNode(isDialog()).assertDoesNotExist()

            // Tab change clears selection even when switching back has cached rows.
            openBreakdown("Quarterly forecast", "Open chat")
            compose.runOnIdle { harness.model.selectTab(CreditUsageTab.Team) }
            compose.onNode(isDialog()).assertDoesNotExist()

            // Team billing-period loss clears selection without reopening when a period returns.
            openBreakdown("Alex Chen")
            harness.refresh {
                teamSnapshot = TeamUsageSnapshot(period = null, members = listOf(alex))
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("No active billing period.").assertIsDisplayed()
            harness.refresh {
                teamSnapshot =
                    TeamUsageSnapshot(
                        period = period,
                        members = listOf(alex),
                    )
            }
            text("Alex Chen").performScrollTo().assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()

            // Team HTTP 403 revokes admin access, switches back to Mine, and closes the sheet.
            openBreakdown("Alex Chen")
            harness.refresh {
                beforeMembers = { throw httpError(403) }
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Team usage").assertDoesNotExist()
            assertEquals(1, harness.adminRevocations)
        }
    }

    @Test
    fun refreshKeepsTheOffsetAfterAnInsertionBeyondTheNearbyKeys() {
        val threads = List(320) { threadRow("id-$it", "Thread $it", modelBreakdown(1.0)) }
        withBreakdownPage(initialRecords = threads) { page ->
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToKey("thread:id-40")
            val row = text("Thread 40")
            val before = row.getUnclippedBoundsInRoot().top
            page.refresh {
                val added = List(180) { threadRow("new-$it", "New $it", modelBreakdown(2.0)) }
                recordPage = pageOf(added + threads)
            }
            assertEquals(before, row.getUnclippedBoundsInRoot().top)
            text("New 0").assertDoesNotExist()
            list.performScrollToKey("thread:new-0")
            text("New 0").assertIsDisplayed()
        }
    }

    @Test
    fun dismissingBreakdownRevealsAndFocusesAMemberMovedOffscreen() =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            val members =
                List(300) {
                    TeamMemberUsageItem(
                        "member-$it",
                        "member$it@example.com",
                        1.0,
                        listOf(modelBreakdown(1.0)),
                    )
                }
            withBreakdownPage(showTeamTab = true, initialTeam = members) { page ->
                text("Team usage").performClick()
                text(members.last().email).assertDoesNotExist()
                val row = text(members.first().email)
                row.performSemanticsAction(SemanticsActions.RequestFocus)
                row.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                sheetNode(members.first().email).assertIsDisplayed()
                val reordered = members.drop(1) + members.first()
                page.refresh { teamSnapshot = TeamUsageSnapshot(period, reordered) }
                sheetNode("Close").performClick()
                compose.onNode(isDialog()).assertDoesNotExist()
                row.assertIsDisplayed().assertIsFocused()
                text(members.last().email).assertIsDisplayed()
                text(reordered.first().email).assertDoesNotExist()
            }
        }

    private fun sheetNode(label: String) =
        compose.onNode(hasText(label) and hasAnyAncestor(isDialog()))

    private fun pageOf(rows: List<CreditUsageRecordRow>) =
        CreditUsageRecordPage(
            period = ModelUsagePeriod("2026-12-13T00:00:00Z", "2026-12-13T23:59:59Z"),
            rows = rows,
            totalCredits = rows.sumOf { it.credits },
            pagination = CreditUsagePagination(page = 1, pageSize = 20, total = rows.size),
            hasMore = false,
        )

    private fun threadRow(
        threadId: String?,
        title: String?,
        vararg breakdown: CreditUsageKindBreakdown,
    ) =
        CreditUsageRecordRow(
            threadId = threadId,
            title = title,
            credits = breakdown.sumOf { it.credits },
            tokens = 1_000.0,
            breakdown = breakdown.toList(),
            lastActivityAt = "2026-12-13T10:00:00Z",
        )

    private fun memberUsage(
        profile: WorkspaceMemberProfile,
        vararg breakdown: CreditUsageKindBreakdown,
    ) =
        TeamMemberUsageItem(
            profile.userId,
            profile.email,
            breakdown.sumOf { it.credits },
            breakdown.toList(),
        )

    private fun modelBreakdown(credits: Double) =
        breakdown(Kind.MODEL, "model", "claude-sonnet-4", credits, "Claude Sonnet 4")

    private fun breakdown(
        kind: Kind,
        usage: String,
        provider: String,
        credits: Double,
        displayName: String? = null,
    ): CreditUsageKindBreakdown {
        val counts = listOf(CreditUsageKindCount(usage, credits))
        val detail =
            CreditUsageProviderBreakdown(
                provider = provider,
                displayName = displayName,
                credits = credits,
                usageKinds = counts,
            )
        return CreditUsageKindBreakdown(kind, credits, listOf(detail))
    }
}
