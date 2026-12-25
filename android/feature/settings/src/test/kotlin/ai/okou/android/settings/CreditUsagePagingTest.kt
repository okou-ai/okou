package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.httpError
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.test.*
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Test

internal class CreditUsagePagingTest : SettingsLayoutFixture() {
    private fun withUsagePage(
        configure: UsageRecords.() -> Unit = {},
        check: (UsageRecords, CreditUsageSettings) -> Unit,
    ) {
        val records = UsageRecords().apply(configure)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val model = records.reader(scope)
        try {
            compose.setContent {
                OkouTheme {
                    val scroll = rememberScrollState()
                    SettingsPage(scroll) {
                        CreditUsagePage(
                            workspaceName = "Acme",
                            model = model,
                            timezone = "UTC",
                            showTeamTab = false,
                            orgMembers = emptyList(),
                            scroll = scroll,
                            onOpenChat = {},
                        )
                    }
                }
            }

            check(records, model)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshKeepsTheVisibleThreadInPlaceAndOnlyScrollingToTheTailLoadsPageFour() =
        withUsagePage { records, model ->
            compose.runOnIdle { assertEquals(listOf(1), records.requests) }
            text("Thread 20").performScrollTo()
            compose.runOnIdle { assertEquals(listOf(1, 2), records.requests) }
            text("Thread 40").performScrollTo()
            val reading = text("Thread 35").performScrollTo().assertIsDisplayed()
            val top = reading.getUnclippedBoundsInRoot().top
            compose.runOnIdle {
                assertEquals(listOf(1, 2, 3), records.requests)
                records.requests.clear()
                model.refreshIfVisible()
            }
            assertEquals(top, reading.assertIsDisplayed().getUnclippedBoundsInRoot().top)

            val release = CompletableDeferred<Unit>()
            compose.runOnIdle {
                assertEquals(listOf(1, 2, 3), records.requests)
                records.requests.clear()
                records.threads = (0..65).toList()
                records.beforeResponse = { if (it == 2) release.await() }
                model.refreshIfVisible()
            }
            assertEquals(top, reading.assertIsDisplayed().getUnclippedBoundsInRoot().top)
            compose.runOnIdle {
                assertEquals(listOf(1, 2), records.requests)
                release.complete(Unit)
            }
            text("Thread 0").assertExists()
            assertEquals(top, reading.assertIsDisplayed().getUnclippedBoundsInRoot().top)
            compose.runOnIdle { assertEquals(listOf(1, 2, 3), records.requests) }

            text("Thread 59").performScrollTo()
            text("Thread 65").performScrollTo().assertIsDisplayed()
            compose.runOnIdle { assertEquals(listOf(1, 2, 3, 4), records.requests) }
        }

    @Test
    fun losingAccessDuringRefreshClosesTheOpenThreadBreakdown() = withUsagePage { records, model ->
        text("Thread 20").performScrollTo().performClick()
        text("Open chat").assertIsDisplayed()
        compose.runOnIdle {
            records.requests.clear()
            records.beforeResponse = { if (it == 2) throw httpError(403) }
            model.refreshIfVisible()
        }
        text("Open chat").assertDoesNotExist()
        text("Thread 20").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(1, 2), records.requests) }
    }

    @Test
    fun pureAppendsScaleBreakdownWorkLinearlyOn65RowScrollAndDeferProviderDetailsUntilOpened() {
        val fixture = countingRowsFixture(rowCount = 65, searchRowNumber = 35)
        withUsagePage(configure = fixture.configure) { records, _ ->
            compose.runOnIdle {
                assertEquals(listOf(1), records.requests)
                assertEquals(20, fixture.breakdowns.sumOf { it.iterations })
                assertEquals(0, fixture.modelProviders.sumOf { it.iterations })
            }
            text("Thread 20").performScrollTo()
            compose.runOnIdle {
                assertEquals(listOf(1, 2), records.requests)
                assertEquals(40, fixture.breakdowns.sumOf { it.iterations })
                assertEquals(0, fixture.modelProviders.sumOf { it.iterations })
            }
            text("Thread 40").performScrollTo()
            compose.runOnIdle {
                assertEquals(listOf(1, 2, 3), records.requests)
                assertEquals(60, fixture.breakdowns.sumOf { it.iterations })
                assertEquals(0, fixture.modelProviders.sumOf { it.iterations })
            }
            text("Thread 60").performScrollTo()
            text("Thread 65").performScrollTo().assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf(1, 2, 3, 4), records.requests)
                assertEquals(List(65) { 1 }, fixture.breakdowns.map { it.iterations })
                assertEquals(0, fixture.modelProviders.sumOf { it.iterations })
            }

            text("Thread 35").performScrollTo().performClick()
            fun sheetNode(label: String) =
                compose.onNode(hasText(label) and hasAnyAncestor(isDialog()))
            sheetNode("GPT-5").assertIsDisplayed()
            sheetNode("Data Search").assertIsDisplayed()
            sheetNode("Open chat").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(1, fixture.modelProviders[34].iterations)
                assertEquals(1, fixture.modelProviders.sumOf { it.iterations })
                assertEquals(2, fixture.breakdowns[34].iterations)
                assertEquals(66, fixture.breakdowns.sumOf { it.iterations })
            }
        }
    }

    @Test
    fun pureAppendsScaleBreakdownWorkLinearlyAcross200Rows() {
        val fixture = countingRowsFixture(rowCount = 200)
        withUsagePage(configure = fixture.configure) { records, model ->
            compose.runOnIdle {
                assertEquals(listOf(1), records.requests)
                assertEquals(20, fixture.breakdowns.sumOf { it.iterations })
                assertEquals(0, fixture.modelProviders.sumOf { it.iterations })
            }
            repeat(9) { step ->
                compose.runOnIdle { model.loadMore() }
                compose.runOnIdle {
                    val loaded = (step + 2) * CreditUsageSettings.DEFAULT_PAGE_SIZE
                    assertEquals(loaded, fixture.breakdowns.sumOf { it.iterations })
                    assertEquals(0, fixture.modelProviders.sumOf { it.iterations })
                }
            }
            compose.runOnIdle {
                assertEquals((1..10).toList(), records.requests)
                assertEquals(List(200) { 1 }, fixture.breakdowns.map { it.iterations })
                assertEquals(0, fixture.modelProviders.sumOf { it.iterations })
            }
        }
    }

    private class CountingRowsFixture(
        val breakdowns: List<CountingUsageList<CreditUsageKindBreakdown>>,
        val modelProviders: List<CountingUsageList<CreditUsageProviderBreakdown>>,
        val configure: UsageRecords.() -> Unit,
    )

    private fun countingRowsFixture(
        rowCount: Int,
        searchRowNumber: Int? = null,
    ): CountingRowsFixture {
        val breakdowns = mutableListOf<CountingUsageList<CreditUsageKindBreakdown>>()
        val modelProviders = mutableListOf<CountingUsageList<CreditUsageProviderBreakdown>>()
        val rows =
            (1..rowCount).map { id ->
                val providers =
                    CountingUsageList(
                        listOf(
                            CreditUsageProviderBreakdown(
                                provider = "gpt-5",
                                displayName = "GPT-5",
                                credits = 5.0,
                                usageKinds =
                                    listOf(
                                        CreditUsageKindCount("model/gpt-5/tokens.input", 3.0),
                                        CreditUsageKindCount("model/gpt-5/tokens.output", 2.0),
                                    ),
                            ),
                        ),
                    )
                modelProviders += providers
                val items = buildList {
                    add(CreditUsageKindBreakdown(CreditUsageKind.MODEL, 5.0, providers))
                    if (id == searchRowNumber) {
                        add(
                            CreditUsageKindBreakdown(
                                kind = CreditUsageKind.OTHER,
                                credits = 1.5,
                                providers =
                                    listOf(
                                        CreditUsageProviderBreakdown(
                                            provider = "exa",
                                            displayName = null,
                                            credits = 1.5,
                                            usageKinds =
                                                listOf(CreditUsageKindCount("web-search", 1.5)),
                                        ),
                                    ),
                            ),
                        )
                    }
                }
                val countedBreakdown = CountingUsageList(items)
                breakdowns += countedBreakdown
                CreditUsageRecordRow(
                    threadId = "thread-$id",
                    title = "Thread $id",
                    credits = items.sumOf { it.credits },
                    tokens = 10.0,
                    breakdown = countedBreakdown,
                    lastActivityAt = "2026-12-13T10:00:00Z",
                )
            }
        val totalCredits = rows.sumOf { it.credits }
        return CountingRowsFixture(
            breakdowns = breakdowns,
            modelProviders = modelProviders,
            configure = {
                respond = { _, _, page, pageSize ->
                    CreditUsageRecordPage(
                        period = null,
                        rows = rows.drop((page - 1) * pageSize).take(pageSize),
                        totalCredits = totalCredits,
                        pagination = CreditUsagePagination(page, pageSize, rows.size),
                    )
                }
            },
        )
    }
}
