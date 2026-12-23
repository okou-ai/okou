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

    private val moreButtonMatcher = hasContentDescription("More reply actions") and hasClickAction()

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

    private fun openRunLogs(more: SemanticsNodeInteraction) {
        more.performClick()
        compose.onNodeWithText("View run logs").performClick()
    }

    private fun awaitAndClickText(label: String, scroll: Boolean = false) {
        waitExists(hasText(label))
        val target = text(label)
        if (scroll) target.performScrollTo().performClick() else target.performClick()
    }

    @Test
    fun debugSwitchEnabledOffersTheRunLogsAfterEachSteeredReplyAndOmitsThemWithoutRunId() {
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

        val debugButtons = compose.onAllNodes(moreButtonMatcher)
        val copyButtons = compose.onAllNodes(copyButtonMatcher)
        debugButtons.assertCountEquals(2)
        copyButtons.assertCountEquals(3)
        // Reverse LazyColumn places the newest (legacy, runId = null) row at index 0, so index 1
        // is the second steered turn carrying both More and Copy reply on the same row.
        val steeredDebug = debugButtons[0].getUnclippedBoundsInRoot()
        val steeredCopy = copyButtons[1].getUnclippedBoundsInRoot()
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

        openPersonalChat(hasText(app.getString(R.string.conversation_run_paused)))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(moreButtonMatcher)
        debugButtons.assertCountEquals(2)
        val stopped = boundsByTag("conversation_stopped")
        // Reverse LazyColumn places the latest (stopped) turn's reply actions at index 0 and the
        // earlier failed turn's reply actions at index 1.
        val stoppedActions =
            compose
                .onAllNodes(hasTestTag("conversation_reply_actions"))[0]
                .getUnclippedBoundsInRoot()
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
        compose.waitUntilExactlyOneExists(moreButtonMatcher, 10_000)
        val unrated = hasContentDescription("Good response") and isEnabled() and isOff()
        compose.waitUntilExactlyOneExists(unrated, 10_000)
        val copy = compose.onNode(copyButtonMatcher)
        val share = compose.onNodeWithContentDescription("Share reply")
        val more = compose.onNode(moreButtonMatcher)
        val good = compose.onNodeWithContentDescription("Good response")
        val bad = compose.onNodeWithContentDescription("Bad response")
        val usage = compose.onNodeWithContentDescription("Credit usage")
        fun bounds() =
            listOf(copy, share, good, bad, more, usage).map { it.getUnclippedBoundsInRoot() }
        val original = bounds()
        val clipboard = compose.runOnIdle {
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java)).apply {
                setPrimaryClip(ClipData.newPlainText(null, "previous"))
            }
        }

        clickBeforeNextFrame(share, more, usage, copy, good, bad)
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
        more.performClick()
        compose.onNodeWithText("Fork from here").performClick()
        compose.onNodeWithText("Fork chat").assertIsDisplayed()
    }

    @Test
    fun usageFeedbackAndForkEachBlockOtherReplyPanelsUntilDismissed() {
        ConversationUsageApiFixture(app.transport)
        openPersonalChat(hasContentDescription("Credit usage"))
        compose.waitUntilExactlyOneExists(moreButtonMatcher, 10_000)
        val downvote = hasContentDescription("Bad response") and isEnabled() and isOff()
        compose.waitUntilExactlyOneExists(downvote, 10_000)
        val bad = compose.onNode(downvote)
        val form = hasTestTag("response_feedback_sheet")
        val share = compose.onNodeWithContentDescription("Share reply")
        val more = compose.onNode(moreButtonMatcher)
        val usage = compose.onNodeWithContentDescription("Credit usage")

        clickBeforeNextFrame(usage, more, share, bad)
        compose.onNodeWithText("Total credits").assertIsDisplayed()
        compose.onNode(form).assertDoesNotExist()
        compose.onNodeWithText("Fork chat").assertDoesNotExist()
        compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
        compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()

        clickBeforeNextFrame(bad, more, share, usage)
        compose.onNode(form).assertIsDisplayed()
        compose.onNodeWithText("Fork chat").assertDoesNotExist()
        compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
        compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNode(form).assertDoesNotExist()

        more.performClick()
        clickBeforeNextFrame(compose.onNodeWithText("Fork from here"), share, usage, bad)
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
        val _ = compose.onNode(moreButtonMatcher).assertIsDisplayed()

        // Share conversation selection hides the reply action bar including View run logs.
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Share chat").performClick()
        compose.waitUntilExactlyOneExists(hasText("Select all"), 10_000)
        compose.onNodeWithTag("conversation_reply_actions").assertDoesNotExist()
        compose.onNode(moreButtonMatcher).assertDoesNotExist()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitUntilExactlyOneExists(moreButtonMatcher, 10_000)

        // Turning off _debug in Developer options -> Feature switches updates the conversation.
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        awaitAndClickText("Developer options", scroll = true)
        awaitAndClickText("Feature switches", scroll = true)
        awaitAndClickText("_debug", scroll = true)
        awaitAndClickText("Turn off")
        compose.waitUntil("Disabling _debug settles", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            settingsModel().uiState.value.conversationOptions.value?.debug == false
        }
        compose.waitUntilExactlyOneExists(hasText("Default model"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        openPersonalChat(hasText("Native history reply"))
        compose.waitUntilExactlyOneExists(moreButtonMatcher, 10_000)
        compose.onNode(moreButtonMatcher).performClick()
        compose.onNodeWithText("View run logs").assertDoesNotExist()
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkDuringProcessingAndTransitionsWithoutDuplicates() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val liveRunId = "44444444-4444-4444-8444-444444444444"
        val longPrompt = (1..24).joinToString("\\n") { "Processing prompt line $it" }
        val prompt = promptEvent("51385000-0000-4000-8000-000000000051", 1, longPrompt, liveRunId)
        app.transport.setHistoryEvents(CHAT_PERSONAL, listOf(prompt))

        openPersonalChat(hasText(app.getString(R.string.conversation_processing)))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(moreButtonMatcher)
        debugButtons.assertCountEquals(1)
        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(1)
        val viewport = boundsByTag("conversation")
        val header = boundsByTag("conversation_reply_header")
        val actions = boundsByTag("conversation_reply_actions")
        val processing =
            compose
                .onNodeWithText(app.getString(R.string.conversation_processing))
                .getUnclippedBoundsInRoot()
        assertEquals(8f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (processing.top - actions.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - processing.bottom).value, 1f)

        assertBrowserUnavailableSnackbar { openRunLogs(debugButtons[0]) }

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
        compose.runOnIdle { historyModel().invalidate(CHAT_PERSONAL) }
        compose.waitUntilExactlyOneExists(hasText("First streamed reply"), 10_000)

        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(1)
        debugButtons.assertCountEquals(1)
        debugButtons[0].assertIsDisplayed()
        val copyButton = compose.onNode(copyButtonMatcher)
        copyButton.assertIsDisplayed()
        compose.onNodeWithContentDescription("Share reply").assertDoesNotExist()
        val replyActions = boundsByTag("conversation_reply_actions")
        val replying =
            compose
                .onNodeWithText(app.getString(R.string.conversation_processing))
                .getUnclippedBoundsInRoot()
        assertEquals(16f, (replying.top - replyActions.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - replying.bottom).value, 1f)

        openRunLogs(debugButtons[0])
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

        openPersonalChat(hasText(app.getString(R.string.conversation_processing)))
        waitForDebugState(expected = false)

        compose.onNodeWithTag("conversation_reply_actions").assertDoesNotExist()
        val viewport = boundsByTag("conversation")
        val header = boundsByTag("conversation_reply_header")
        val processing =
            compose
                .onNodeWithText(app.getString(R.string.conversation_processing))
                .getUnclippedBoundsInRoot()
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

        val debugButtons = compose.onAllNodes(moreButtonMatcher)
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
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val promptlessRunId = "77777777-7777-4777-8777-777777777777"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(terminalEvent(HISTORY_LAST_EVENT, 1, "run.completed", promptlessRunId)),
        )

        openPersonalChat(hasTestTag("conversation_finish_mark"))
        waitForDebugState(expected = true)

        val header = boundsByTag("conversation_reply_header")
        val actions = boundsByTag("conversation_reply_actions")
        val finishMark = boundsByTag("conversation_finish_mark")
        val debugButton = compose.onNode(moreButtonMatcher)
        debugButton.assertIsDisplayed()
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

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Open browser"), 10_000)
        assertEquals(0, app.capabilityChecks.get())

        val findBounds = compose.onNodeWithText("Find messages").getUnclippedBoundsInRoot()
        val resourcesBounds = compose.onNodeWithText("Chat resources").getUnclippedBoundsInRoot()
        val openBrowser = compose.onNodeWithText("Open browser")
        val openBrowserBounds = openBrowser.getUnclippedBoundsInRoot()
        val shareBounds = compose.onNodeWithText("Share chat").getUnclippedBoundsInRoot()
        // iOS keeps sharing first, then the open chat's own tools.
        assertTrue(shareBounds.top < findBounds.top)
        assertTrue(findBounds.top < resourcesBounds.top)
        assertTrue(resourcesBounds.top < openBrowserBounds.top)

        openBrowser.performClick()
        assertEquals(1, app.capabilityChecks.get())
        compose.onNodeWithText("Open browser").assertDoesNotExist()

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

    private fun boundsByTag(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun historyModel() = compose.runOnIdle {
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.chats,
            )
            .history
    }

    private fun settingsModel() = compose.runOnIdle {
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
            .settings
    }
}
