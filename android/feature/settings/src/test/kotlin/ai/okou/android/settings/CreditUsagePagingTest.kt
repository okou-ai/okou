package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.SettingsPage
import ai.okou.android.api.httpError
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test

internal class CreditUsagePagingTest : SettingsLayoutFixture() {
    private fun withUsagePage(check: (UsageRecords, CreditUsageSettings) -> Unit) {
        val records = UsageRecords()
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
}
