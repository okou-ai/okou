package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.pageGround
import ai.okou.android.runNativeCase
import ai.okou.android.settings.*
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private class Records : CreditUsageService {
        var count = 65
        val period = ModelUsagePeriod("2026-12-01T00:00:00Z", "2026-12-31T23:59:59Z")

        fun breakdown(value: Double) =
            listOf(
                CreditUsageKindBreakdown(
                    CreditUsageKind.MODEL,
                    value,
                    listOf(CreditUsageProviderBreakdown("model", "Forecast", value)),
                ),
            )

        override suspend fun usageRecord(
            range: ModelUsageRange,
            timezone: String,
            page: Int,
            pageSize: Int,
        ): CreditUsageRecordPage {
            val rows =
                (((page - 1) * pageSize + 1)..minOf(count, page * pageSize)).map { id ->
                    val amount = 10.0 + id % 25
                    CreditUsageRecordRow(
                        "id-$id",
                        "Thread $id",
                        amount,
                        100.0,
                        breakdown(amount),
                        "2026-12-13T10:00:00Z",
                    )
                }
            return CreditUsageRecordPage(
                period,
                rows,
                (1..count).sumOf { 10.0 + it % 25 },
                CreditUsagePagination(page, pageSize, count),
            )
        }

        override suspend fun usageMembers(range: ModelUsageRange, timezone: String) =
            TeamUsageSnapshot(
                period,
                (1..count).map {
                    val amount = 10.0 + it % 25
                    TeamMemberUsageItem(
                        "user-$it",
                        "member$it@example.com",
                        amount,
                        breakdown(amount),
                    )
                },
            )
    }

    private suspend fun settle(ready: () -> Boolean) {
        withTimeout(15000) {
            do {
                withFrameNanos {}
            } while (!ready())
            withFrameNanos {}
            withFrameNanos {}
        }
    }

    private fun report(label: String) {
        val info = UsageRowProbe.list.layoutInfo
        val active = UsageRowProbe.active.size
        val measured = UsageRowProbe.measured.size
        Log.i(
            "CreditUsageProbe",
            "$label rows=${info.totalItemsCount - 2} active=$active distinctMeasured=$measured measures=${UsageRowProbe.measures} visible=${info.visibleItemsInfo.count { it.index >= 2 }} first=${UsageRowProbe.list.firstVisibleItemIndex}",
        )
        check(active in 1..24 && measured < 48)
        UsageRowProbe.measured.clear()
        UsageRowProbe.measures = 0
    }

    @Test
    fun capture() =
        runNativeCase("credit-failed.png") {
            val nav = CaptureNavigation(instrumentation)
            val records = Records()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            onCleanup { scope.cancel() }
            val model =
                CreditUsageSettings(scope, records, { true }, { throw it }, { error("Lost admin") })
            val narrow = mutableStateOf(false)
            val scenario = autoClose(ActivityScenario.launch(ComponentActivity::class.java))
            scenario.onActivity { activity ->
                activity.setContent {
                    val scale = if (narrow.value) 2f else 1f
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, scale),
                    ) {
                        OkouTheme(dark = false) {
                            val bounds =
                                if (narrow.value) Modifier.width(320.dp).fillMaxHeight()
                                else Modifier.fillMaxSize()
                            Box(bounds.pageGround(LocalOkouColors.current.groupedBackground)) {
                                CreditUsagePage(
                                    "Acme",
                                    model,
                                    "UTC",
                                    true,
                                    emptyList(),
                                    onOpenChat = {},
                                )
                            }
                        }
                    }
                }
            }
            fun onPage(block: suspend () -> Unit) =
                runBlocking(AndroidUiDispatcher.Main) { block() }
            fun awaitCount(count: Int) = onPage {
                settle { UsageRowProbe.list.layoutInfo.totalItemsCount == count + 2 }
            }
            fun advance(from: Int, to: Int) {
                onPage { UsageRowProbe.list.scrollToItem(from + 1) }
                awaitCount(to)
                onPage { report("append-$to") }
            }
            nav.await(By.textContains("Thread 1"))
            awaitCount(20)
            onPage { report("initial") }
            ScreenCapture.takeScreenshot("personal.png")
            advance(20, 40)
            advance(40, 60)
            advance(60, 65)
            onPage {
                UsageRowProbe.list.scrollToItem(0)
                settle { UsageRowProbe.list.firstVisibleItemIndex == 0 }
                report("back-65")
                model.selectTab(CreditUsageTab.Team)
            }
            nav.await(By.textContains("member1@example.com"))
            awaitCount(65)
            onPage {
                report("team-65")
                records.count = 500
                model.selectTab(CreditUsageTab.Mine)
            }
            awaitCount(80)
            onPage { report("refresh-80") }
            for (from in 80 until 500 step 20) advance(from, from + 20)
            onPage {
                UsageRowProbe.list.scrollToItem(501)
                settle { UsageRowProbe.list.layoutInfo.visibleItemsInfo.last().index == 501 }
                report("tail-500")
            }
            val row = nav.await(By.textContains("Thread 498"))
            ScreenCapture.takeScreenshot("tail.png")
            row.click()
            nav.await(By.textContains("Open chat"))
            ScreenCapture.takeScreenshot("breakdown.png")
            nav.await(By.text("Close")).click()
            nav.await(By.textContains("Thread 498"))
            onPage {
                settle { UsageRowProbe.list.layoutInfo.visibleItemsInfo.any { it.index == 499 } }
                report("panel-return-500")
                UsageRowProbe.list.scrollToItem(0)
                settle { UsageRowProbe.list.firstVisibleItemIndex == 0 }
                report("back-500")
            }
            nav.await(By.text("Team usage")).click()
            nav.await(By.textContains("member1@example.com"))
            awaitCount(500)
            onPage { report("team-500") }
            ScreenCapture.takeScreenshot("team.png")
            onPage {
                UsageRowProbe.list.scrollToItem(501)
                settle { UsageRowProbe.list.layoutInfo.visibleItemsInfo.last().index == 501 }
                report("team-tail-500")
                model.selectTab(CreditUsageTab.Mine)
                narrow.value = true
            }
            nav.await(By.text("My usage"))
            onPage {
                settle {
                    model.state.value.selectedTab == CreditUsageTab.Mine &&
                        UsageRowProbe.list.layoutInfo.totalItemsCount == 502
                }
                UsageRowProbe.list.scrollToItem(2)
                settle { UsageRowProbe.list.firstVisibleItemIndex == 2 }
                report("320dp-200pct")
            }
            nav.await(By.textContains("Thread 1"))
            ScreenCapture.takeScreenshot("narrow.png")
        }
}
