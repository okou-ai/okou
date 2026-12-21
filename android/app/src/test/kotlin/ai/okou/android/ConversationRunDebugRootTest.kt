package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.web.AuthenticatedWebActivity
import ai.okou.android.web.AuthenticatedWebLaunchRequest
import ai.okou.android.web.AuthenticatedWebSessionScope
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentDialog
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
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

@OptIn(ExperimentalTestApi::class)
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

    private val debugButtonMatcher = hasContentDescription("View run logs") and hasClickAction()
    private val copyButtonMatcher = hasContentDescription("Copy reply") and hasClickAction()

    @After
    fun closeTransport() {
        val application = app
        application.fixtureReady.countDown()
        application.transport.use { compose.activityRule.scenario.close() }
    }

    private fun promptEvent(id: String, seq: Long, text: String, run: String?) =
        historyEventWire(
            id,
            seq,
            type = "input.prompt",
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            run = run,
        )

    private fun replyEvent(id: String, seq: Long, content: String, run: String?) =
        historyEventWire(id, seq, payload = """{"content":${JsonPrimitive(content)}}""", run = run)

    private fun terminalEvent(id: String, seq: Long, type: String, run: String?) =
        historyEventWire(id, seq, type = type, payload = "null", run = run)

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

    @Test
    fun debugSwitchDisabledHidesRunDebugLink() {
        app.settings.enabledFeatureSwitches = emptyList()
        openPersonalChat(hasText("Native history reply"))
        waitForDebugState(expected = false)

        desc("Copy reply").assertIsDisplayed()
        desc("View run logs").assertDoesNotExist()
    }

    @Test
    fun debugSwitchEnabledShowsLeftmostLinkOnCompletedSteeredTurnsAndOmitsWithoutRunId() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val steeredRunId = "4c4f797d-fe54-46b2-bf18-3e997647f7d0"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(
                    "51385000-0000-4000-8000-000000000021",
                    1,
                    "First prompt",
                    steeredRunId,
                ),
                replyEvent(
                    "51385000-0000-4000-8000-000000000022",
                    2,
                    "First steered reply",
                    steeredRunId,
                ),
                promptEvent(
                    "51385000-0000-4000-8000-000000000023",
                    3,
                    "Follow-up steer",
                    steeredRunId,
                ),
                replyEvent(
                    "51385000-0000-4000-8000-000000000024",
                    4,
                    "Second steered reply",
                    steeredRunId,
                ),
                terminalEvent(
                    "51385000-0000-4000-8000-000000000025",
                    5,
                    "run.completed",
                    steeredRunId,
                ),
                replyEvent(
                    "51385000-0000-4000-8000-000000000026",
                    6,
                    "Legacy reply without run",
                    null,
                ),
            ),
        )

        openPersonalChat(hasText("Second steered reply"))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(debugButtonMatcher)
        val copyButtons = compose.onAllNodes(copyButtonMatcher)
        debugButtons.assertCountEquals(2)
        copyButtons.assertCountEquals(3)
        // Reverse LazyColumn places the newest (legacy, runId = null) row at index 0, so index 1
        // is the second steered turn carrying both View run logs and Copy reply on the same row.
        val steeredDebug = debugButtons[0].bounds()
        val steeredCopy = copyButtons[1].bounds()
        assertEquals(steeredDebug.top.value, steeredCopy.top.value, 1f)
        assertEquals(32f, (steeredCopy.left - steeredDebug.left).value, 1f)

        debugButtons[0].performClick()
        val intent = assertDebugIntent(steeredRunId)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull(intent.`package`)
    }

    @Test
    fun debugSwitchEnabledShowsLinkOnTextlessFailedAndStoppedTurnsWithProperClearance() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val failedRunId = "11111111-1111-4111-8111-111111111111"
        val stoppedRunId = "22222222-2222-4222-8222-222222222222"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(
                    "51385000-0000-4000-8000-000000000031",
                    1,
                    "Fail this run",
                    failedRunId,
                ),
                terminalEvent(
                    "51385000-0000-4000-8000-000000000032",
                    2,
                    "run.failed",
                    failedRunId,
                ),
                promptEvent(
                    "51385000-0000-4000-8000-000000000033",
                    3,
                    "Stop this run",
                    stoppedRunId,
                ),
                terminalEvent(HISTORY_LAST_EVENT, 4, "run.cancelled", stoppedRunId),
            ),
        )

        openPersonalChat(hasText(str(R.string.history_cancelled)))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(debugButtonMatcher)
        debugButtons.assertCountEquals(2)
        val stopped = tag("conversation_stopped").bounds()
        // Reverse LazyColumn places the latest (stopped) turn's reply actions at index 0 and the
        // earlier failed turn's reply actions at index 1.
        val stoppedActions =
            compose.onAllNodes(hasTestTag("conversation_reply_actions"))[0].bounds()
        assertEquals(24.dp, stopped.bottom - stopped.top)
        assertEquals(4.dp, stoppedActions.top - stopped.bottom)

        debugButtons[0].performClick()
        assertDebugIntent(stoppedRunId)
        debugButtons[1].performClick()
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
        app.settings.enabledFeatureSwitches = listOf("_debug")
        ConversationUsageApiFixture(app.transport)
        app.transport.interceptCommandPath(
            "/api/chat-threads/$CHAT_PERSONAL/response-feedback/$HISTORY_RUN",
            "PUT",
        ) {
            jsonResponse(
                """{"runId":"$HISTORY_RUN","rating":"up","reasons":[],"comment":""}""",
            )
        }
        openPersonalChat(hasContentDescription("Credit usage"))
        waitForDebugState(expected = true)
        compose.waitUntilExactlyOneExists(hasContentDescription("Fork from here"), 10_000)
        val unrated = hasContentDescription("Good response") and isEnabled() and isOff()
        compose.waitUntilExactlyOneExists(unrated, 10_000)
        val logs = compose.onNode(debugButtonMatcher)
        val copy = compose.onNode(copyButtonMatcher)
        val share = compose.onNodeWithContentDescription("Share reply")
        val fork = compose.onNodeWithContentDescription("Fork from here")
        val good = compose.onNodeWithContentDescription("Good response")
        val bad = compose.onNodeWithContentDescription("Bad response")
        val usage = compose.onNodeWithContentDescription("Credit usage")
        fun bounds() =
            listOf(logs, copy, share, fork, good, bad, usage).map { it.getUnclippedBoundsInRoot() }
        val original = bounds()
        val clipboard = compose.runOnIdle {
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java)).apply {
                setPrimaryClip(ClipData.newPlainText(null, "previous"))
            }
        }

        clickBeforeNextFrame(share, fork, usage, copy, logs, good, bad)
        val panel = hasTestTag("conversation_share_panel")
        compose.waitUntilExactlyOneExists(panel, 10_000)
        assertEquals(original, bounds())
        compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()
        compose.onNodeWithText("Fork chat").assertDoesNotExist()
        assertEquals("previous", compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text })
        assertNull(shadowOf(compose.activity).nextStartedActivity)

        compose.onNode(hasContentDescription("Back") and hasAnyAncestor(panel)).performClick()
        compose.onNode(panel).assertDoesNotExist()
        compose.onNode(unrated).assertIsDisplayed()
        compose.onNodeWithTag("response_feedback_sheet").assertDoesNotExist()
        assertEquals(original, bounds())
        fork.performClick()
        compose.onNodeWithText("Fork chat").assertIsDisplayed()
    }

    @Test
    fun usageFeedbackAndForkEachBlockOtherReplyPanelsUntilDismissed() {
        ConversationUsageApiFixture(app.transport)
        openPersonalChat(hasContentDescription("Credit usage"))
        compose.waitUntilExactlyOneExists(hasContentDescription("Fork from here"), 10_000)
        val downvote = hasContentDescription("Bad response") and isEnabled() and isOff()
        compose.waitUntilExactlyOneExists(downvote, 10_000)
        val bad = compose.onNode(downvote)
        val form = hasTestTag("response_feedback_sheet")
        val share = compose.onNodeWithContentDescription("Share reply")
        val fork = compose.onNodeWithContentDescription("Fork from here")
        val usage = compose.onNodeWithContentDescription("Credit usage")

        clickBeforeNextFrame(usage, fork, share, bad)
        compose.onNodeWithText("Total credits").assertIsDisplayed()
        compose.onNode(form).assertDoesNotExist()
        compose.onNodeWithText("Fork chat").assertDoesNotExist()
        compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
        compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()

        clickBeforeNextFrame(bad, fork, share, usage)
        compose.onNode(form).assertIsDisplayed()
        compose.onNodeWithText("Fork chat").assertDoesNotExist()
        compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
        compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(form).assertDoesNotExist()

        clickBeforeNextFrame(fork, share, usage, bad)
        compose.onNodeWithText("Fork chat").assertIsDisplayed()
        compose.onNode(form).assertDoesNotExist()
        compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
        compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()
    }

    @Test
    fun shareSelectionHidesRunDebugLinkAndDisablingDebugInSettingsRemovesItImmediately() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        openPersonalChat(hasText("Native history reply"))
        waitForDebugState(expected = true)
        desc("View run logs").assertIsDisplayed()

        // Share conversation selection hides the reply action bar including View run logs.
        desc("Chat actions").performClick()
        text("Share conversation").performClick()
        waitExists(hasText("Select all"))
        tag("conversation_reply_actions").assertDoesNotExist()
        desc("View run logs").assertDoesNotExist()
        desc("Close").performClick()
        waitDesc("View run logs")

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
        desc("View run logs").assertDoesNotExist()
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkDuringProcessingAndTransitionsWithoutDuplicates() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val liveRunId = "44444444-4444-4444-8444-444444444444"
        val longPrompt = (1..24).joinToString("\\n") { "Processing prompt line $it" }
        val prompt = promptEvent("51385000-0000-4000-8000-000000000051", 1, longPrompt, liveRunId)
        app.transport.setHistoryEvents(CHAT_PERSONAL, listOf(prompt))

        openPersonalChat(hasText(str(R.string.conversation_processing)))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(debugButtonMatcher)
        debugButtons.assertCountEquals(1)
        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(1)
        val viewport = tag("conversation").bounds()
        val header = tag("conversation_reply_header").bounds()
        val actions = tag("conversation_reply_actions").bounds()
        val processing = text(str(R.string.conversation_processing)).bounds()
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (processing.top - actions.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - processing.bottom).value, 1f)

        assertBrowserUnavailableSnackbar { debugButtons[0].performClick() }

        // First streamed reply arrives: action ownership moves from activity row to reply with zero
        // duplicate action bars and keeps actions above the live activity row.
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                prompt,
                replyEvent(
                    "51385000-0000-4000-8000-000000000052",
                    2,
                    "First streamed reply",
                    liveRunId,
                ),
            ),
        )
        compose.runOnIdle { ready().chats.history.invalidate(CHAT_PERSONAL) }
        waitExists(hasText("First streamed reply"))

        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(1)
        debugButtons.assertCountEquals(1)
        debugButtons[0].assertIsDisplayed()
        val copyButton = node(copyButtonMatcher).assertIsDisplayed()
        desc("Share reply").assertDoesNotExist()
        val replyActions = tag("conversation_reply_actions").bounds()
        val replying = text(str(R.string.conversation_replying)).bounds()
        assertEquals(16f, (replying.top - replyActions.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - replying.bottom).value, 1f)
        assertEquals(32f, (copyButton.bounds().left - debugButtons[0].bounds().left).value, 1f)

        debugButtons[0].performClick()
        assertDebugIntent(liveRunId)
    }

    @Test
    fun debugSwitchDisabledHidesActionBarDuringProcessingTurn() {
        app.settings.enabledFeatureSwitches = emptyList()
        val liveRunId = "55555555-5555-4555-8555-555555555555"
        val longPrompt = (1..24).joinToString("\\n") { "Working quietly line $it" }
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(promptEvent("51385000-0000-4000-8000-000000000061", 1, longPrompt, liveRunId)),
        )

        openPersonalChat(hasText(str(R.string.conversation_processing)))
        waitForDebugState(expected = false)

        assertMissing(tag("conversation_reply_actions"), desc("View run logs"))
        val viewport = tag("conversation").bounds()
        val header = tag("conversation_reply_header").bounds()
        val processing = text(str(R.string.conversation_processing)).bounds()
        assertEquals(20f, (processing.top - header.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - processing.bottom).value, 1f)
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkOnTextlessCompletedTurn() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val completedRunId = "66666666-6666-4666-8666-666666666666"
        val promptId = "51385000-0000-4000-8000-000000000071"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(promptId, 1, "Run silent tool", completedRunId),
                terminalEvent(HISTORY_LAST_EVENT, 2, "run.completed", completedRunId),
            ),
        )

        openPersonalChat(hasText("Run silent tool"))
        waitForDebugState(expected = true)

        val prompt = tag("message_$promptId").bounds()
        val header = tag("conversation_reply_header").bounds()
        val actions = tag("conversation_reply_actions").bounds()
        val finishMark = tag("conversation_finish_mark").bounds()
        val debugButton = node(debugButtonMatcher).assertIsDisplayed()
        assertEquals(20f, (header.top - prompt.bottom).value, 1f)
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (finishMark.top - actions.bottom).value, 1f)

        debugButton.performClick()
        assertDebugIntent(completedRunId)
    }

    @Test
    fun debugSwitchEnabledShowsOkouHeaderOnMidHistoryEmptyRunAndOmitsSameRunSteerActions() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val earlierRunId = "88888888-8888-4888-8888-888888888888"
        val liveRunId = "99999999-9999-4999-8999-999999999999"
        val silentPromptId = "51385000-0000-4000-8000-000000000081"
        val firstSteerId = "51385000-0000-4000-8000-000000000083"
        val secondSteerId = "51385000-0000-4000-8000-000000000084"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(silentPromptId, 1, "Silent completed turn", earlierRunId),
                terminalEvent(
                    "51385000-0000-4000-8000-000000000082",
                    2,
                    "run.completed",
                    earlierRunId,
                ),
                promptEvent(firstSteerId, 3, "First steered prompt", liveRunId),
                promptEvent(secondSteerId, 4, "Second steered prompt", liveRunId),
            ),
        )

        openPersonalChat(hasText(str(R.string.conversation_processing)))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(debugButtonMatcher)
        val headers = compose.onAllNodes(hasTestTag("conversation_reply_header"))
        val actionBars = compose.onAllNodes(hasTestTag("conversation_reply_actions"))
        debugButtons.assertCountEquals(2)
        headers.assertCountEquals(2)
        actionBars.assertCountEquals(2)

        val silentPrompt = tag("message_$silentPromptId").bounds()
        val firstSteer = tag("message_$firstSteerId").bounds()
        val secondSteer = tag("message_$secondSteerId").bounds()
        // Reverse LazyColumn places the live run's header/actions at index 0 and the earlier
        // completed textless run's synthesized header/actions at index 1.
        val liveHeader = headers[0].bounds()
        val liveActions = actionBars[0].bounds()
        val earlierHeader = headers[1].bounds()
        val earlierActions = actionBars[1].bounds()
        val processing = text(str(R.string.conversation_processing)).bounds()

        assertEquals(20f, (earlierHeader.top - silentPrompt.bottom).value, 1f)
        assertEquals(4f, (earlierActions.top - earlierHeader.bottom).value, 1f)
        assertTrue(earlierActions.bottom <= firstSteer.top)
        assertTrue(liveHeader.top >= secondSteer.bottom)
        assertEquals(4f, (liveActions.top - liveHeader.bottom).value, 1f)
        assertEquals(16f, (processing.top - liveActions.bottom).value, 1f)

        debugButtons[0].performClick()
        assertDebugIntent(liveRunId)
        debugButtons[1].performClick()
        assertDebugIntent(earlierRunId)
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkOnPromptlessCompletedTurn() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val promptlessRunId = "77777777-7777-4777-8777-777777777777"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(terminalEvent(HISTORY_LAST_EVENT, 1, "run.completed", promptlessRunId)),
        )

        openPersonalChat(hasTestTag("conversation_finish_mark"))
        waitForDebugState(expected = true)

        val header = tag("conversation_reply_header").bounds()
        val actions = tag("conversation_reply_actions").bounds()
        val finishMark = tag("conversation_finish_mark").bounds()
        val debugButton = node(debugButtonMatcher).assertIsDisplayed()
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (finishMark.top - actions.bottom).value, 1f)

        debugButton.performClick()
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

        val findBounds = text("Find messages").bounds()
        val resourcesBounds = text("Chat resources").bounds()
        val openBrowser = text("Open browser")
        val openBrowserBounds = openBrowser.bounds()
        val shareBounds = text("Share conversation").bounds()
        val manageBounds = text("Manage chat").bounds()
        text("Rename chat").assertDoesNotExist()
        text("Delete chat").assertDoesNotExist()
        assertTrue(findBounds.top < resourcesBounds.top)
        assertTrue(resourcesBounds.top < openBrowserBounds.top)
        assertTrue(openBrowserBounds.top < shareBounds.top)
        assertTrue(shareBounds.top < manageBounds.top)

        openBrowser.performClick()
        assertEquals(1, app.capabilityChecks.get())
        text("Open browser").assertDoesNotExist()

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

    @Test
    fun newChatOmitsOpenBrowserMenuAction() {
        app.fixtureReady.countDown()
        val newChat = hasText("New chat") and hasClickAction()
        waitExists(newChat)
        node(newChat).performClick()
        waitExists(hasText("What would you like to work on?"))

        assertMissing(desc("Chat actions"), text("Open browser"))
    }

    private fun openPersonalChat(expected: SemanticsMatcher) {
        app.fixtureReady.countDown()
        awaitAndClickText("Personal chat")
        waitExists(expected)
    }

    private fun ready() = compose.runOnIdle {
        checkNotNull(
            ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
        )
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
