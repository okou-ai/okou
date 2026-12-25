package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.SettingsPage
import ai.okou.android.api.httpError
import ai.okou.android.settings.CreditUsageKind as Kind
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

internal class CreditUsageBreakdownTest : SettingsLayoutFixture() {

    private class BreakdownFixtureService : CreditUsageService {
        var recordPage: CreditUsageRecordPage =
            CreditUsageRecordPage(
                period = null,
                rows = emptyList(),
                totalCredits = 0.0,
                pagination = CreditUsagePagination(page = 1, pageSize = 20, total = 0),
                hasMore = false,
            )
        var teamSnapshot: TeamUsageSnapshot =
            TeamUsageSnapshot(
                period = ModelUsagePeriod("2026-12-01T00:00:00Z", "2026-12-31T23:59:59Z"),
                members = emptyList(),
            )
        var beforeRecord: suspend (ModelUsageRange, String) -> Unit = { _, _ -> }
        var beforeMembers: suspend (ModelUsageRange, String) -> Unit = { _, _ -> }

        override suspend fun usageRecord(
            range: ModelUsageRange,
            timezone: String,
            page: Int,
            pageSize: Int,
        ): CreditUsageRecordPage {
            beforeRecord(range, timezone)
            return recordPage
        }

        override suspend fun usageMembers(
            range: ModelUsageRange,
            timezone: String,
        ): TeamUsageSnapshot {
            beforeMembers(range, timezone)
            return teamSnapshot
        }
    }

    private fun withBreakdownPage(
        showTeamTab: Boolean = false,
        initialMembers: List<WorkspaceMemberProfile> = emptyList(),
        initialRecords: List<CreditUsageRecordRow> = emptyList(),
        initialTeam: List<TeamMemberUsageItem> = emptyList(),
        check: (BreakdownHarness) -> Unit,
    ) {
        val service =
            BreakdownFixtureService().apply {
                recordPage = pageOf(initialRecords)
                teamSnapshot =
                    TeamUsageSnapshot(
                        period = ModelUsagePeriod("2026-12-01T00:00:00Z", "2026-12-31T23:59:59Z"),
                        members = initialTeam,
                    )
            }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val openedChats = mutableListOf<String>()
        val showTeam = mutableStateOf(showTeamTab)
        val timezone = mutableStateOf("UTC")
        val orgMembers = mutableStateOf(initialMembers)
        var adminRevocations = 0
        val model =
            CreditUsageSettings(
                scope = scope,
                service = service,
                authorized = { true },
                onSessionFailure = { throw it },
                onAdminAccessRevoked = {
                    adminRevocations++
                    showTeam.value = false
                },
                clock = TestTimeSource(),
            )
        try {
            compose.setContent {
                OkouTheme {
                    val scroll = rememberScrollState()
                    SettingsPage(scroll) {
                        CreditUsagePage(
                            workspaceName = "Acme",
                            model = model,
                            timezone = timezone.value,
                            showTeamTab = showTeam.value,
                            orgMembers = orgMembers.value,
                            scroll = scroll,
                            onOpenChat = { openedChats += it },
                        )
                    }
                }
            }
            check(
                BreakdownHarness(
                    service = service,
                    model = model,
                    openedChats = openedChats,
                    setOrgMembers = { orgMembers.value = it },
                    setTimezone = { timezone.value = it },
                    adminRevocations = { adminRevocations },
                ),
            )
        } finally {
            scope.cancel()
        }
    }

    private class BreakdownHarness(
        val service: BreakdownFixtureService,
        val model: CreditUsageSettings,
        val openedChats: List<String>,
        val setOrgMembers: (List<WorkspaceMemberProfile>) -> Unit,
        val setTimezone: (String) -> Unit,
        val adminRevocations: () -> Int,
    )

    @Test
    fun personalThreadBreakdownUpdatesAcrossRefreshesAndClearsWhenRemoved() {
        val rowA =
            threadRow(
                threadId = "thread-a",
                title = "Quarterly forecast",
                credits = 10.0,
                breakdown = listOf(modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 10.0)),
            )
        val rowC =
            threadRow(
                threadId = "thread-c",
                title = "Launch notes",
                credits = 5.0,
                breakdown = listOf(imageBreakdown("gpt-image-2", 5.0)),
            )
        val rowAUpdated =
            threadRow(
                threadId = "thread-a",
                title = "Quarterly forecast v2",
                credits = 25.0,
                breakdown =
                    listOf(
                        modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 15.0),
                        searchBreakdown(10.0),
                    ),
            )
        val rowB =
            threadRow(
                threadId = "thread-b",
                title = "Budget review",
                credits = 25.0,
                breakdown = listOf(modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 25.0)),
            )
        val rowARestored =
            threadRow(
                threadId = "thread-a",
                title = "Quarterly forecast v3",
                credits = 30.0,
                breakdown = listOf(modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 30.0)),
            )

        withBreakdownPage(initialRecords = listOf(rowA, rowC)) { harness ->
            text("Quarterly forecast").performScrollTo().performClick()
            sheetNode("Quarterly forecast").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "10")
            sheetNode("Models").assertTextEquals("Models", "10")
            sheetNode("Claude Sonnet 4").assertTextEquals("Claude Sonnet 4", "10")
            sheetNode("Open chat").assertIsDisplayed()

            // In-flight loading preserves the last confirmed breakdown in the open sheet.
            val release = CompletableDeferred<Unit>()
            compose.runOnIdle {
                harness.service.recordPage = pageOf(listOf(rowAUpdated, rowC))
                harness.service.beforeRecord = { _, _ -> release.await() }
                harness.model.refreshIfVisible()
            }
            sheetNode("Quarterly forecast").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "10")
            sheetNode("Open chat").assertIsDisplayed()

            // Completing the same-key refresh updates the open sheet and row from the new snapshot.
            compose.runOnIdle {
                harness.service.beforeRecord = { _, _ -> }
                release.complete(Unit)
            }
            sheetNode("Quarterly forecast v2").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "25")
            sheetNode("Models").assertTextEquals("Models", "15")
            sheetNode("Connectors").assertTextEquals("Connectors", "10")
            sheetNode("Data Search").assertTextEquals("Data Search", "10")
            sheetNode("Open chat").assertIsDisplayed()

            // Transient failure preserves the last confirmed breakdown and chat action.
            compose.runOnIdle {
                harness.service.beforeRecord = { _, _ -> throw httpError(503, retryAfter = 0) }
                harness.model.refreshIfVisible()
            }
            compose.runOnIdle { assertNotNull(harness.model.state.value.activeRefreshFailure) }
            sheetNode("Quarterly forecast v2").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "25")
            sheetNode("Open chat").performClick()
            assertEquals(listOf("thread-a"), harness.openedChats)
            compose.onNode(isDialog()).assertDoesNotExist()

            // Nonempty replacement removing thread-a closes the sheet and clears Open chat.
            text("Quarterly forecast v2").performScrollTo().performClick()
            sheetNode("Open chat").assertIsDisplayed()
            compose.runOnIdle {
                harness.service.beforeRecord = { _, _ -> }
                harness.service.recordPage = pageOf(listOf(rowB))
                harness.model.refreshIfVisible()
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Open chat").assertDoesNotExist()
            text("Budget review").performScrollTo().assertIsDisplayed()

            // A later refresh restoring thread-a must not reopen the dismissed sheet.
            compose.runOnIdle {
                harness.service.recordPage = pageOf(listOf(rowARestored, rowB))
                harness.model.refreshIfVisible()
            }
            text("Quarterly forecast v3").performScrollTo().assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Open chat").assertDoesNotExist()
        }
    }

    @Test
    fun personalUnavailableThreadAggregateUpdatesAndClearsWithoutCollidingWithThreadId() {
        val unavailableV1 =
            threadRow(
                threadId = null,
                title = "Unavailable thread",
                credits = 10.0,
                breakdown = listOf(imageBreakdown("gpt-image-2", 10.0)),
            )
        val literalThread =
            threadRow(
                threadId = "unavailable",
                title = "Named thread",
                credits = 4.0,
                breakdown = listOf(modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 4.0)),
            )
        val unavailableV2 =
            threadRow(
                threadId = null,
                title = "Unavailable thread",
                credits = 25.0,
                breakdown = listOf(imageBreakdown("gpt-image-2", 25.0)),
            )
        val unavailableV3 =
            threadRow(
                threadId = null,
                title = "Unavailable thread",
                credits = 30.0,
                breakdown = listOf(imageBreakdown("gpt-image-2", 30.0)),
            )

        withBreakdownPage(initialRecords = listOf(unavailableV1, literalThread)) { harness ->
            text("Unavailable thread").performScrollTo().performClick()
            sheetNode("Unavailable thread").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "10")
            sheetNode("Images").assertTextEquals("Images", "10")
            sheetNode("GPT Image 2").assertTextEquals("GPT Image 2", "10")
            text("Open chat").assertDoesNotExist()

            // Updating the aggregate refreshes the open sheet without exposing Open chat.
            compose.runOnIdle {
                harness.service.recordPage = pageOf(listOf(unavailableV2, literalThread))
                harness.model.refreshIfVisible()
            }
            sheetNode("Unavailable thread").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "25")
            sheetNode("Images").assertTextEquals("Images", "25")
            text("Open chat").assertDoesNotExist()

            // Removing the aggregate while keeping threadId = "unavailable" closes the sheet.
            compose.runOnIdle {
                harness.service.recordPage = pageOf(listOf(literalThread.copy(credits = 25.0)))
                harness.model.refreshIfVisible()
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Named thread").performScrollTo().assertIsDisplayed()

            // Restoring the aggregate on a later refresh must not reopen the dismissed sheet.
            compose.runOnIdle {
                harness.service.recordPage = pageOf(listOf(unavailableV3, literalThread))
                harness.model.refreshIfVisible()
            }
            text("Unavailable thread").performScrollTo().assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()
        }
    }

    @Test
    fun teamMemberBreakdownUpdatesWithUsageAndDirectoryAndClearsWhenRemoved() {
        val alexProfile = WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen")
        val alexRenamed = WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alexandra", "Chen")
        val samProfile = WorkspaceMemberProfile("user-2", "sam@okou.ai", "Sam", "Lee")
        val alexV1 =
            TeamMemberUsageItem(
                userId = "user-1",
                email = "alex@okou.ai",
                creditsCharged = 10.0,
                breakdown = listOf(modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 10.0)),
            )
        val alexV2 =
            TeamMemberUsageItem(
                userId = "user-1",
                email = "alex@okou.ai",
                creditsCharged = 25.0,
                breakdown =
                    listOf(
                        modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 15.0),
                        searchBreakdown(10.0),
                    ),
            )
        val samOnly =
            TeamMemberUsageItem(
                userId = "user-2",
                email = "sam@okou.ai",
                creditsCharged = 25.0,
                breakdown = listOf(imageBreakdown("gpt-image-2", 25.0)),
            )
        val alexV3 = alexV2.copy(creditsCharged = 30.0)

        withBreakdownPage(
            showTeamTab = true,
            initialMembers = listOf(alexProfile, samProfile),
            initialTeam = listOf(alexV1),
        ) { harness ->
            text("Team usage").performClick()
            text("Alex Chen").performScrollTo().performClick()
            sheetNode("Alex Chen").assertIsDisplayed()
            sheetNode("alex@okou.ai").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "10")
            sheetNode("Models").assertTextEquals("Models", "10")
            text("Open chat").assertDoesNotExist()

            // In-flight loading preserves the last confirmed Team breakdown.
            val release = CompletableDeferred<Unit>()
            compose.runOnIdle {
                harness.service.teamSnapshot =
                    harness.service.teamSnapshot.copy(members = listOf(alexV2))
                harness.service.beforeMembers = { _, _ -> release.await() }
                harness.model.refreshIfVisible()
            }
            sheetNode("Alex Chen").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "10")

            // Usage refresh and member directory update both reflect in the open Team sheet.
            compose.runOnIdle {
                harness.service.beforeMembers = { _, _ -> }
                harness.setOrgMembers(listOf(alexRenamed, samProfile))
                release.complete(Unit)
            }
            sheetNode("Alexandra Chen").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "25")
            sheetNode("Models").assertTextEquals("Models", "15")
            sheetNode("Connectors").assertTextEquals("Connectors", "10")
            sheetNode("Data Search").assertTextEquals("Data Search", "10")

            // Transient failure keeps the last confirmed Team breakdown open.
            compose.runOnIdle {
                harness.service.beforeMembers = { _, _ -> throw httpError(503, retryAfter = 0) }
                harness.model.refreshIfVisible()
            }
            compose.runOnIdle { assertNotNull(harness.model.state.value.activeRefreshFailure) }
            sheetNode("Alexandra Chen").assertIsDisplayed()
            sheetNode("Total credits").assertTextEquals("Total credits", "25")

            // Nonempty replacement removing user-1 closes the Team sheet.
            compose.runOnIdle {
                harness.service.beforeMembers = { _, _ -> }
                harness.service.teamSnapshot =
                    harness.service.teamSnapshot.copy(members = listOf(samOnly))
                harness.model.refreshIfVisible()
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Sam Lee").performScrollTo().assertIsDisplayed()

            // A later refresh restoring user-1 must not reopen the dismissed Team sheet.
            compose.runOnIdle {
                harness.service.teamSnapshot =
                    harness.service.teamSnapshot.copy(members = listOf(alexV3, samOnly))
                harness.model.refreshIfVisible()
            }
            text("Alexandra Chen").performScrollTo().assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()
        }
    }

    @Test
    fun accessLossEmptyPeriodAndScopeChangesClearOpenBreakdownSheet() {
        val rowA =
            threadRow(
                threadId = "thread-a",
                title = "Quarterly forecast",
                credits = 10.0,
                breakdown = listOf(modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 10.0)),
            )
        val alexProfile = WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen")
        val alex =
            TeamMemberUsageItem(
                userId = "user-1",
                email = "alex@okou.ai",
                creditsCharged = 10.0,
                breakdown = listOf(modelBreakdown("claude-sonnet-4", "Claude Sonnet 4", 10.0)),
            )

        withBreakdownPage(
            showTeamTab = true,
            initialMembers = listOf(alexProfile),
            initialRecords = listOf(rowA),
            initialTeam = listOf(alex),
        ) { harness ->
            // Range change clears selection even when the new range returns the same thread ID.
            text("Quarterly forecast").performScrollTo().performClick()
            sheetNode("Open chat").assertIsDisplayed()
            compose.runOnIdle { harness.model.selectRange(ModelUsageRange.Yesterday) }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Yesterday").assertIsDisplayed()

            // Timezone change clears selection even when the new timezone returns the same thread.
            text("Quarterly forecast").performScrollTo().performClick()
            sheetNode("Open chat").assertIsDisplayed()
            compose.runOnIdle { harness.setTimezone("Asia/Shanghai") }
            compose.onNode(isDialog()).assertDoesNotExist()

            // Tab change clears selection even when switching back has cached rows.
            text("Quarterly forecast").performScrollTo().performClick()
            sheetNode("Open chat").assertIsDisplayed()
            compose.runOnIdle { harness.model.selectTab(CreditUsageTab.Team) }
            compose.onNode(isDialog()).assertDoesNotExist()

            // Team billing-period loss clears selection without reopening when a period returns.
            text("Alex Chen").performScrollTo().performClick()
            sheetNode("Alex Chen").assertIsDisplayed()
            compose.runOnIdle {
                harness.service.teamSnapshot =
                    TeamUsageSnapshot(period = null, members = listOf(alex))
                harness.model.refreshIfVisible()
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("No active billing period.").assertIsDisplayed()
            compose.runOnIdle {
                harness.service.teamSnapshot =
                    TeamUsageSnapshot(
                        period = ModelUsagePeriod("2026-12-01T00:00:00Z", "2026-12-31T23:59:59Z"),
                        members = listOf(alex),
                    )
                harness.model.refreshIfVisible()
            }
            text("Alex Chen").performScrollTo().assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()

            // Team HTTP 403 revokes admin access, switches back to Mine, and closes the sheet.
            text("Alex Chen").performScrollTo().performClick()
            sheetNode("Alex Chen").assertIsDisplayed()
            compose.runOnIdle {
                harness.service.beforeMembers = { _, _ -> throw httpError(403) }
                harness.model.refreshIfVisible()
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Team usage").assertDoesNotExist()
            assertEquals(1, harness.adminRevocations())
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
        credits: Double,
        breakdown: List<CreditUsageKindBreakdown>,
    ) =
        CreditUsageRecordRow(
            threadId = threadId,
            title = title,
            credits = credits,
            tokens = 1_000.0,
            breakdown = breakdown,
            lastActivityAt = "2026-12-13T10:00:00Z",
        )

    private fun modelBreakdown(provider: String, displayName: String, credits: Double) =
        CreditUsageKindBreakdown(
            kind = Kind.MODEL,
            credits = credits,
            providers =
                listOf(
                    CreditUsageProviderBreakdown(
                        provider = provider,
                        displayName = displayName,
                        credits = credits,
                        usageKinds = listOf(CreditUsageKindCount("model", credits)),
                    ),
                ),
        )

    private fun imageBreakdown(provider: String, credits: Double) =
        CreditUsageKindBreakdown(
            kind = Kind.IMAGE,
            credits = credits,
            providers =
                listOf(
                    CreditUsageProviderBreakdown(
                        provider = provider,
                        displayName = null,
                        credits = credits,
                        usageKinds = listOf(CreditUsageKindCount("image", credits)),
                    ),
                ),
        )

    private fun searchBreakdown(credits: Double) =
        CreditUsageKindBreakdown(
            kind = Kind.OTHER,
            credits = credits,
            providers =
                listOf(
                    CreditUsageProviderBreakdown(
                        provider = "exa",
                        displayName = null,
                        credits = credits,
                        usageKinds = listOf(CreditUsageKindCount("web-search", credits)),
                    ),
                ),
        )
}
