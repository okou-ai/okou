package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.httpError
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
                    CreditUsagePage(
                        workspaceName = "Acme",
                        model = model,
                        timezone = "UTC",
                        showTeamTab = false,
                        orgMembers = emptyList(),
                        onOpenChat = {},
                    )
                }
            }

            check(records, model)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun scrollingAppendsOncePerTailAndKeepsTheVisibleThreadOnRefresh() =
        withUsagePage { records, model ->
            val list = compose.onNode(hasScrollToIndexAction())
            text("Thread 1").assertIsDisplayed()
            text("Thread 20").assertDoesNotExist()
            for (tail in listOf(20, 40, 60, 65)) {
                list.performScrollToKey("thread:thread-$tail")
                text("Thread $tail").assertIsDisplayed()
            }
            text("Thread 1").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(listOf(1, 2, 3, 4), records.requests)
                assertEquals(65, model.state.value.myData.value!!.rows.size)
            }
            list.performScrollToKey("thread:thread-27")
            list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 36f)) }
            val anchor = text("Thread 27", useUnmergedTree = true)
            val before = anchor.getUnclippedBoundsInRoot().top
            compose.runOnIdle {
                records.threads = (-4..65).toList()
                model.refreshIfVisible()
            }
            assertEquals(before, anchor.getUnclippedBoundsInRoot().top)
            compose.runOnIdle { assertEquals(70, model.state.value.myData.value!!.rows.size) }
            list.performScrollToKey("thread:thread--4")
            text("Thread -4").assertIsDisplayed()
        }

    @Test
    fun failedAppendRetainsRowsUntilRefreshAllowsPagingAgain() {
        val release = CompletableDeferred<Unit>()
        withUsagePage(
            configure = {
                beforeResponse = { page ->
                    if (page == 2) {
                        release.await()
                        throw httpError(400)
                    }
                }
            },
        ) { records, model ->
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToKey("thread:thread-20")
            desc("Loading more usage").performScrollTo().assertIsDisplayed()
            compose.runOnIdle { release.complete(Unit) }
            text("Couldn’t load more").performScrollTo().assertIsDisplayed()
            text("Thread 20").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf(1, 2), records.requests)
                records.beforeResponse = {}
                model.refreshIfVisible()
            }
            text("Couldn’t load more").assertDoesNotExist()
            list.performScrollToKey("thread:thread-30")
            text("Thread 30").assertIsDisplayed()
            compose.runOnIdle { assertEquals(listOf(1, 2, 1, 2), records.requests) }
        }
    }

    @Test
    fun losingAccessDuringRefreshClosesTheOpenThreadBreakdown() = withUsagePage { records, model ->
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("thread:thread-20")
        text("Thread 20").performClick()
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
}
