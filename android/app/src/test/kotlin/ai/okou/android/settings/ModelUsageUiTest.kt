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
import ai.okou.android.withKeyboardInput
import android.content.Intent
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
import org.robolectric.Shadows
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

    private fun text(label: String, substring: Boolean = false) =
        compose.onNodeWithText(label, substring = substring)

    private fun awaitText(
        label: String,
        substring: Boolean = false,
        timeoutMillis: Long = 10_000,
    ) = compose.waitUntilExactlyOneExists(hasText(label, substring = substring), timeoutMillis)

    private fun recreate() = compose.activityRule.scenario.recreate()

    private fun back() = compose.onNodeWithContentDescription("Back").performClick()

    private fun openSettings() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
    }

    private fun openModelUsage(keyboard: Boolean = false, beforeOpen: () -> Unit = {}) {
        openSettings()
        awaitText("Model usage")
        beforeOpen()
        val row = text("Model usage").performScrollTo()
        if (keyboard) {
            row.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            row.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        } else {
            row.performClick()
        }
        awaitText("170K")
    }

    @Test
    fun modelUsageRowIsHiddenWhenFeatureSwitchIsDisabled() {
        app.fixture.enabledFeatureSwitches = emptyList()
        recreate()
        openSettings()
        awaitText("Model accounts")
        text("Model usage").assertDoesNotExist()
        assertTrue(app.fixture.modelUsageReads.isEmpty())
    }

    @Test
    fun navigateToModelUsageUsesMemberTimezoneSwitchesRangesAndRestoresKeyboardFocus() =
        compose.withKeyboardInput {
            openModelUsage(keyboard = true)
            assertEquals(listOf("today" to "Asia/Tokyo"), app.fixture.modelUsageReads.toList())
            text("Total tokens").assertIsDisplayed()
            text("170K").assertIsDisplayed()
            text("Cache hit rate").assertIsDisplayed()
            text("65.5%").assertIsDisplayed()
            text("Claude Sonnet 4").performScrollTo().assertIsDisplayed()
            text("GPT-5.4").performScrollTo().assertIsDisplayed()

            text("Last 7 days").performScrollTo().performClick()
            compose.waitUntil(10_000) {
                app.fixture.modelUsageReads.any { it == ("7d" to "Asia/Tokyo") }
            }
            text("Last 7 days").assertIsSelected()

            back()
            compose.waitUntilExactlyOneExists(hasText("Model usage") and isFocused(), 10_000)
        }

    @Test
    fun rejectedTimezoneKeepsTodaysTokyoUsageWithoutReloading() {
        openUsageDuringTimezoneSave { throw ApiFailure.Http(400, "BAD_REQUEST", null, null) }

        awaitText(app.getString(SettingsR.string.settings_timezone_save_failed))
        text("170K").assertIsDisplayed()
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

        back()
        awaitText(app.getString(SettingsR.string.settings_timezone_schedule_update_failed))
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
        awaitText("170K")
        assertEquals(
            listOf("today" to "Asia/Tokyo", "today" to "America/Los_Angeles"),
            app.fixture.modelUsageReads.toList(),
        )
    }

    @Test
    fun chartKeyboardSelectionShowsInlineDetailStripAndModelRowHighlights() =
        compose.withKeyboardInput {
            openModelUsage(keyboard = true)
            val chart = compose.onNodeWithContentDescription("Today: 170K tokens").performScrollTo()
            chart.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            chart.performKeyInput { pressKey(Key.DirectionRight) }

            awaitText("09:00", timeoutMillis = 5_000)
            text("90K tokens", substring = true).assertIsDisplayed()

            // Closing the detail strip via keyboard returns focus to the chart.
            val close = compose.onNodeWithContentDescription("Close")
            close.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            close.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            text("09:00").assertDoesNotExist()
            compose.onNodeWithContentDescription("Today: 170K tokens").assertIsFocused()

            // Escape while focused inside the detail strip also dismisses and returns focus to the
            // chart.
            compose.onNodeWithContentDescription("Today: 170K tokens").performKeyInput {
                pressKey(Key.DirectionRight)
            }
            awaitText("09:00", timeoutMillis = 5_000)
            val closeAgain = compose.onNodeWithContentDescription("Close")
            closeAgain.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            closeAgain.assertIsFocused().performKeyInput { pressKey(Key.Escape) }
            text("09:00").assertDoesNotExist()
            compose.onNodeWithContentDescription("Today: 170K tokens").assertIsFocused()

            val claudeRow = text("Claude Sonnet 4").performScrollTo()
            claudeRow.performClick()
            claudeRow.assertIsSelected()
            claudeRow.performClick()
        }

    @Test
    fun http404AutoExitsToOverviewAndHidesModelUsageRow() {
        openModelUsage()
        app.fixture.modelUsageStatus = 404
        text("Yesterday").performScrollTo().performClick()
        awaitText("Default model")
        text("Model usage").assertDoesNotExist()
    }

    @Test
    fun emptyBillingPeriodShowsDistinctEmptyMessage() {
        app.fixture.modelUsageEmptyBillingPeriod = true
        openModelUsage()
        text("Billing period").performScrollTo().performClick()
        awaitText("No active billing period for subscription token usage.")
        text("By model").assertDoesNotExist()
    }

    @Test
    fun recreatingActivityPreservesSelectedRangeWhileClosingSettingsResetsToToday() =
        assertRangeSurvivesRecreateAndResetsOnExit(
            section = "Model usage",
            open = { openModelUsage() },
            selectLast7Days = {
                text("Last 7 days").performScrollTo().performClick()
                compose.waitUntil(10_000) {
                    app.fixture.modelUsageReads.any { it == ("7d" to "Asia/Tokyo") }
                }
                text("Last 7 days").assertIsSelected()
            },
            awaitRecreated = { awaitText("Last 7 days") },
            overviewAnchor = "Default model",
            awaitReopened = { awaitText("Today") },
        )

    @Test
    fun creditBalanceAndUsageOpenFromOverviewAndMemberBalancesReturnsToBalance() {
        openSettings()
        awaitText("Credit balance")
        text("Credit usage").assertIsDisplayed()

        // Open Credit balance -> verify read-only cards and Member balances child route.
        text("Credit balance").performClick()
        awaitText("860", substring = true)
        awaitText("2,400", substring = true)
        awaitText("Member balances")
        assertSingleTimeFormatReceiver()

        text("Member balances").performScrollTo().performClick()
        awaitText("Alex Chen", substring = true)
        text("Sam Patel", substring = true).performScrollTo().assertIsDisplayed()
        text("No active usage pack credits").performScrollTo().assertIsDisplayed()
        text("Credit additions (1)").performScrollTo().performClick()
        text("+800", substring = true).performScrollTo().assertIsDisplayed()
        assertSingleTimeFormatReceiver()

        // Back from Member balances returns to Credit balance.
        back()
        awaitText("860", substring = true)
        awaitText("2,400", substring = true)

        back()
        awaitText("Credit usage")
        text("Credit usage").performClick()
        awaitText("Quarterly forecast", substring = true)
        text("Team usage").assertIsDisplayed()
        back()
        awaitText("Credit balance")
        text("Credit usage").assertIsDisplayed()
    }

    private fun assertSingleTimeFormatReceiver() {
        compose.runOnIdle {
            val timeReceivers =
                Shadows.shadowOf(app).registeredReceivers.count {
                    it.intentFilter.hasAction(Intent.ACTION_TIMEZONE_CHANGED)
                }
            assertEquals(1, timeReceivers)
        }
    }

    @Test
    fun singleMemberWorkspaceHidesMemberBalancesAndCreditUsageOpenChatNavigatesOrFailsClosed() {
        app.fixture.orgMembersResponse = {
            """{"members":[{"userId":"user-1","email":"alex@okou.ai","firstName":"Alex","lastName":"Chen","imageUrl":"","role":"admin","joinedAt":"2026-01-01T00:00:00Z"}]}"""
        }
        compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
        compose.openChatListSettings()
        awaitText("Credit balance")
        text("Credit balance").performClick()
        awaitText("860", substring = true)
        awaitText("2,400", substring = true)
        compose.waitUntil(10_000) { app.orgMembersCompleted.get() >= 1 }
        compose.waitForIdle()
        text("Member balances").assertDoesNotExist()
        back()
        awaitText("Credit usage")

        // Verify fail-closed feedback when Open chat targets a missing thread.
        app.fixture.creditUsageRecordResponse = { _, _, page, pageSize ->
            """{"period":null,"rows":[{"threadId":"missing-thread-id","title":"Deleted sprint","credits":42.0,"tokens":1000,"breakdown":[{"kind":"model","credits":42.0,"providers":[{"provider":"gpt-5","displayName":"GPT-5","credits":42.0,"usageKinds":[{"kind":"model","credits":42.0}]}]}],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"},{"threadId":"$CHAT_PERSONAL","title":"Quarterly forecast","credits":120.5,"tokens":45000,"breakdown":[{"kind":"model","credits":120.5,"providers":[{"provider":"claude-sonnet-4","displayName":"Claude Sonnet 4","credits":120.5,"usageKinds":[{"kind":"model","credits":120.5}]}]}],"member":null,"lastActivityAt":"2026-12-13T09:00:00Z"}],"totalCredits":162.5,"pagination":{"page":$page,"pageSize":$pageSize,"total":2}}"""
        }
        text("Credit usage").performClick()
        awaitText("Deleted sprint", substring = true)
        text("Deleted sprint", substring = true).performScrollTo().performClick()
        awaitText("Open chat")
        text("Open chat").performClick()
        awaitText("This conversation was deleted or is unavailable.")

        // Verify accessible thread closes Settings into the conversation.
        text("Quarterly forecast", substring = true).performScrollTo().performClick()
        awaitText("Open chat")
        text("Open chat").performClick()
        awaitText("Personal chat")
    }

    @Test
    fun adminRevocationExitsMemberBalancesBackToCreditBalance() {
        openSettings()
        awaitText("Credit balance")
        text("Credit balance").performClick()
        awaitText("860", substring = true)
        awaitText("2,400", substring = true)
        awaitText("Member balances")
        text("Member balances").performScrollTo().performClick()
        awaitText("Alex Chen", substring = true)

        // Revoke admin access and trigger foreground refresh via activity recreation.
        app.testAuth.available = listOf(WorkspaceMembership("org-a", "Workspace A", "org:member"))
        app.fixture.orgMembersStatus = 403
        recreate()
        awaitText("Personal usage pack")
        text("Workspace balance").assertDoesNotExist()
        text("Member balances").assertDoesNotExist()
    }

    @Test
    fun creditUsagePreservesSelectedRangeAcrossConfigurationChangeAndResetsAfterLeavingSettings() =
        assertRangeSurvivesRecreateAndResetsOnExit(
            section = "Credit usage",
            open = {
                openSettings()
                awaitText("Credit usage")
                text("Credit usage").performClick()
                awaitText("Quarterly forecast", substring = true)
            },
            selectLast7Days = {
                text("Last 7 days").performClick()
                compose.waitForIdle()
            },
            awaitRecreated = { awaitText("Quarterly forecast", substring = true) },
            overviewAnchor = "Credit usage",
            awaitReopened = { awaitText("Quarterly forecast", substring = true) },
        )

    private fun assertRangeSurvivesRecreateAndResetsOnExit(
        section: String,
        open: () -> Unit,
        selectLast7Days: () -> Unit,
        awaitRecreated: () -> Unit,
        overviewAnchor: String,
        awaitReopened: () -> Unit,
    ) {
        open()
        selectLast7Days()

        // Configuration change recreation keeps the user's selected range.
        recreate()
        awaitRecreated()
        text("Last 7 days").assertIsSelected()

        // Genuinely leaving Settings resets the selected range back to Today on next visit.
        back()
        awaitText(overviewAnchor)
        back()
        openSettings()
        awaitText(section)
        text(section).performScrollTo().performClick()
        awaitReopened()
        text("Today").assertIsSelected()
    }
}
