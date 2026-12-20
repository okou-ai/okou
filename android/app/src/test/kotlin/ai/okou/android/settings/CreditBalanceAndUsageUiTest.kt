package ai.okou.android.settings

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.openChatListSettings
import ai.okou.android.testPreferences
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class CreditBalanceAndUsageApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val fixture = SettingsApiFixture(transport)
    internal val orgMembersCompleted = AtomicInteger()
    internal lateinit var testAuth: TestAuthentication

    override fun createAuthentication(): Authentication =
        TestAuthentication().also { auth ->
            auth.available =
                listOf(
                    WorkspaceMembership("org-a", "Workspace A", "org:admin"),
                    WorkspaceMembership("org-b", "Workspace B", "org:member"),
                )
            testAuth = auth
        }

    override fun onCreate() {
        val service =
            object : WorkspaceSession by transport.service {
                override suspend fun orgMembers(): List<WorkspaceMemberProfile> =
                    transport.service.orgMembers().also { orgMembersCompleted.incrementAndGet() }
            }
        chatService = service
        recoveryService = service
        initialPreferences = testPreferences().copy(timezone = "Asia/Tokyo")
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = CreditBalanceAndUsageApplication::class,
)
class CreditBalanceAndUsageUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as CreditBalanceAndUsageApplication

    @After
    fun close() {
        val application = app
        compose.activityRule.scenario.close()
        application.transport.close()
    }

    @Test
    fun adminNavigatesCreditBalanceMemberBalancesAndCreditUsageWithParentAwareBack() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Credit balance"), 10_000)
        compose.onNodeWithText("Credit usage").assertIsDisplayed()

        // Open Credit balance -> verify read-only cards and Member balances child route.
        compose.onNodeWithText("Credit balance").performClick()
        compose.waitUntilExactlyOneExists(hasText("860", substring = true), 10_000)
        compose.waitUntilExactlyOneExists(hasText("2,400", substring = true), 10_000)
        compose.waitUntilExactlyOneExists(hasText("Member balances"), 10_000)

        compose.onNodeWithText("Member balances").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Alex Chen", substring = true), 10_000)
        compose.onNodeWithText("Sam Patel", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No active usage pack credits").performScrollTo().assertIsDisplayed()

        // Back from Member balances returns to Credit balance.
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("860", substring = true), 10_000)
        compose.waitUntilExactlyOneExists(hasText("2,400", substring = true), 10_000)

        // Open Credit usage from Credit balance -> Back returns to Credit balance.
        compose.onNodeWithText("Credit usage").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Quarterly forecast", substring = true), 10_000)
        compose.onNodeWithText("Team usage").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("2,400", substring = true), 10_000)

        // Back from Credit balance returns to Overview; opening Credit usage directly returns to
        // Overview.
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Credit usage"), 10_000)
        compose.onNodeWithText("Credit usage").performClick()
        compose.waitUntilExactlyOneExists(hasText("Quarterly forecast", substring = true), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Credit balance"), 10_000)
    }

    @Test
    fun singleMemberWorkspaceHidesMemberBalancesAndCreditUsageOpenChatNavigatesOrFailsClosed() {
        app.fixture.orgMembersResponse = {
            """{"members":[{"userId":"user-1","email":"alex@okou.ai","firstName":"Alex","lastName":"Chen","imageUrl":"","role":"admin","joinedAt":"2026-01-01T00:00:00Z"}]}"""
        }
        compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Credit balance"), 10_000)
        compose.onNodeWithText("Credit balance").performClick()
        compose.waitUntilExactlyOneExists(hasText("860", substring = true), 10_000)
        compose.waitUntilExactlyOneExists(hasText("2,400", substring = true), 10_000)
        compose.waitUntil(10_000) { app.orgMembersCompleted.get() >= 1 }
        compose.waitForIdle()
        compose.onNodeWithText("Member balances").assertDoesNotExist()

        // Verify fail-closed feedback when Open chat targets a missing thread.
        app.fixture.creditUsageRecordResponse = { _, _, page, pageSize ->
            """{"period":null,"rows":[{"threadId":"missing-thread-id","title":"Deleted sprint","credits":42.0,"tokens":1000,"breakdown":[{"kind":"model","credits":42.0,"providers":[{"provider":"gpt-5","displayName":"GPT-5","credits":42.0,"usageKinds":[{"kind":"model","credits":42.0}]}]}],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"},{"threadId":"$CHAT_PERSONAL","title":"Quarterly forecast","credits":120.5,"tokens":45000,"breakdown":[{"kind":"model","credits":120.5,"providers":[{"provider":"claude-sonnet-4","displayName":"Claude Sonnet 4","credits":120.5,"usageKinds":[{"kind":"model","credits":120.5}]}]}],"member":null,"lastActivityAt":"2026-12-13T09:00:00Z"}],"totalCredits":162.5,"pagination":{"page":$page,"pageSize":$pageSize,"total":2}}"""
        }
        compose.onNodeWithText("Credit usage").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Deleted sprint", substring = true), 10_000)
        compose.onNodeWithText("Deleted sprint", substring = true).performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Open chat"), 10_000)
        compose.onNodeWithText("Open chat").performClick()
        compose.waitUntilExactlyOneExists(
            hasText("This conversation was deleted or is unavailable."),
            10_000,
        )

        // Verify accessible thread closes Settings into the conversation.
        compose
            .onNodeWithText("Quarterly forecast", substring = true)
            .performScrollTo()
            .performClick()
        compose.waitUntilExactlyOneExists(hasText("Open chat"), 10_000)
        compose.onNodeWithText("Open chat").performClick()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
    }

    @Test
    fun adminRevocationExitsMemberBalancesBackToCreditBalance() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Credit balance"), 10_000)
        compose.onNodeWithText("Credit balance").performClick()
        compose.waitUntilExactlyOneExists(hasText("860", substring = true), 10_000)
        compose.waitUntilExactlyOneExists(hasText("2,400", substring = true), 10_000)
        compose.waitUntilExactlyOneExists(hasText("Member balances"), 10_000)
        compose.onNodeWithText("Member balances").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Alex Chen", substring = true), 10_000)

        // Revoke admin access and trigger foreground refresh via activity recreation.
        app.testAuth.available = listOf(WorkspaceMembership("org-a", "Workspace A", "org:member"))
        app.fixture.orgMembersStatus = 403
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("Personal usage pack"), 10_000)
        compose.onNodeWithText("Workspace balance").assertDoesNotExist()
        compose.onNodeWithText("Member balances").assertDoesNotExist()
    }

    @Test
    fun creditUsagePreservesSelectedRangeAcrossConfigurationChangeAndResetsAfterLeavingSettings() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Credit usage"), 10_000)
        compose.onNodeWithText("Credit usage").performClick()
        compose.waitUntilExactlyOneExists(hasText("Quarterly forecast", substring = true), 10_000)

        compose.onNodeWithText("Last 7 days").performClick()
        compose.waitForIdle()

        // Activity recreation (configuration change) keeps the active Credit usage range.
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("Quarterly forecast", substring = true), 10_000)
        compose.onNodeWithText("Last 7 days").assertIsSelected()

        // Leaving Settings completely resets the selected range back to Today on next visit.
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Credit usage"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)

        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Credit usage"), 10_000)
        compose.onNodeWithText("Credit usage").performClick()
        compose.waitUntilExactlyOneExists(hasText("Quarterly forecast", substring = true), 10_000)
        compose.onNodeWithText("Today").assertIsSelected()
    }
}
