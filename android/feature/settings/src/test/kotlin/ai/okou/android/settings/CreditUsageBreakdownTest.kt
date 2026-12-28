package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.SettingsPage
import ai.okou.android.api.httpError
import ai.okou.android.settings.CreditUsageKind as Kind
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
                    val scroll = rememberScrollState()
                    SettingsPage(scroll) {
                        CreditUsagePage(
                            workspaceName = "Acme",
                            model = page.model,
                            timezone = page.timezone.value,
                            showTeamTab = page.showTeam.value,
                            orgMembers = page.orgMembers.value,
                            scroll = scroll,
                            onOpenChat = { page.openedChats += it },
                        )
                    }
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
    fun personalThreadBreakdownUpdatesAcrossRefreshesAndClearsWhenRemoved() {
        val rowA = threadRow("thread-a", "Quarterly forecast", modelBreakdown(10.0))
        val rowC = threadRow("thread-c", "Launch notes", imageBreakdown(5.0))
        val rowAUpdated =
            threadRow(
                "thread-a",
                "Quarterly forecast v2",
                modelBreakdown(15.0),
                searchBreakdown(10.0),
            )
        val rowB = threadRow("thread-b", "Budget review", modelBreakdown(25.0))
        val rowARestored = threadRow("thread-a", "Quarterly forecast v3", modelBreakdown(30.0))

        withBreakdownPage(initialRecords = listOf(rowA, rowC)) { harness ->
            openBreakdown("Quarterly forecast")
            assertCredits("Total credits" to "10", "Models" to "10", "Claude Sonnet 4" to "10")
            sheetNode("Open chat").assertIsDisplayed()

            // In-flight loading preserves the last confirmed breakdown in the open sheet.
            val release = CompletableDeferred<Unit>()
            harness.refresh {
                recordPage = pageOf(listOf(rowAUpdated, rowC))
                beforeRecord = { release.await() }
            }
            sheetNode("Quarterly forecast").assertIsDisplayed()
            assertCredits("Total credits" to "10")
            sheetNode("Open chat").assertIsDisplayed()

            // Completing the same-key refresh updates the open sheet and row from the new snapshot.
            compose.runOnIdle {
                harness.beforeRecord = {}
                release.complete(Unit)
            }
            sheetNode("Quarterly forecast v2").assertIsDisplayed()
            assertCredits(
                "Total credits" to "25",
                "Models" to "15",
                "Connectors" to "10",
                "Data Search" to "10",
            )
            sheetNode("Open chat").assertIsDisplayed()

            // Transient failure preserves the last confirmed breakdown and chat action.
            harness.refresh {
                beforeRecord = { throw httpError(503, retryAfter = 0) }
            }
            compose.runOnIdle { assertNotNull(harness.model.state.value.activeRefreshFailure) }
            sheetNode("Quarterly forecast v2").assertIsDisplayed()
            assertCredits("Total credits" to "25")
            sheetNode("Open chat").performClick()
            assertEquals(listOf("thread-a"), harness.openedChats)
            compose.onNode(isDialog()).assertDoesNotExist()

            // Nonempty replacement removing thread-a closes the sheet and clears Open chat.
            openBreakdown("Quarterly forecast v2", "Open chat")
            harness.refresh {
                beforeRecord = {}
                recordPage = pageOf(listOf(rowB))
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Open chat").assertDoesNotExist()
            text("Budget review").performScrollTo().assertIsDisplayed()

            // A later refresh restoring thread-a must not reopen the dismissed sheet.
            harness.refresh {
                recordPage = pageOf(listOf(rowARestored, rowB))
            }
            text("Quarterly forecast v3").performScrollTo().assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Open chat").assertDoesNotExist()
        }
    }

    @Test
    fun personalUnavailableThreadAggregateUpdatesAndClearsWithoutCollidingWithThreadId() {
        val unavailableV1 = threadRow(null, "Unavailable thread", imageBreakdown(10.0))
        val literalThread = threadRow("unavailable", "Named thread", modelBreakdown(4.0))
        val unavailableV2 = threadRow(null, "Unavailable thread", imageBreakdown(25.0))
        val unavailableV3 = threadRow(null, "Unavailable thread", imageBreakdown(30.0))

        withBreakdownPage(initialRecords = listOf(unavailableV1, literalThread)) { harness ->
            openBreakdown("Unavailable thread")
            assertCredits("Total credits" to "10", "Images" to "10", "GPT Image 2" to "10")
            text("Open chat").assertDoesNotExist()

            // Updating the aggregate refreshes the open sheet without exposing Open chat.
            harness.refresh {
                recordPage = pageOf(listOf(unavailableV2, literalThread))
            }
            sheetNode("Unavailable thread").assertIsDisplayed()
            assertCredits("Total credits" to "25", "Images" to "25")
            text("Open chat").assertDoesNotExist()

            // Removing the aggregate while keeping threadId = "unavailable" closes the sheet.
            harness.refresh {
                recordPage = pageOf(listOf(literalThread.copy(credits = 25.0)))
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Named thread").performScrollTo().assertIsDisplayed()

            // Restoring the aggregate on a later refresh must not reopen the dismissed sheet.
            harness.refresh {
                recordPage = pageOf(listOf(unavailableV3, literalThread))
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
        val alexV1 = memberUsage(alexProfile, modelBreakdown(10.0))
        val alexV2 = memberUsage(alexProfile, modelBreakdown(15.0), searchBreakdown(10.0))
        val samOnly = memberUsage(samProfile, imageBreakdown(25.0))
        val alexV3 = alexV2.copy(creditsCharged = 30.0)

        withBreakdownPage(
            showTeamTab = true,
            initialMembers = listOf(alexProfile, samProfile),
            initialTeam = listOf(alexV1),
        ) { harness ->
            text("Team usage").performClick()
            openBreakdown("Alex Chen")
            sheetNode("alex@okou.ai").assertIsDisplayed()
            assertCredits("Total credits" to "10", "Models" to "10")
            text("Open chat").assertDoesNotExist()

            // In-flight loading preserves the last confirmed Team breakdown.
            val release = CompletableDeferred<Unit>()
            harness.refresh {
                teamSnapshot = teamSnapshot.copy(members = listOf(alexV2))
                beforeMembers = { release.await() }
            }
            sheetNode("Alex Chen").assertIsDisplayed()
            assertCredits("Total credits" to "10")

            // Usage refresh and member directory update both reflect in the open Team sheet.
            compose.runOnIdle {
                harness.beforeMembers = {}
                harness.orgMembers.value = listOf(alexRenamed, samProfile)
                release.complete(Unit)
            }
            sheetNode("Alexandra Chen").assertIsDisplayed()
            assertCredits(
                "Total credits" to "25",
                "Models" to "15",
                "Connectors" to "10",
                "Data Search" to "10",
            )

            // Transient failure keeps the last confirmed Team breakdown open.
            harness.refresh {
                beforeMembers = { throw httpError(503, retryAfter = 0) }
            }
            compose.runOnIdle { assertNotNull(harness.model.state.value.activeRefreshFailure) }
            sheetNode("Alexandra Chen").assertIsDisplayed()
            assertCredits("Total credits" to "25")

            // Nonempty replacement removing user-1 closes the Team sheet.
            harness.refresh {
                beforeMembers = {}
                teamSnapshot = teamSnapshot.copy(members = listOf(samOnly))
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            text("Sam Lee").performScrollTo().assertIsDisplayed()

            // A later refresh restoring user-1 must not reopen the dismissed Team sheet.
            harness.refresh {
                teamSnapshot = teamSnapshot.copy(members = listOf(alexV3, samOnly))
            }
            text("Alexandra Chen").performScrollTo().assertIsDisplayed()
            compose.onNode(isDialog()).assertDoesNotExist()
        }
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
    fun refreshUpdatingSelectedThreadRefreshesOpenSheetWithoutRebuildingUnchangedSiblings() {
        class CountedRow(
            val row: CreditUsageRecordRow,
            val breakdown: CountingUsageList<CreditUsageKindBreakdown>,
            val providers: CountingUsageList<CreditUsageProviderBreakdown>,
        )

        fun countedRow(
            threadId: String,
            title: String,
            kind: Kind,
            usage: String,
            provider: String,
            credits: Double,
            displayName: String? = null,
            extra: CreditUsageKindBreakdown? = null,
        ): CountedRow {
            val providers =
                CountingUsageList(
                    listOf(
                        CreditUsageProviderBreakdown(
                            provider = provider,
                            displayName = displayName,
                            credits = credits,
                            usageKinds = listOf(CreditUsageKindCount(usage, credits)),
                        ),
                    ),
                )
            val items = listOfNotNull(CreditUsageKindBreakdown(kind, credits, providers), extra)
            val countedBreakdown = CountingUsageList(items)
            val row =
                CreditUsageRecordRow(
                    threadId = threadId,
                    title = title,
                    credits = items.sumOf { it.credits },
                    tokens = 1_000.0,
                    breakdown = countedBreakdown,
                    lastActivityAt = "2026-12-13T10:00:00Z",
                )
            return CountedRow(row, countedBreakdown, providers)
        }

        val rowA =
            countedRow(
                "thread-a",
                "Quarterly forecast",
                Kind.MODEL,
                "model",
                "claude-sonnet-4",
                10.0,
                displayName = "Claude Sonnet 4",
            )
        val rowC = countedRow("thread-c", "Launch notes", Kind.IMAGE, "image", "gpt-image-2", 5.0)
        val rowAUpdated =
            countedRow(
                "thread-a",
                "Quarterly forecast v2",
                Kind.MODEL,
                "model",
                "claude-sonnet-4",
                15.0,
                displayName = "Claude Sonnet 4",
                extra = searchBreakdown(10.0),
            )
        val rowCRefreshed =
            countedRow("thread-c", "Launch notes", Kind.IMAGE, "image", "gpt-image-2", 5.0)

        withBreakdownPage(initialRecords = listOf(rowA.row, rowC.row)) { harness ->
            compose.runOnIdle {
                assertEquals(1, rowA.breakdown.iterations)
                assertEquals(1, rowC.breakdown.iterations)
                assertEquals(0, rowA.providers.iterations)
                assertEquals(0, rowC.providers.iterations)
            }

            openBreakdown("Quarterly forecast")
            assertCredits("Total credits" to "10", "Models" to "10", "Claude Sonnet 4" to "10")
            compose.runOnIdle {
                assertEquals(1, rowA.providers.iterations)
                assertEquals(0, rowC.providers.iterations)
            }

            harness.refresh { recordPage = pageOf(listOf(rowAUpdated.row, rowCRefreshed.row)) }
            sheetNode("Quarterly forecast v2").assertIsDisplayed()
            assertCredits(
                "Total credits" to "25",
                "Models" to "15",
                "Connectors" to "10",
                "Data Search" to "10",
            )
            compose.runOnIdle {
                assertEquals(1, rowAUpdated.providers.iterations)
                assertEquals(0, rowCRefreshed.breakdown.iterations)
                assertEquals(0, rowCRefreshed.providers.iterations)
                assertEquals(1, rowC.breakdown.iterations)
                assertEquals(0, rowC.providers.iterations)
            }
        }
    }

    private fun assertCredits(vararg rows: Pair<String, String>) {
        for ((label, amount) in rows) sheetNode(label).assertTextEquals(label, amount)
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

    private fun imageBreakdown(credits: Double) =
        breakdown(Kind.IMAGE, "image", "gpt-image-2", credits)

    private fun searchBreakdown(credits: Double) =
        breakdown(Kind.OTHER, "web-search", "exa", credits)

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
