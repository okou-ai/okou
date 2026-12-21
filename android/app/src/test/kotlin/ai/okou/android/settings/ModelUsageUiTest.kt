package ai.okou.android.settings

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.openChatListSettings
import ai.okou.android.preferences.MemberPreferences
import ai.okou.android.testPreferences
import ai.okou.android.withTouchModeDisabled
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class ModelUsageApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val fixture =
        SettingsApiFixture(transport).apply {
            enabledFeatureSwitches = listOf("usageSubscriptionTokens")
        }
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
    application = ModelUsageApplication::class,
)
class ModelUsageUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as ModelUsageApplication

    @After
    fun close() {
        val application = app
        compose.activityRule.scenario.close()
        application.transport.close()
    }

    private fun openModelUsage(keyboard: Boolean = false, beforeOpen: () -> Unit = {}) {
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Model usage"), 10_000)
        beforeOpen()
        val row = compose.onNodeWithText("Model usage").performScrollTo()
        if (keyboard) {
            row.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            row.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        } else {
            row.performClick()
        }
        compose.waitUntilExactlyOneExists(hasText("170K"), 10_000)
    }

    @Test
    fun modelUsageRowIsHiddenWhenFeatureSwitchIsDisabled() {
        app.fixture.enabledFeatureSwitches = emptyList()
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Model accounts"), 10_000)
        compose.onNodeWithText("Model usage").assertDoesNotExist()
        assertTrue(app.fixture.modelUsageReads.isEmpty())
    }

    @Test
    fun navigateToModelUsageUsesMemberTimezoneSwitchesRangesAndRestoresKeyboardFocus() =
        withTouchModeDisabled {
            compose.activityRule.scenario.recreate()
            openModelUsage(keyboard = true)
            assertEquals(listOf("today" to "Asia/Tokyo"), app.fixture.modelUsageReads.toList())
            compose.onNodeWithText("Total tokens").assertIsDisplayed()
            compose.onNodeWithText("170K").assertIsDisplayed()
            compose.onNodeWithText("Cache hit rate").assertIsDisplayed()
            compose.onNodeWithText("65.5%").assertIsDisplayed()
            compose.onNodeWithText("Claude Sonnet 4").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("GPT-5.4").performScrollTo().assertIsDisplayed()

            compose.onNodeWithText("Last 7 days").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                app.fixture.modelUsageReads.any { it == ("7d" to "Asia/Tokyo") }
            }
            compose.onNodeWithText("Last 7 days").assertIsSelected()

            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilExactlyOneExists(hasText("Model usage") and isFocused(), 10_000)
        }

    @Test
    fun rejectedTimezoneKeepsTodaysTokyoUsageWithoutReloading() {
        openUsageDuringTimezoneSave { throw ApiFailure.Http(400, "BAD_REQUEST", null, null) }

        compose.waitUntilExactlyOneExists(
            hasText(app.getString(SettingsR.string.settings_timezone_save_failed)),
            10_000,
        )
        compose.onNodeWithText("170K").assertIsDisplayed()
        assertEquals(listOf("today" to "Asia/Tokyo"), app.fixture.modelUsageReads.toList())
    }

    @Test
    fun savedTimezoneReloadsTodayOnceForLosAngeles() {
        openUsageDuringTimezoneSave { save -> save() }
        assertLosAngelesReload()
    }

    @Test
    fun savedTimezoneReloadsTodayWhileMorningBriefRepairIsPending() {
        openUsageDuringTimezoneSave { save ->
            val _ = save()
            throw ApiFailure.Http(409, "CONFLICT", null, null)
        }
        assertLosAngelesReload()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(
            hasText(app.getString(SettingsR.string.settings_timezone_schedule_update_failed)),
            10_000,
        )
    }

    private fun openUsageDuringTimezoneSave(
        respond: (() -> MemberPreferences) -> MemberPreferences,
    ) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        app.preferenceWrite = { update, save ->
            if (update.timezone == "America/Los_Angeles") started.complete(Unit)
            release.await()
            respond(save)
        }
        try {
            openModelUsage {
                val row = hasText("Time zone") and isEnabled()
                compose.waitUntilExactlyOneExists(row, 10_000)
                compose.onNode(row).performScrollTo().performClick()
                compose.onNode(hasScrollToIndexAction()).performScrollToKey("America/Los_Angeles")
                val losAngeles = hasText("Los Angeles", substring = true)
                compose.onNode(losAngeles and isSelectable()).performClick()
                compose.onNode(row and losAngeles).assertIsDisplayed()
                compose.waitUntil(10_000) { compose.runOnIdle { started.isCompleted } }
            }
            assertEquals(listOf("today" to "Asia/Tokyo"), app.fixture.modelUsageReads.toList())
        } finally {
            release.complete(Unit)
        }
    }

    private fun assertLosAngelesReload() {
        compose.waitForIdle()
        compose.waitUntil(10_000) { app.fixture.modelUsageReads.size >= 2 }
        compose.waitUntilExactlyOneExists(hasText("170K"), 10_000)
        assertEquals(
            listOf("today" to "Asia/Tokyo", "today" to "America/Los_Angeles"),
            app.fixture.modelUsageReads.toList(),
        )
    }

    @Test
    fun chartKeyboardSelectionShowsInlineDetailStripAndModelRowHighlights() =
        withTouchModeDisabled {
            compose.activityRule.scenario.recreate()
            openModelUsage(keyboard = true)
            val chart = compose.onNodeWithContentDescription("Today: 170K tokens").performScrollTo()
            chart.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            chart.performKeyInput { pressKey(Key.DirectionRight) }

            compose.waitUntilExactlyOneExists(hasText("09:00"), 5_000)
            compose.onNodeWithText("90K tokens", substring = true).assertIsDisplayed()

            // Closing the detail strip via keyboard returns focus to the chart.
            val close = compose.onNodeWithContentDescription("Close")
            close.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            close.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithText("09:00").assertDoesNotExist()
            compose.onNodeWithContentDescription("Today: 170K tokens").assertIsFocused()

            // Escape while focused inside the detail strip also dismisses and returns focus to the
            // chart.
            compose.onNodeWithContentDescription("Today: 170K tokens").performKeyInput {
                pressKey(Key.DirectionRight)
            }
            compose.waitUntilExactlyOneExists(hasText("09:00"), 5_000)
            val closeAgain = compose.onNodeWithContentDescription("Close")
            closeAgain.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            closeAgain.assertIsFocused().performKeyInput { pressKey(Key.Escape) }
            compose.onNodeWithText("09:00").assertDoesNotExist()
            compose.onNodeWithContentDescription("Today: 170K tokens").assertIsFocused()

            val claudeRow = compose.onNodeWithText("Claude Sonnet 4").performScrollTo()
            claudeRow.performClick()
            claudeRow.assertIsSelected()
            claudeRow.performClick()
        }

    @Test
    fun http404AutoExitsToOverviewAndHidesModelUsageRow() {
        openModelUsage()
        app.fixture.modelUsageStatus = 404
        compose.onNodeWithText("Yesterday").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Default model"), 10_000)
        compose.onNodeWithText("Model usage").assertDoesNotExist()
    }

    @Test
    fun emptyBillingPeriodShowsDistinctEmptyMessage() {
        app.fixture.modelUsageEmptyBillingPeriod = true
        openModelUsage()
        compose.onNodeWithText("Billing period").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(
            hasText("No active billing period for subscription token usage."),
            10_000,
        )
        compose.onNodeWithText("By model").assertDoesNotExist()
    }

    @Test
    fun recreatingActivityPreservesSelectedRangeWhileClosingSettingsResetsToToday() {
        openModelUsage()
        compose.onNodeWithText("Last 7 days").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            app.fixture.modelUsageReads.any { it == ("7d" to "Asia/Tokyo") }
        }
        compose.onNodeWithText("Last 7 days").assertIsSelected()

        // Configuration change recreation keeps the user's selected range on Model usage.
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("Last 7 days"), 10_000)
        compose.onNodeWithText("Last 7 days").assertIsSelected()

        // Genuinely leaving Settings resets the selected range back to Today on next visit.
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Default model"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Model usage"), 10_000)
        compose.onNodeWithText("Model usage").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Today"), 10_000)
        compose.onNodeWithText("Today").assertIsSelected()
    }

    @Test
    fun creditBalanceAndUsageOpenFromOverviewAndMemberBalancesReturnsToBalance() {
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

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Credit usage"), 10_000)
        compose.onNodeWithText("Credit usage").performClick()
        compose.waitUntilExactlyOneExists(hasText("Quarterly forecast", substring = true), 10_000)
        compose.onNodeWithText("Team usage").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Credit balance"), 10_000)
        compose.onNodeWithText("Credit usage").assertIsDisplayed()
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
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Credit usage"), 10_000)

        // Verify fail-closed feedback when Open chat targets a missing thread.
        app.fixture.creditUsageRecordResponse = { _, _, page, pageSize ->
            """{"period":null,"rows":[{"threadId":"missing-thread-id","title":"Deleted sprint","credits":42.0,"tokens":1000,"breakdown":[{"kind":"model","credits":42.0,"providers":[{"provider":"gpt-5","displayName":"GPT-5","credits":42.0,"usageKinds":[{"kind":"model","credits":42.0}]}]}],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"},{"threadId":"$CHAT_PERSONAL","title":"Quarterly forecast","credits":120.5,"tokens":45000,"breakdown":[{"kind":"model","credits":120.5,"providers":[{"provider":"claude-sonnet-4","displayName":"Claude Sonnet 4","credits":120.5,"usageKinds":[{"kind":"model","credits":120.5}]}]}],"member":null,"lastActivityAt":"2026-12-13T09:00:00Z"}],"totalCredits":162.5,"pagination":{"page":$page,"pageSize":$pageSize,"total":2}}"""
        }
        compose.onNodeWithText("Credit usage").performClick()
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
