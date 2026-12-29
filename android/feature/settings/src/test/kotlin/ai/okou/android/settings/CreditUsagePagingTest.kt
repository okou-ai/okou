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
