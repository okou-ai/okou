package ai.okou.android

import ai.okou.android.web.AuthenticatedWebActivity
import ai.okou.android.web.AuthenticatedWebLaunchRequest
import ai.okou.android.web.AuthenticatedWebSessionScope
import android.content.ClipData
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentDialog
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

class ConversationRunDebugApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val settings = SettingsApiFixture(transport)
    internal val fixtureReady = CountDownLatch(1)
    internal var inAppAuthWebSupported = true
    internal val capabilityChecks = AtomicInteger(0)
    override val authenticatedWebSupported: Boolean
        get() {
            capabilityChecks.incrementAndGet()
            return inAppAuthWebSupported
        }

    override fun onCreate() {
        // MainActivity can warm history and read switches before the test method runs.
        transport.beforeResponse = { check(fixtureReady.await(10, TimeUnit.SECONDS)) }
        chatService = transport.service
        recoveryService = transport.service
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ConversationRunDebugApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationRunDebugRootTest : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as ConversationRunDebugApplication

    // The occasional actions of a turn, the run logs among them, sit in its More menu.
    private val moreButtonMatcher = hasContentDescription("More reply actions") and hasClickAction()
    private val copyButtonMatcher = hasContentDescription("Copy reply") and hasClickAction()

    @After
    fun closeTransport() {
        val application = app
        application.fixtureReady.countDown()
        application.transport.use { compose.activityRule.scenario.close() }
    }

    private fun eventId(n: Int) = "51385000-0000-4000-8000-${n.toString().padStart(12, '0')}"

    private fun promptEvent(
        seq: Long,
        text: String,
        run: String?,
        id: String = eventId(seq.toInt()),
    ) =
        historyEventWire(
            id,
            seq,
            type = "input.prompt",
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            run = run,
        )

    private fun replyEvent(
        seq: Long,
        content: String,
        run: String?,
        id: String = eventId(seq.toInt()),
    ) = historyEventWire(id, seq, payload = """{"content":${JsonPrimitive(content)}}""", run = run)

    private fun terminalEvent(
        seq: Long,
        type: String,
        run: String?,
        id: String = eventId(seq.toInt()),
    ) = historyEventWire(id, seq, type = type, payload = "null", run = run)

    private fun assertDebugIntent(runId: String): Intent {
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals("https://debug.okou.ai/runs/$runId", intent.dataString)
        return intent
    }

    private fun assertBrowserUnavailableSnackbar(trigger: () -> Unit) {
        compose.waitForIdle()
        withCheckedActivities(app) {
            trigger()
            waitExists(hasText("Couldn’t open a browser."))
            text("Couldn’t open a browser.").assertIsDisplayed()
        }
    }

    private fun awaitAndClickText(label: String, scroll: Boolean = false) {
        waitExists(hasText(label))
        val target = text(label)
        if (scroll) target.performScrollTo().performClick() else target.performClick()
    }

    private fun openRunLogs(more: SemanticsNodeInteraction) {
        more.performClick()
        text("View run logs").performClick()
    }

    private fun openDebugChat(
        expected: SemanticsMatcher,
        events: List<String>? = null,
        debugEnabled: Boolean = true,
    ) {
        app.settings.enabledFeatureSwitches = if (debugEnabled) listOf("_debug") else emptyList()
        if (events != null) app.transport.setHistoryEvents(CHAT_PERSONAL, events)
        openPersonalChat(expected)
        waitForDebugState(expected = debugEnabled)
    }

    @Test
    fun debugSwitchEnabledOffersTheRunLogsAfterEachSteeredReplyAndOmitsThemWithoutRunId() {
        val steeredRunId = "4c4f797d-fe54-46b2-bf18-3e997647f7d0"
        openDebugChat(
            expected = hasText("Second steered reply"),
            events =
                listOf(
                    promptEvent(1, "First prompt", steeredRunId),
                    replyEvent(2, "First steered reply", steeredRunId),
                    promptEvent(3, "Follow-up steer", steeredRunId),
                    replyEvent(4, "Second steered reply", steeredRunId),
                    terminalEvent(5, "run.completed", steeredRunId),
                    replyEvent(6, "Legacy reply without run", null),
                ),
        )
        val debugButtons = compose.onAllNodes(moreButtonMatcher)
        val copyButtons = compose.onAllNodes(copyButtonMatcher)
        debugButtons.assertCountEquals(2)
        copyButtons.assertCountEquals(3)
        // Reverse LazyColumn places the newest (legacy, runId = null) row at index 0, so index 1
        // is the second steered turn carrying both More and Copy reply on the same row.
        val steeredDebug = debugButtons[0].bounds()
        val steeredCopy = copyButtons[1].bounds()
        assertEquals(steeredDebug.top.value, steeredCopy.top.value, 1f)
        assertTrue(steeredDebug.left > steeredCopy.right)
        openRunLogs(debugButtons[0])
        val intent = assertDebugIntent(steeredRunId)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull(intent.`package`)
    }

    @Test
    fun debugSwitchEnabledShowsLinkOnTextlessFailedAndStoppedTurnsWithProperClearance() {
        val failedRunId = "11111111-1111-4111-8111-111111111111"
        val stoppedRunId = "22222222-2222-4222-8222-222222222222"
        openDebugChat(
            expected = hasText(str(R.string.conversation_run_paused)),
            events =
                listOf(
                    promptEvent(1, "Fail this run", failedRunId),
                    terminalEvent(2, "run.failed", failedRunId),
                    promptEvent(3, "Stop this run", stoppedRunId),
                    terminalEvent(4, "run.cancelled", stoppedRunId, id = HISTORY_LAST_EVENT),
                ),
        )
        val debugButtons = compose.onAllNodes(moreButtonMatcher)
        debugButtons.assertCountEquals(2)
        val stopped = tag("conversation_stopped").bounds()
        // Reverse LazyColumn places the latest (stopped) turn's reply actions at index 0 and the
        // earlier failed turn's reply actions at index 1.
        val stoppedActions =
            compose.onAllNodes(hasTestTag("conversation_reply_actions"))[0].bounds()
        assertEquals(8.dp, stoppedActions.top - stopped.bottom)
        openRunLogs(debugButtons[0])
        assertDebugIntent(stoppedRunId)
        openRunLogs(debugButtons[1])
        assertDebugIntent(failedRunId)
    }

    private fun clickBeforeNextFrame(vararg actions: SemanticsNodeInteraction) {
        val clicks = actions.map {
            checkNotNull(it.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        }
        // Dispatch all taps before a modal window or a recomposition can intercept the next one.
        compose.runOnIdle { clicks.forEach { click -> assertTrue(click()) } }
    }

    @Test
    fun replyShareKeepsTheEntireToolbarInPlaceAndBlocksCompetingActions() {
        ConversationUsageApiFixture(app.transport)
        app.transport.interceptCommandPath(
            "/api/chat-threads/$CHAT_PERSONAL/response-feedback/$HISTORY_RUN",
            "PUT",
        ) {
            jsonResponse("""{"runId":"$HISTORY_RUN","rating":"up","reasons":[],"comment":""}""")
        }
        openDebugChat(hasContentDescription("Credit usage"))
        waitExists(moreButtonMatcher)
        val unrated = hasContentDescription("Good response") and isEnabled() and isOff()
        waitExists(unrated)
        val copy = node(copyButtonMatcher)
        val share = desc("Share reply")
        val more = node(moreButtonMatcher)
        val good = desc("Good response")
        val bad = desc("Bad response")
        val usage = desc("Credit usage")
        fun toolbarBounds() =
            listOf(copy, share, good, bad, more, usage).map(SemanticsNodeInteraction::bounds)
        val original = toolbarBounds()
        val clipboard = compose.runOnIdle {
            compose.activity.clipboardManager().apply {
                setPrimaryClip(ClipData.newPlainText(null, "previous"))
            }
        }
        clickBeforeNextFrame(share, more, usage, copy, good, bad)
        val panel = hasTestTag("conversation_share_panel")
        waitTag("conversation_share_panel")
        assertEquals(original, toolbarBounds())
        assertMissing(tag("conversation_credit_usage_panel"), text("Fork chat"))
        assertEquals("previous", compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text })
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        node(hasContentDescription("Back") and hasAnyAncestor(panel)).performClick()
        assertMissing(node(panel), tag("response_feedback_sheet"))
        node(unrated).assertIsDisplayed()
        assertEquals(original, toolbarBounds())
        more.performClick()
        text("Fork from here").performClick()
        text("Fork chat").assertIsDisplayed()
    }

    @Test
    fun usageFeedbackAndForkEachBlockOtherReplyPanelsUntilDismissed() {
        ConversationUsageApiFixture(app.transport)
        openPersonalChat(hasContentDescription("Credit usage"))
        waitExists(moreButtonMatcher)
        val downvote = hasContentDescription("Bad response") and isEnabled() and isOff()
        waitExists(downvote)
        val bad = node(downvote)
        val form = tag("response_feedback_sheet")
        val sharePanel = tag("conversation_share_panel")
        val usagePanel = tag("conversation_credit_usage_panel")
        val forkTitle = text("Fork chat")
        val share = desc("Share reply")
        val more = node(moreButtonMatcher)
        val usage = desc("Credit usage")
        clickBeforeNextFrame(usage, more, share, bad)
        text("Total credits").assertIsDisplayed()
        assertMissing(form, forkTitle, sharePanel)
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
        compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
        assertMissing(usagePanel)
        clickBeforeNextFrame(bad, more, share, usage)
        form.assertIsDisplayed()
        assertMissing(forkTitle, sharePanel, usagePanel)
        text("Cancel").performClick()
        assertMissing(form)
        more.performClick()
        clickBeforeNextFrame(text("Fork from here"), share, usage, bad)
        forkTitle.assertIsDisplayed()
        assertMissing(form, sharePanel, usagePanel)
    }

    @Test
    fun shareSelectionHidesRunDebugLinkAndDisablingDebugInSettingsRemovesItImmediately() {
        openDebugChat(hasText("Native history reply"))
        val more = node(moreButtonMatcher).assertIsDisplayed()
        // Selecting messages to share hides the reply action bar, the way to the run logs with it.
        desc("Chat actions").performClick()
        text("Share chat").performClick()
        waitExists(hasText("Select all"))
        assertMissing(tag("conversation_reply_actions"), more)
        desc("Close").performClick()
        waitExists(moreButtonMatcher)
        // Turning off _debug in Developer options -> Feature switches updates the conversation.
        desc("Back").performClick()
        waitDesc("Settings")
        compose.openChatListSettings()
        awaitAndClickText("Developer options", scroll = true)
        awaitAndClickText("Feature switches", scroll = true)
        awaitAndClickText("_debug", scroll = true)
        awaitAndClickText("Turn off")
        compose.waitUntil("Disabling _debug settles", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ready().settings.uiState.value.conversationOptions.value?.debug == false
        }
        waitExists(hasText("Default model"))
        desc("Back").performClick()
        openPersonalChat(hasText("Native history reply"))
        waitExists(moreButtonMatcher)
        more.performClick()
        text("Fork from here").assertIsDisplayed()
        assertMissing(text("View run logs"))
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkDuringProcessingAndTransitionsWithoutDuplicates() {
        val liveRunId = "44444444-4444-4444-8444-444444444444"
        val longPrompt = (1..24).joinToString("\\n") { "Processing prompt line $it" }
        val prompt = promptEvent(1, longPrompt, liveRunId)
        openDebugChat(
            expected = hasText(str(R.string.conversation_processing)),
            events = listOf(prompt),
        )
        val debugButtons = compose.onAllNodes(moreButtonMatcher)
        debugButtons.assertCountEquals(1)
        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(1)
        val viewport = tag("conversation").bounds()
        val header = tag("conversation_reply_header").bounds()
        val actions = tag("conversation_reply_actions").bounds()
        val processing = text(str(R.string.conversation_processing)).bounds()
        assertEquals(8f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (processing.top - actions.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - processing.bottom).value, 1f)
        assertBrowserUnavailableSnackbar { openRunLogs(debugButtons[0]) }
        // First streamed reply arrives: action ownership moves from activity row to reply with zero
        // duplicate action bars and keeps actions above the live activity row.
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(prompt, replyEvent(2, "First streamed reply", liveRunId)),
        )
        compose.runOnIdle { ready().chats.history.invalidate(CHAT_PERSONAL) }
        waitExists(hasText("First streamed reply"))
        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(1)
        debugButtons.assertCountEquals(1)
        debugButtons[0].assertIsDisplayed()
        node(copyButtonMatcher).assertIsDisplayed()
        assertMissing(desc("Share reply"))
        val replyActions = tag("conversation_reply_actions").bounds()
        val replying = text(str(R.string.conversation_processing)).bounds()
        assertEquals(16f, (replying.top - replyActions.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - replying.bottom).value, 1f)
        openRunLogs(debugButtons[0])
        assertDebugIntent(liveRunId)
    }

    @Test
    fun debugSwitchDisabledHidesActionBarDuringProcessingTurn() {
        val liveRunId = "55555555-5555-4555-8555-555555555555"
        val longPrompt = (1..24).joinToString("\\n") { "Working quietly line $it" }
        openDebugChat(
            expected = hasText(str(R.string.conversation_processing)),
            events = listOf(promptEvent(1, longPrompt, liveRunId)),
            debugEnabled = false,
        )
        assertMissing(tag("conversation_reply_actions"))
        val viewport = tag("conversation").bounds()
        val header = tag("conversation_reply_header").bounds()
        val processing = text(str(R.string.conversation_processing)).bounds()
        // iOS `ChatDetail`: the working avatar leads the activity line instead of sitting above it;
        // the 16dp thinking mark sits between them with 8dp gaps.
        assertEquals(
            (header.top + header.bottom).value / 2f,
            (processing.top + processing.bottom).value / 2f,
            1f,
        )
        assertEquals(32f, (processing.left - header.right).value, 1f)
        assertEquals(19f, (viewport.bottom - processing.bottom).value, 1f)
    }

    @Test
    fun debugSwitchEnabledShowsOkouHeaderOnMidHistoryEmptyRunAndOmitsSameRunSteerActions() {
        val earlierRunId = "88888888-8888-4888-8888-888888888888"
        val liveRunId = "99999999-9999-4999-8999-999999999999"
        openDebugChat(
            expected = hasText(str(R.string.conversation_processing)),
            events =
                listOf(
                    promptEvent(1, "Silent completed turn", earlierRunId),
                    terminalEvent(2, "run.completed", earlierRunId),
                    promptEvent(3, "First steered prompt", liveRunId),
                    promptEvent(4, "Second steered prompt", liveRunId),
                ),
        )
        val debugButtons = compose.onAllNodes(moreButtonMatcher)
        val headers = compose.onAllNodes(hasTestTag("conversation_reply_header"))
        val actionBars = compose.onAllNodes(hasTestTag("conversation_reply_actions"))
        debugButtons.assertCountEquals(2)
        headers.assertCountEquals(2)
        actionBars.assertCountEquals(2)
        val silentPrompt = tag("message_${eventId(1)}").bounds()
        val firstSteer = tag("message_${eventId(3)}").bounds()
        val secondSteer = tag("message_${eventId(4)}").bounds()
        // Reverse LazyColumn places the live run's header/actions at index 0 and the earlier
        // completed textless run's synthesized header/actions at index 1.
        val liveHeader = headers[0].bounds()
        val liveActions = actionBars[0].bounds()
        val earlierHeader = headers[1].bounds()
        val earlierActions = actionBars[1].bounds()
        val processing = text(str(R.string.conversation_processing)).bounds()
        assertEquals(24f, (earlierHeader.top - silentPrompt.bottom).value, 1f)
        assertEquals(8f, (earlierActions.top - earlierHeader.bottom).value, 1f)
        assertTrue(earlierActions.bottom <= firstSteer.top)
        assertTrue(liveHeader.top >= secondSteer.bottom)
        assertEquals(8f, (liveActions.top - liveHeader.bottom).value, 1f)
        assertEquals(16f, (processing.top - liveActions.bottom).value, 1f)
        openRunLogs(debugButtons[0])
        assertDebugIntent(liveRunId)
        openRunLogs(debugButtons[1])
        assertDebugIntent(earlierRunId)
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkOnPromptlessCompletedTurn() {
        val promptlessRunId = "77777777-7777-4777-8777-777777777777"
        openDebugChat(
            expected = hasTestTag("conversation_finish_mark"),
            events = listOf(terminalEvent(1, "run.completed", promptlessRunId, HISTORY_LAST_EVENT)),
        )
        val header = tag("conversation_reply_header").bounds()
        val actions = tag("conversation_reply_actions").bounds()
        val finishMark = tag("conversation_finish_mark").bounds()
        val debugButton = node(moreButtonMatcher).assertIsDisplayed()
        assertEquals(8f, (actions.top - header.bottom).value, 1f)
        assertEquals(14f, (finishMark.top - actions.bottom).value, 1f)
        openRunLogs(debugButton)
        assertDebugIntent(promptlessRunId)
    }

    @Test
    fun confirmedChatOverflowMenuOpensAuthenticatedWebViewLazilyOnClick() {
        app.inAppAuthWebSupported = true
        openPersonalChat(hasText("Native history reply"))
        assertEquals(0, app.capabilityChecks.get())
        desc("Chat actions").performClick()
        waitExists(hasText("Open browser"))
        assertEquals(0, app.capabilityChecks.get())
        // iOS keeps sharing first, then the open chat's own tools.
        listOf(
                "Share chat",
                "Manage chat",
                "Find messages",
                "Chat resources",
                "Open browser",
            )
            .map { text(it).bounds().top }
            .zipWithNext()
            .forEach { (above, below) -> assertTrue(above < below) }
        assertMissing(text("Rename"), text("Delete chat"))
        text("Open browser").performClick()
        assertEquals(1, app.capabilityChecks.get())
        assertMissing(text("Open browser"))
        val launched = shadowOf(compose.activity).nextStartedActivity
        assertNotNull(launched)
        assertEquals(AuthenticatedWebActivity::class.java.name, launched.component?.className)
        val request =
            AuthenticatedWebActivity.extractLaunchRequest(
                intent = launched,
                policy = app.authenticatedWebPolicy,
                expectedLaunchToken = app.authenticatedWebLaunchToken,
                expectedApiOrigin = BuildConfig.API_ORIGIN,
            )
        assertEquals(
            AuthenticatedWebLaunchRequest(
                url = conversationBrowserSessionUrl(CHAT_PERSONAL),
                title = "Cloud Browser",
                sessionScope =
                    AuthenticatedWebSessionScope(
                        apiOrigin = BuildConfig.API_ORIGIN,
                        userId = "user-a",
                        sessionId = "session-a",
                        workspaceId = "org-a",
                    ),
                themeMode = OkouThemeMode.SYSTEM,
                colorPalette = OkouColorPalette.DEFAULT,
            ),
            request,
        )
    }

    @Test
    fun unsupportedDeviceFallsBackToCustomTabsFromOverflowMenu() {
        app.inAppAuthWebSupported = false
        openPersonalChat(hasText("Native history reply"))
        desc("Chat actions").performClick()
        awaitAndClickText("Open browser")
        assertEquals(1, app.capabilityChecks.get())
        val launched = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertTrue(launched.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertEquals(conversationBrowserSessionUrl(CHAT_PERSONAL).toString(), launched.dataString)
    }

    @Test
    fun unavailableFallbackShowsConversationSnackbarAndRestoresKeyboardFocus() =
        compose.withKeyboardInput(recreate = true) {
            app.inAppAuthWebSupported = false
            openPersonalChat(hasText("Native history reply"))
            val chatActions = desc("Chat actions")
            chatActions.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            waitExists(hasText("Open browser"))
            compose.waitForIdle()
            withCheckedActivities(app) {
                text("Open browser").focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                val notice =
                    hasText("Couldn’t open a browser.") and
                        hasAnyAncestor(hasTestTag("conversation_feedback"))
                waitExists(notice)
                node(notice).assertIsDisplayed()
                chatActions.assertIsFocused()
            }
        }

    private fun openPersonalChat(expected: SemanticsMatcher) {
        app.fixtureReady.countDown()
        awaitAndClickText("Personal chat")
        waitExists(expected)
    }

    private fun ready() = compose.runOnIdle {
        checkNotNull(compose.activity.sessionModel().uiState.value.ready)
    }

    private fun waitForDebugState(expected: Boolean) {
        val model = ready().settings
        compose.waitUntil("Debug feature switch settles to $expected", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            app.settings.featureSwitchReads.get() > 0 &&
                model.uiState.value.conversationOptions.value?.debug == expected
        }
        compose.waitForIdle()
    }
}
