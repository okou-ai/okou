package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.auth.*
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.preferences.MemberPreferences
import android.content.Intent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows
import org.robolectric.annotation.Config

open class ModelUsageApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val fixture =
        SettingsApiFixture(transport, usageThreadId = CHAT_PERSONAL).apply {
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

class CreditRecoveryApplication : ModelUsageApplication() {
    override fun onCreate() {
        transport.setChatHistory(
            RecoveryApiFixture.input(),
            RecoveryApiFixture.failure("insufficient_credits"),
        )
        super.onCreate()
    }
}

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ModelUsageApplication::class)
internal class ModelUsageUiTest : MainActivityFixture() {
    private val app
        get() = compose.activity.application as ModelUsageApplication

    @After fun close(): Unit = app.transport.use { compose.closeAndDrainReadyJobs() }

    private fun awaitText(
        label: String,
        substring: Boolean = false,
        timeoutMillis: Long = 10_000,
    ) = waitExists(hasText(label, substring = substring), timeoutMillis)

    private fun recreate() = compose.activityRule.scenario.recreate()

    private fun back() = desc("Back").performClick()

    private fun openSettings() {
        waitDesc("Settings")
        compose.openChatListSettings()
    }

    private fun openModelUsage(keyboard: Boolean = false, beforeOpen: () -> Unit = {}) {
        openSettings()
        awaitText("Model usage")
        beforeOpen()
        val row = text("Model usage").performScrollTo()
        if (keyboard) {
            row.focus()
            row.assertIsFocused().press(Key.Enter)
        } else {
            row.performClick()
        }
        awaitText("170K")
    }

    @Test
    @KeyboardInput
    fun navigateToModelUsageUsesMemberTimezoneSwitchesRangesAndRestoresKeyboardFocus() {
        openModelUsage(keyboard = true)
        assertEquals(listOf("today" to "Asia/Tokyo"), app.fixture.modelUsageReads.toList())
        assertDisplayed("Total tokens", "170K", "Cache hit rate", "65.5%")
        text("Claude Sonnet 4").scrollAndAssertDisplayed()
        text("GPT-5.4").scrollAndAssertDisplayed()

        text("Last 7 days").scrollAndClick()
        compose.waitUntil(10_000) {
            app.fixture.modelUsageReads.any { it == ("7d" to "Asia/Tokyo") }
        }
        text("Last 7 days").assertIsSelected()

        back()
        waitExists(hasText("Model usage") and isFocused())
    }

    @Test
    fun rejectedTimezoneKeepsTodaysTokyoUsageWithoutReloading() {
        openUsageDuringTimezoneSave { throw httpError(400, "BAD_REQUEST") }

        awaitText(app.getString(SettingsR.string.settings_timezone_save_failed))
        assertDisplayed("170K")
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
            throw httpError(409, "CONFLICT")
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
        completeOnExit(release) {
            openModelUsage {
                val row = hasText("Time zone") and isEnabled()
                awaitMatch(row).scrollAndClick()
                awaitMainMatch(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
                    .performScrollToKey("America/Los_Angeles")
                val losAngeles = hasText("Los Angeles", substring = true)
                node(losAngeles and isSelectable()).performClick()
                node(row and losAngeles).assertIsDisplayed()
                waitIdle { started.isCompleted }
            }
            assertEquals(listOf("today" to "Asia/Tokyo"), app.fixture.modelUsageReads.toList())
        }
    }

    private fun assertLosAngelesReload() {
        compose.waitForIdle()
        compose.waitUntil(10_000) { app.fixture.modelUsageReads.size >= 2 }
        awaitText("170K")
        val expectedList = listOf("today" to "Asia/Tokyo", "today" to "America/Los_Angeles")
        assertEquals(expectedList, app.fixture.modelUsageReads.toList())
    }

    @Test
    @KeyboardInput
    fun chartKeyboardSelectionShowsInlineDetailStripAndModelRowHighlights() {
        openModelUsage(keyboard = true)
        val chart = desc("Today: 170K tokens").performScrollTo()
        chart.focus()
        chart.press(Key.DirectionRight)

        awaitText("09:00", timeoutMillis = 5_000)
        partialText("90K tokens").assertIsDisplayed()

        // Closing the detail strip via keyboard returns focus to the chart.
        val close = desc("Close")
        close.focus()
        close.assertIsFocused().press(Key.Enter)
        assertMissing("09:00")
        desc("Today: 170K tokens").assertIsFocused()

        // Escape while focused inside the detail strip also dismisses and returns focus to the
        // chart.
        desc("Today: 170K tokens").press(Key.DirectionRight)
        awaitText("09:00", timeoutMillis = 5_000)
        val closeAgain = desc("Close")
        closeAgain.focus()
        closeAgain.assertIsFocused().press(Key.Escape)
        assertMissing("09:00")
        desc("Today: 170K tokens").assertIsFocused()

        val claudeRow = text("Claude Sonnet 4").performScrollTo()
        claudeRow.clickAndExpect { claudeRow.assertIsSelected() }
        claudeRow.performClick()
    }

    @Test
    fun http404AutoExitsToOverviewAndHidesModelUsageRow() {
        openModelUsage()
        app.fixture.modelUsageStatus = 404
        text("Yesterday").scrollAndClick()
        awaitText("Default model")
        assertMissing("Model usage")
    }

    @Test
    fun emptyBillingPeriodShowsDistinctEmptyMessage() {
        app.fixture.modelUsageEmptyBillingPeriod = true
        openModelUsage()
        text("Billing period").scrollAndClick()
        awaitText("No active billing period for subscription token usage.")
        assertMissing("By model")
    }

    @Test
    fun recreatingActivityPreservesSelectedRangeWhileClosingSettingsResetsToToday() =
        assertRangeSurvivesRecreateAndResetsOnExit(
            section = "Model usage",
            open = { openModelUsage() },
            selectLast7Days = {
                text("Last 7 days").scrollAndClick()
                compose.waitUntil(10_000) {
                    app.fixture.modelUsageReads.any { it == ("7d" to "Asia/Tokyo") }
                }
                text("Last 7 days").assertIsSelected()
            },
            awaitRecreated = { awaitText("Last 7 days") },
            overviewAnchor = "Default model",
            awaitReopened = { awaitText("Today") },
        )

    private fun assertVerticalOrder(vararg labels: String) {
        // Measure before scrolling, so even off-screen sections share the same coordinates.
        val bounds = labels.map { text(it).bounds() }
        for (i in 1 until labels.size) {
            assertTrue(
                "${labels[i - 1]} ${bounds[i - 1]} overlaps or follows ${labels[i]} ${bounds[i]}",
                bounds[i - 1].bottom <= bounds[i].top,
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp", fontScale = 2f)
    fun subscriptionsStackTheWorkspaceNoteAndProvidersWhileLoadingAndAfterArrival() {
        app.fixture.googleAiLinked = true
        val accounts = LatchGate()
        app.transport.interceptCommandPath("/api/me/3rd-party-subscriptions") {
            accounts.hold(10)
            null
        }
        val note = str(SettingsR.string.settings_accounts_scope, "Workspace A")
        releaseLatches(accounts.release) {
            openSettings()
            awaitLabel("Subscriptions").scrollAndClick()
            waitMainIdle("Waiting for subscription accounts") { accounts.started.count == 0L }
            awaitText("Claude")
            assertVerticalOrder(note, "ChatGPT", "Claude")
        }

        awaitText("google-work@example.com")
        assertVerticalOrder(
            note,
            "ChatGPT",
            "personal@example.com",
            "work@example.com",
            "Claude",
            "claude@example.com",
            "Google AI",
            "google-personal@example.com",
            "google-work@example.com",
        )
        text("google-work@example.com").scrollAndAssertDisplayed()
    }

    @Test
    fun creditBalanceAndUsageOpenFromOverviewAndMemberBalancesReturnsToBalance() {
        openSettings()
        awaitText("Credit balance")
        assertDisplayed("Credit usage")

        // Open Credit balance -> verify read-only cards and Member balances child route.
        text("Credit balance").clickAndExpect { awaitText("860", substring = true) }
        awaitText("2,400", substring = true)
        awaitText("Member balances")
        assertVerticalOrder(
            str(SettingsR.string.settings_credit_scope, "Workspace A"),
            "Personal usage pack",
            "Member balances",
            "Workspace balance",
        )
        assertSingleTimeFormatReceiver()

        text("Member balances").scrollAndClick()
        awaitText("Alex Chen", substring = true)
        assertVerticalOrder(
            str(SettingsR.string.settings_credit_member_balances_scope, "Workspace A"),
            "Alex Chen",
            "Sam Patel",
        )
        partialText("Sam Patel").scrollAndAssertDisplayed()
        text("No active usage pack credits").scrollAndAssertDisplayed()
        text("Credit additions (1)").scrollAndClick()
        partialText("+800").scrollAndAssertDisplayed()
        assertSingleTimeFormatReceiver()

        // Back from Member balances returns to Credit balance.
        back()
        awaitText("860", substring = true)
        awaitText("2,400", substring = true)

        back()
        awaitLabel("Credit usage").performClick()
        awaitText("Quarterly forecast", substring = true)
        assertDisplayed("Team usage")
        back()
        awaitText("Credit balance")
        assertDisplayed("Credit usage")
    }

    private fun assertSingleTimeFormatReceiver(): Unit = compose.runOnIdle {
        val timeReceivers =
            Shadows.shadowOf(app).registeredReceivers.count {
                it.intentFilter.hasAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
        assertEquals(1, timeReceivers)
    }

    @Test
    fun singleMemberWorkspaceHidesMemberBalancesAndCreditUsageOpenChatNavigatesOrFailsClosed() {
        app.fixture.orgMembersResponse = {
            """{"members":[{"userId":"user-1","email":"alex@okou.ai","firstName":"Alex","lastName":"Chen","imageUrl":"","role":"admin","joinedAt":"2026-01-01T00:00:00Z"}]}"""
        }
        waitTag("chat_$CHAT_PERSONAL")
        compose.openChatListSettings()
        awaitLabel("Credit balance").clickAndExpect { awaitText("860", substring = true) }
        awaitText("2,400", substring = true)
        compose.waitUntil(10_000) { app.orgMembersCompleted.get() >= 1 }
        compose.expectAfterIdle { assertMissing("Member balances") }
        back()
        awaitText("Credit usage")

        // Verify fail-closed feedback when Open chat targets a missing thread.
        app.fixture.creditUsageRecordResponse = { _, _, page, pageSize ->
            """{"period":null,"rows":[{"threadId":"missing-thread-id","title":"Deleted sprint","credits":42.0,"tokens":1000,"breakdown":[{"kind":"model","credits":42.0,"providers":[{"provider":"gpt-5","displayName":"GPT-5","credits":42.0,"usageKinds":[{"kind":"model","credits":42.0}]}]}],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"},{"threadId":"$CHAT_PERSONAL","title":"Quarterly forecast","credits":120.5,"tokens":45000,"breakdown":[{"kind":"model","credits":120.5,"providers":[{"provider":"claude-sonnet-4","displayName":"Claude Sonnet 4","credits":120.5,"usageKinds":[{"kind":"model","credits":120.5}]}]}],"member":null,"lastActivityAt":"2026-12-13T09:00:00Z"}],"totalCredits":162.5,"pagination":{"page":$page,"pageSize":$pageSize,"total":2}}"""
        }
        text("Credit usage").clickAndExpect { awaitText("Deleted sprint", substring = true) }
        partialText("Deleted sprint").scrollAndClick()
        awaitLabel("Open chat").performClick()
        awaitText("This conversation was deleted or is unavailable.")

        // Verify accessible thread closes Settings into the conversation.
        partialText("Quarterly forecast").scrollAndClick()
        awaitLabel("Open chat").clickAndExpect { awaitText("Personal chat") }
    }

    @Test
    fun creditUsageOpenChatResolvesThreadsCreatedWhileSettingsWasOpenAndCancelsOnExit() {
        val newThreadId = "88888888-8888-4888-8888-888888888888"
        val newEventId = "99999999-9999-4999-8999-999999999999"
        val resolveGate = LatchGate()
        val catchUpMode = AtomicInteger(0)
        val defaultEvents = app.transport.events
        waitTag("chat_$CHAT_PERSONAL")
        compose.openChatListSettings()

        app.fixture.creditUsageRecordResponse = { _, _, page, pageSize ->
            """{"period":null,"rows":[{"threadId":"missing-thread-id","title":"Deleted sprint","credits":42.0,"tokens":1000,"breakdown":[{"kind":"model","credits":42.0,"providers":[{"provider":"gpt-5","displayName":"GPT-5","credits":42.0,"usageKinds":[{"kind":"model","credits":42.0}]}]}],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"},{"threadId":"$newThreadId","title":"Fresh usage report","credits":84.0,"tokens":22000,"breakdown":[{"kind":"model","credits":84.0,"providers":[{"provider":"claude-sonnet-4","displayName":"Claude Sonnet 4","credits":84.0,"usageKinds":[{"kind":"model","credits":84.0}]}]}],"member":null,"lastActivityAt":"2026-12-13T11:00:00Z"}],"totalCredits":126.0,"pagination":{"page":$page,"pageSize":$pageSize,"total":2}}"""
        }
        app.transport.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") != null) {
                when (catchUpMode.get()) {
                    0 -> {
                        resolveGate.hold(10)
                        """{"events":[],"hasMore":false}""".toJsonResponse()
                    }
                    1 -> httpStatusResponse(503)
                    else -> {
                        val created =
                            chatEventWire(
                                id = newEventId,
                                seq = 24,
                                thread = newThreadId,
                                title = "Fresh usage chat",
                            )
                        """{"events":[$created],"hasMore":false}""".toJsonResponse()
                    }
                }
            } else {
                defaultEvents(request)
            }
        }

        awaitLabel("Credit usage").performClick()
        awaitText("Deleted sprint", substring = true)

        // Leaving Credit Usage while resolution is in flight cancels it without showing a snackbar.
        releaseLatches(resolveGate.release) {
            partialText("Deleted sprint").scrollAndClick()
            awaitLabel("Open chat").performClick()
            compose.waitUntil(10_000) { resolveGate.started.count == 0L }
            back()
            awaitText("Credit usage")
            resolveGate.release.countDown()
        }
        compose.waitForIdle()
        assertMissing("This conversation was deleted or is unavailable.")

        // Transient catch-up failures report load failure rather than claiming the chat is deleted.
        catchUpMode.set(1)
        awaitLabel("Credit usage").performClick()
        awaitText("Fresh usage report", substring = true)
        compose.runOnIdle {
            val chats = compose.activity.sessionModel().uiState.value.ready?.chats
            assertTrue(chats?.uiState?.value?.threads.orEmpty().none { it.id == newThreadId })
        }
        partialText("Fresh usage report").scrollAndClick()
        awaitLabel("Open chat").performClick()
        awaitText(app.getString(ConversationR.string.history_failed))
        assertMissing("This conversation was deleted or is unavailable.")

        // Once catch-up succeeds, opening a thread created while Settings hid the list resolves it.
        catchUpMode.set(2)
        partialText("Fresh usage report").scrollAndClick()
        awaitLabel("Open chat").performClick()
        awaitText("Fresh usage chat")
        assertMissing("Credit usage")
        compose.runOnIdle {
            val history = compose.activity.sessionModel().uiState.value.ready?.history
            assertEquals(newThreadId, history?.uiState?.value?.thread?.id)
        }
    }

    @Test
    @Config(application = CreditRecoveryApplication::class)
    fun recreatedMemberBalancesPopsToBalanceThenDirectlyToTheRecoveryCard() {
        awaitLabel("Personal chat").performClick()
        awaitLabel("Open Credit balance").performClick()
        awaitLabel("Member balances").scrollAndClick()
        awaitText("Alex Chen", substring = true)

        recreate()
        awaitText("Alex Chen", substring = true)
        val gesture = PredictiveBackGesture(compose)
        gesture.start()
        gesture.commit()
        awaitText("Personal usage pack")
        compose.pressBackAndExpect { awaitText("Out of Okou credits") }
    }

    @Test
    fun adminRevocationExitsMemberBalancesBackToCreditBalance() {
        openSettings()
        awaitLabel("Credit balance").clickAndExpect { awaitText("860", substring = true) }
        awaitText("2,400", substring = true)
        awaitLabel("Member balances").scrollAndClick()
        awaitText("Alex Chen", substring = true)

        // Revoke admin access and trigger foreground refresh via activity recreation.
        app.testAuth.available = listOf(WorkspaceMembership("org-a", "Workspace A", "org:member"))
        app.fixture.orgMembersStatus = 403
        recreate()
        awaitText("Personal usage pack")
        assertMissing("Workspace balance", "Member balances")
    }

    @Test
    fun creditUsagePreservesSelectedRangeAcrossConfigurationChangeAndResetsAfterLeavingSettings() =
        assertRangeSurvivesRecreateAndResetsOnExit(
            section = "Credit usage",
            open = {
                openSettings()
                awaitLabel("Credit usage").performClick()
                awaitText("Quarterly forecast", substring = true)
            },
            selectLast7Days = {
                text("Last 7 days").clickAndSettle()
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
        awaitLabel(section).scrollAndClick()
        awaitReopened()
        text("Today").assertIsSelected()
    }
}
