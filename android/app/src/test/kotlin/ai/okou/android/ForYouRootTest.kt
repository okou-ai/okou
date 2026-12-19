package ai.okou.android

import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.foryou.ForYouCard
import ai.okou.android.foryou.ForYouService
import android.graphics.Insets
import android.net.Uri
import android.os.Looper
import android.view.WindowInsets
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class ForYouRootApplication : TestOkouApplication() {
    internal val feed = ForYouApiFixture()
    internal val proactive = ProactiveSettingsApiFixture(feed.composer.chats)
    internal val summaryRequested = CountDownLatch(1)
    internal val releaseSummary = CountDownLatch(1)
    @Volatile internal var afterSourceResponse: suspend (ChatThreadMetadata?) -> Unit = {}

    override fun onCreate() {
        feed.beforeSummary = {
            summaryRequested.countDown()
            releaseSummary.await()
        }
        chatService = feed.composer.service
        composerService = feed.composer.service
        proactivePreferencesService = feed.composer.service.proactivePreferences
        forYouService =
            object : ForYouService by feed.service {
                override suspend fun source(id: String) =
                    feed.service.source(id).also { afterSourceResponse(it) }
            }
        journalStore =
            ComposerJournalStore(this, noBackupFilesDir.resolve("feed-${UUID.randomUUID()}"))
        super.onCreate()
    }

    internal fun close(
        compose: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>,
    ) {
        releaseSummary.countDown()
        feed.use {
            try {
                val jobs =
                    compose.activityRule.scenario.use {
                        compose.runOnIdle {
                            ViewModelProvider(compose.activity)[SessionModel::class.java]
                                .uiState
                                .value
                                .ready
                                ?.let { ready ->
                                    listOfNotNull(
                                        ready.chats.viewModelScope.coroutineContext[Job],
                                        ready.composer.viewModelScope.coroutineContext[Job],
                                        ready.forYou?.viewModelScope?.coroutineContext?.get(Job),
                                    )
                                }
                                .orEmpty()
                        }
                    }
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    jobs.all { it.isCompleted }
                }
            } finally {
                runBlocking { checkNotNull(journalStore).close() }
            }
        }
    }
}

abstract class ForYouRootFixture {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    protected val application
        get() = RuntimeEnvironment.getApplication() as ForYouRootApplication

    internal val feed
        get() = application.feed

    @After fun close() = application.close(compose)

    protected fun openFeed(expectedTitle: String = FIRST_SUGGESTION_TITLE) {
        application.releaseSummary.countDown()
        compose.waitUntil(10_000) {
            compose.onNodeWithTag("for_you_entry").fetchSemanticsNodeOrNull() != null
        }
        compose.onNodeWithTag("for_you_entry").performClick()
        awaitText(expectedTitle)
    }

    protected fun label(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    protected fun awaitDestination(name: String) {
        val editor =
            compose.onNodeWithContentDescription(
                label(R.string.composer_project_destination, label(R.string.for_you_note), name),
            )
        compose.waitUntil(10_000) { editor.fetchSemanticsNodeOrNull() != null }
        editor.assertIsDisplayed()
        compose
            .onNodeWithTag("composer_destination")
            .assertIsDisplayed()
            .assertHasNoClickAction()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
    }

    protected fun awaitText(text: String) {
        compose.waitUntil(10_000) {
            compose.onNodeWithText(text).fetchSemanticsNodeOrNull() != null
        }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    protected fun SemanticsNodeInteraction.fetchSemanticsNodeOrNull() =
        try {
            fetchSemanticsNode()
        } catch (_: AssertionError) {
            null
        }

    protected fun assertNoSnackbar() {
        compose
            .onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion),
                useUnmergedTree = true,
            )
            .assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatListFilterHeaderParityRootTest : ForYouRootFixture() {
    @Test
    fun switchingFiltersKeepsHeaderHeightAndFirstRowPositionUnchanged() {
        application.releaseSummary.countDown()
        val forYou = awaitForYouEntry()
        val inboxProject = awaitProjectBounds()
        assertEquals(56.dp, forYou.bottom - forYou.top)
        assertEquals(0.dp, inboxProject.top - forYou.bottom)

        selectFilter(R.string.chat_unread)
        val unreadHeader = filterHeadingRowBounds()
        val unreadProject = awaitProjectBounds()
        assertEquals(forYou.top, unreadHeader.top)
        assertEquals(forYou.bottom, unreadHeader.bottom)
        assertEquals(inboxProject.top, unreadProject.top)
        assertEquals(0.dp, unreadProject.top - unreadHeader.bottom)

        selectFilter(R.string.chat_archived)
        val archivedHeader = filterHeadingRowBounds()
        assertEquals(forYou.top, archivedHeader.top)
        assertEquals(forYou.bottom, archivedHeader.bottom)

        selectFilter(R.string.chat_muted)
        val mutedHeader = filterHeadingRowBounds()
        assertEquals(forYou.top, mutedHeader.top)
        assertEquals(forYou.bottom, mutedHeader.bottom)

        compose.onNodeWithText(label(R.string.chat_back_to_inbox)).performClick()
        val restoredForYou = awaitForYouEntry()
        val restoredProject = awaitProjectBounds()
        assertEquals(forYou, restoredForYou)
        assertEquals(inboxProject.top, restoredProject.top)
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h800dp")
    fun singleLineScaledFilterHeaderMatchesForYouHeightAtLargeFontScale() {
        val fontScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            application.releaseSummary.countDown()
            val forYou = awaitForYouEntry()
            val inboxProject = awaitProjectBounds()
            assertTrue(
                "Expected a scaled For You row at 2x font scale: $forYou",
                forYou.bottom - forYou.top > 56.dp,
            )
            assertEquals(0.dp, inboxProject.top - forYou.bottom)

            selectFilter(R.string.chat_unread)
            val unreadHeader = filterHeadingRowBounds()
            val unreadProject = awaitProjectBounds()
            val actionLayouts = mutableListOf<TextLayoutResult>()
            val backLabel = label(R.string.chat_back_to_inbox)
            val backToInbox = compose.onNodeWithText(backLabel, useUnmergedTree = true)
            backToInbox.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(actionLayouts))
            }
            assertEquals(1, actionLayouts.single().lineCount)
            assertEquals(forYou.top, unreadHeader.top)
            assertEquals(forYou.bottom, unreadHeader.bottom)
            assertEquals(inboxProject.top, unreadProject.top)
        } finally {
            RuntimeEnvironment.setFontScale(fontScale)
        }
    }

    private fun awaitForYouEntry(): DpRect {
        val entry = compose.onNodeWithTag("for_you_entry")
        compose.waitUntil(10_000) { entry.fetchSemanticsNodeOrNull() != null }
        return entry.assertIsDisplayed().getUnclippedBoundsInRoot()
    }

    private fun awaitProjectBounds(): DpRect {
        awaitText("Research")
        return compose.onNodeWithText("Research").assertIsDisplayed().getUnclippedBoundsInRoot()
    }

    private fun selectFilter(labelId: Int) {
        compose.onNodeWithContentDescription(label(R.string.chat_filter)).performClick()
        compose.onNodeWithText(label(labelId)).performClick()
    }

    private fun filterHeadingRowBounds(): DpRect {
        val row = compose.onNodeWithTag("chat_filter_heading_row")
        return row.assertIsDisplayed().getUnclippedBoundsInRoot()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouSourceRefreshTest : ForYouRootFixture() {
    @Test
    fun savingSystemUpdatesRefreshesUnreadAndKeepsTheDeliveredCard() {
        val transport = feed.composer.chats
        val proactive = application.proactive
        val previous = transport.commandResponse
        transport.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/feed/summary" && !proactive.systemUpdates)
                jsonResponse("""{"unreadCount":2,"hasUnread":true}""")
            else previous(request)
        }
        application.releaseSummary.countDown()
        awaitUnread("3 unread cards")

        compose.openChatListSettings()
        compose
            .onNodeWithText(label(SettingsR.string.settings_proactive_services))
            .performScrollTo()
            .performClick()
        val systemUpdates = compose.onNodeWithText(label(SettingsR.string.settings_system_updates))
        compose.waitUntil(10_000) { systemUpdates.fetchSemanticsNodeOrNull() != null }
        systemUpdates.performScrollTo().performClick()
        compose.onNodeWithContentDescription(label(UiR.string.back)).performClick()
        compose.onNodeWithContentDescription(label(UiR.string.back)).performClick()
        awaitUnread("2 unread cards")

        openFeed()
        repeat(2) {
            compose.onNodeWithContentDescription(label(R.string.for_you_next)).performClick()
        }
        awaitText(label(R.string.for_you_automation_paused, "Interview summary"))
    }

    private fun awaitUnread(description: String) {
        val entry = compose.onNodeWithTag("for_you_entry")
        compose.waitUntil(10_000) {
            entry.fetchSemanticsNodeOrNull()?.config?.getOrElse(
                SemanticsProperties.StateDescription,
            ) {
                ""
            } == description
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouPredictiveBackRootTest : ForYouRootFixture() {
    @Test
    fun sourceConversationReturnsToTheForYouCardBeforeTheList() {
        openFeed()
        compose
            .onNodeWithText(label(R.string.for_you_source), substring = true)
            .performScrollTo()
            .performClick()
        val conversation = compose.onNodeWithTag("conversation")
        compose.waitUntil(10_000) { conversation.fetchSemanticsNodeOrNull() != null }
        val back = PredictiveBackGesture(compose)
        back.assertSlides(conversation)
        back.commit()
        awaitText(FIRST_SUGGESTION_TITLE)
        conversation.assertDoesNotExist()
    }

    @Test
    fun sourceReturnRestoresSourceButtonFocusAfterPredictiveBackCommit() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openFeed()
            val source = compose.onNodeWithText(label(R.string.for_you_source), substring = true)
            source.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
            source.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            val conversation = compose.onNodeWithTag("conversation")
            compose.waitUntil(10_000) { conversation.fetchSemanticsNodeOrNull() != null }

            val back = PredictiveBackGesture(compose)
            back.start()
            back.cancel()
            conversation.assertIsDisplayed()

            back.start()
            back.commit()
            awaitText(FIRST_SUGGESTION_TITLE)
            compose
                .onNodeWithText(label(R.string.for_you_source), substring = true)
                .assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideForYouStaysStillUntilBackReleases() {
        openFeed()
        val title = compose.onNodeWithText(FIRST_SUGGESTION_TITLE)
        val bounds = title.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, title.getUnclippedBoundsInRoot())
        back.commit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        title.assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouRootTest : ForYouRootFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun inboxOpensWhileSummaryIsPendingAndCountFollowsVisibleCards() {
        val fixture = feed
        compose.waitUntil(10_000) { application.summaryRequested.count == 0L }
        awaitText("Personal chat")
        awaitText("Research")
        val entry = compose.onNodeWithTag("for_you_entry").getUnclippedBoundsInRoot()
        val project = compose.onNodeWithText("Research").getUnclippedBoundsInRoot()
        assertEquals(0.dp, project.top - entry.bottom)
        compose
            .onNodeWithTag("for_you_entry")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        assertEquals(0, fixture.listVisits)
        assertTrue(fixture.reads.isEmpty())
        application.releaseSummary.countDown()
        compose.waitUntil(10_000) {
            compose.onNodeWithTag("for_you_entry").fetchSemanticsNodeOrNull()?.config?.getOrElse(
                SemanticsProperties.StateDescription,
            ) {
                ""
            } == "3 unread cards"
        }
        val entryBounds = compose.onNodeWithTag("for_you_entry").getUnclippedBoundsInRoot()
        compose.onNodeWithTag("for_you_entry").performClick()
        awaitText(FIRST_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION) }
        val cards = compose.onNodeWithTag("for_you_card_pager")
        cards.performTouchInput {
            swipe(center, center - Offset(width * .15f, 0f), durationMillis = 500)
        }
        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).assertIsDisplayed()
        assertEquals(listOf(FIRST_SUGGESTION), fixture.reads)
        val feedback = compose.onNodeWithText(label(R.string.for_you_feedback))
        val titleBefore =
            compose.onNodeWithText(FIRST_SUGGESTION_TITLE).getUnclippedBoundsInRoot().top
        cards.performTouchInput { swipeUp() }
        feedback.assertIsDisplayed()
        val feedbackTop = feedback.getUnclippedBoundsInRoot().top
        assertTrue(
            compose.onNodeWithText(FIRST_SUGGESTION_TITLE).getUnclippedBoundsInRoot().top <
                titleBefore,
        )
        cards.performTouchInput { swipeLeft() }
        awaitText(NEXT_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION, NEXT_SUGGESTION) }
        compose.onNodeWithContentDescription(label(R.string.for_you_previous)).performClick()
        feedback.assertIsDisplayed()
        assertEquals(feedbackTop, feedback.getUnclippedBoundsInRoot().top)
        compose.onNodeWithContentDescription(label(R.string.for_you_next)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION, NEXT_SUGGESTION) }
        compose.onNodeWithContentDescription(label(UiR.string.back)).performClick()
        compose.waitUntil(10_000) {
            compose.onNodeWithTag("for_you_entry").fetchSemanticsNodeOrNull()?.config?.getOrElse(
                SemanticsProperties.StateDescription,
            ) {
                ""
            } == "1 unread card"
        }
        assertEquals(entryBounds, compose.onNodeWithTag("for_you_entry").getUnclippedBoundsInRoot())
        compose
            .onNodeWithTag("for_you_entry")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1 unread card"),
            )
            .performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(listOf(FIRST_SUGGESTION, NEXT_SUGGESTION), fixture.reads)
    }

    @Test
    @Config(qualifiers = "en-rUS-w260dp-h800dp")
    fun purchasedCreditReminderKeepsItsDeckPositionAndCanBeAcknowledged() {
        feed.creditReminderDays = 1
        openFeed()
        compose.onNodeWithContentDescription(label(R.string.for_you_next)).performClick()
        awaitText(label(R.string.for_you_credit_expiry_last_day))
        compose.onNodeWithText(label(R.string.for_you_enable)).assertDoesNotExist()
        compose.waitUntil(10_000) { EXPIRING_CREDITS in feed.reads }
        val next = compose.onNodeWithContentDescription(label(R.string.for_you_next))
        val pagerBounds = next.getUnclippedBoundsInRoot()
        val acknowledge = compose.onNodeWithText(label(R.string.for_you_credit_expiry_acknowledge))
        acknowledge.performScrollTo().assertIsDisplayed()
        val tap = acknowledge.fetchSemanticsNode().boundsInRoot.center
        val root = compose.onRoot()
        root.performTouchInput { click(tap) }
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(listOf(EXPIRING_CREDITS), feed.dismissals)
        assertNoSnackbar()
        assertEquals(pagerBounds, next.getUnclippedBoundsInRoot())
        compose.waitUntil(10_000) {
            next.fetchSemanticsNodeOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
        }
        root.performTouchInput { click(tap) }
        compose.onNodeWithTag("for_you_card_title").assertTextContains(NEXT_SUGGESTION_TITLE)
        compose.onNodeWithText(label(R.string.for_you_feedback)).performScrollTo()
        assertActionSpacing(
            R.string.for_you_write,
            R.string.for_you_later,
            R.string.for_you_feedback,
        )
        next.performClick()
        awaitText(label(R.string.for_you_automation_paused, "Interview summary"))
        assertActionSpacing(R.string.for_you_enable, R.string.for_you_dismiss_reminder)
        feed.failDismiss = true
        val dismissReminder = compose.onNodeWithText(label(R.string.for_you_dismiss_reminder))
        dismissReminder.performClick()
        awaitText(label(R.string.for_you_action_failed))
        compose.onNodeWithText(label(R.string.retry)).assertDoesNotExist()
        feed.failDismiss = false
        dismissReminder.assertIsEnabled().performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(
            listOf(EXPIRING_CREDITS, PAUSED_AUTOMATION, PAUSED_AUTOMATION),
            feed.dismissals,
        )
        assertTrue(feed.consumes.isEmpty())
        assertTrue(feed.feedback.isEmpty())
        assertTrue(feed.composer.inputs.isEmpty())
    }

    private fun assertActionSpacing(vararg actions: Int) {
        val bounds = actions.map { id ->
            compose
                .onNodeWithText(label(id))
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .touchBoundsInRoot
        }
        val rows = bounds.groupBy { it.top }.values.toList()
        assertTrue(rows.size > 1)
        val gap = with(compose.density) { 8.dp.toPx() }
        for ((upper, lower) in rows.zipWithNext()) {
            assertEquals(gap, lower.first().top - upper.maxOf { it.bottom })
        }
        rows.forEach { row ->
            for ((left, right) in row.zipWithNext()) assertEquals(gap, right.left - left.right)
        }
    }

    @Test
    fun reopeningForYouUsesThePendingReadDeadline() {
        application.releaseSummary.countDown()
        val fixture = feed
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.beforeCards = {
            requested.countDown()
            release.await()
        }
        val entry = compose.onNodeWithTag("for_you_entry")
        val skeleton = compose.onNodeWithContentDescription(label(R.string.for_you_loading))
        try {
            compose.waitUntil(10_000) { entry.fetchSemanticsNodeOrNull() != null }
            entry.performClick()
            compose.waitUntil(10_000) { requested.count == 0L }
            val startedAt = compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                val state = checkNotNull(session.uiState.value.ready?.forYou).state.value
                checkNotNull(state.initialReadStartedAt)
            }
            compose.onNodeWithContentDescription(label(UiR.string.back)).performClick()
            entry.assertIsDisplayed()
            skeleton.assertDoesNotExist()

            // The read's monotonic clock advances independently of the test clocks.
            val deadline = startedAt + ContentReadFeedbackDelayMillis.milliseconds
            compose.waitUntil(10_000) { deadline.hasPassedNow() }
            compose.mainClock.autoAdvance = false
            entry.performClick()
            // Keep the reentry window shorter than a fresh skeleton delay.
            compose.mainClock.advanceTimeBy(128)
            skeleton.assertIsDisplayed()
            assertEquals(1, fixture.listVisits)
        } finally {
            release.countDown()
            compose.mainClock.autoAdvance = true
        }
        awaitText(FIRST_SUGGESTION_TITLE)
        skeleton.assertDoesNotExist()
    }

    @Test
    fun aClickRetainedFromThePreviousCardCannotSubmitFeedbackForTheCurrentCard() {
        openFeed()
        val later = compose.onNodeWithText(label(R.string.for_you_later)).performScrollTo()
        val staleClick =
            checkNotNull(later.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val next = compose.onNodeWithContentDescription(label(R.string.for_you_next))
        val nextClick =
            checkNotNull(next.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        // Both actions arrive before recomposition can update the click targets.
        compose.runOnIdle {
            assertTrue(nextClick())
            assertTrue(staleClick())
        }
        awaitText(NEXT_SUGGESTION_TITLE)

        compose.onNodeWithText(label(R.string.for_you_feedback)).performScrollTo().performClick()
        compose
            .onNodeWithText(label(R.string.for_you_feedback_done))
            .performScrollTo()
            .performClick()
        awaitText(label(R.string.for_you_automation_paused, "Interview summary"))
        assertNoSnackbar()
        val feedback = feed.feedback.single()
        assertEquals("already_done", feedback.getValue("kind").jsonPrimitive.content)
        assertEquals(
            NEXT_SUGGESTION,
            feedback.getValue("snapshot").jsonObject.getValue("id").jsonPrimitive.content,
        )
    }

    @Test
    fun failedFeedbackRestartsTheRefreshInterruptedByTheAction() {
        openFeed()
        val fixture = feed
        val refreshFailure = label(R.string.for_you_read_failed)
        fixture.cardsFailureStatus = 400
        reloadFeed()
        awaitText(refreshFailure)
        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).assertExists()

        val refreshedTitle = "Updated interview next steps"
        fixture.firstSuggestionTitle = refreshedTitle
        fixture.cardsFailureStatus = null
        reloadFeed()
        awaitText(refreshedTitle)
        compose.onNodeWithText(refreshFailure).assertDoesNotExist()

        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        fixture.beforeCards = {
            refreshStarted.countDown()
            releaseRefresh.await()
        }
        try {
            compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                checkNotNull(session.uiState.value.ready?.forYou).load()
            }
            compose.waitUntil(10_000) { refreshStarted.count == 0L }
            fixture.empty = true
            fixture.failFeedback = true
            compose.onNodeWithText(label(R.string.for_you_later)).performScrollTo().performClick()
            compose.waitUntil(10_000) { fixture.feedback.isNotEmpty() }
        } finally {
            releaseRefresh.countDown()
        }
        awaitText(label(R.string.for_you_empty))
    }

    @Test
    fun aLateSourceReadCannotRestoreAConfirmedRemovedChat() {
        val earlierLookup = CompletableDeferred<Job>()
        val releaseEarlierLookup = CompletableDeferred<Unit>()
        application.afterSourceResponse = { source ->
            if (source != null && earlierLookup.complete(currentCoroutineContext().job)) {
                releaseEarlierLookup.await()
            }
        }
        val source = compose.onNodeWithText(label(R.string.for_you_source), substring = true)
        try {
            openFeed()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                earlierLookup.isCompleted
            }
            feed.missingSource = true
            source.performScrollTo().performClick()
            awaitText(label(R.string.for_you_chat_failed))
            compose.onNodeWithText(label(R.string.retry)).assertDoesNotExist()
            source.assertDoesNotExist()
            compose.onNodeWithText("Continue in the original chat").assertDoesNotExist()
        } finally {
            releaseEarlierLookup.complete(Unit)
        }

        val earlierJob = runBlocking { earlierLookup.await() }
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            earlierJob.isCompleted
        }
        source.assertDoesNotExist()
        compose.onNodeWithText("Start a new chat and send").assertExists()
    }

    @Test
    fun deletedCustomTargetCreatesAChatAndKeepsTheWorkspaceDraft() {
        val fixture = feed
        val path = "/api/chat-drafts/composer"
        val workspaceDraft = ai.okou.android.chat.plainDraftDocument("Keep these notes")
        fixture.composer.drafts[path] = workspaceDraft
        openFeed()
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination("Personal chat")
        compose.onNodeWithTag("message_input").performTextInput(SUGGESTION_NOTE)
        fixture.missingSource = true
        compose.onNodeWithContentDescription(label(R.string.composer_send)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val thread = fixture.composer.created.single().getValue("clientThreadId")
        assertEquals(thread, fixture.composer.inputs.values.single()["threadId"])
        assertEquals(workspaceDraft, fixture.composer.drafts[path])
    }

    @Test
    fun feedbackRestoresFocusAndReusesReceiptIdAfterFailure() = withHardwareKeyboard {
        val fixture = feed
        fixture.failFeedback = true
        openFeed()
        val feedback = compose.onNodeWithText(label(R.string.for_you_feedback))
        feedback.performScrollTo().pressEnter()
        awaitText(label(R.string.for_you_feedback_title))
        compose.onNodeWithText(label(UiR.string.settings_cancel)).assertIsDisplayed().pressEnter()
        feedback.assertIsFocused()
        // The title can remain above the viewport when the trigger was scrolled into view.
        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).assertExists()
        assertTrue(fixture.feedback.isEmpty())
        feedback.performKeyInput { pressKey(Key.Enter) }
        val cancelButton = compose.onNodeWithText(label(UiR.string.settings_cancel))
        val cancelBounds = cancelButton.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose
            .onNodeWithText(label(R.string.for_you_feedback_done))
            .performScrollTo()
            .performClick()
        awaitText(label(R.string.for_you_action_failed))
        assertEquals(cancelBounds, cancelButton.getUnclippedBoundsInRoot())
        fixture.cardsFailureStatus = 400
        reloadFeed()
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                session.uiState.value.ready?.forYou?.state?.value?.refreshFailure != null
            }
        }
        compose.onNodeWithText(label(R.string.for_you_action_failed)).assertIsDisplayed()

        val refreshedTitle = "Prepare the updated research plan"
        val releaseRefresh = CountDownLatch(1)
        fixture.beforeCards = { releaseRefresh.await() }
        fixture.nextSuggestionTitle = refreshedTitle
        fixture.cardsFailureStatus = null
        fixture.failFeedback = false
        try {
            compose.onNodeWithText(label(R.string.retry)).assertDoesNotExist()
            compose
                .onNodeWithText(label(R.string.for_you_feedback_done))
                .performScrollTo()
                .assertIsDisplayed()
                .pressEnter()
            awaitText(NEXT_SUGGESTION_TITLE)
        } finally {
            releaseRefresh.countDown()
        }

        // The cached next card can appear before the recovery refresh clears its failure.
        awaitText(refreshedTitle)
        assertNoSnackbar()
        assertEquals(2, fixture.feedback.size)
        assertEquals(fixture.feedback[0], fixture.feedback[1])
        assertNotNull(fixture.feedback[0]["snapshot"])
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h470dp")
    fun theDirectionEditorStaysVisibleWhenTheImeFillsAShortWindow() {
        assertDirectionEditorAvoidsTallIme()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h490dp")
    fun theDirectionEditorStaysVisibleWhenTheImeLeavesLittleSpaceInARegularWindow() {
        assertDirectionEditorAvoidsTallIme(withAttachment = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w920dp-h490dp")
    fun theDirectionEditorReclaimsTheDetailToolbarSpaceInATwoPaneWindow() {
        assertDirectionEditorAvoidsTallIme(keepListPane = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h470dp")
    fun theLargeDirectionDestinationStaysBelowTheStatusBarWithTheImeOpen() {
        val fontScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            assertDirectionEditorAvoidsTallIme()
        } finally {
            RuntimeEnvironment.setFontScale(fontScale)
        }
    }

    private fun assertDirectionEditorAvoidsTallIme(
        keepListPane: Boolean = false,
        withAttachment: Boolean = false,
    ) {
        openFeed()
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination("Personal chat")
        val toolbar = compose.onNodeWithContentDescription(label(UiR.string.back))
        val input = compose.onNodeWithTag("message_input")
        val close = compose.onNodeWithContentDescription(label(R.string.for_you_hide_editor))
        toolbar.assertIsDisplayed()
        val attachment =
            if (withAttachment) {
                input.performTextInput(SUGGESTION_NOTE)
                addUnreadableDirectionAttachment()
            } else null

        val statusHeight = with(compose.density) { 24.dp.roundToPx() }
        fun setImeHeight(height: Dp) {
            val statusBars = WindowInsets.Type.statusBars()
            val ime = WindowInsets.Type.ime()
            val keyboardHeight = with(compose.density) { height.roundToPx() }
            compose.runOnIdle {
                val insets =
                    WindowInsets.Builder()
                        .setInsets(statusBars, Insets.of(0, statusHeight, 0, 0))
                        .setVisible(statusBars, true)
                        .setInsets(ime, Insets.of(0, 0, 0, keyboardHeight))
                        .setVisible(ime, keyboardHeight > 0)
                        .build()
                compose.activity.window.decorView.dispatchApplyWindowInsets(insets)
            }
        }

        setImeHeight(344.dp)
        input.assertIsDisplayed()
        toolbar.assertDoesNotExist()
        awaitDestination("Personal chat")
        val destination = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        val destinationBounds = destination.getUnclippedBoundsInRoot()
        val inputCard = compose.onNodeWithTag("chat_input_card").getUnclippedBoundsInRoot()
        assertTrue(
            "Destination crosses the status bar: $destinationBounds",
            destinationBounds.top >= 24.dp,
        )
        assertEquals(6f, (inputCard.top - destinationBounds.bottom).value, 1f)
        close.assertIsDisplayed()
        if (keepListPane) compose.onNodeWithTag("workspace_search_entry").assertIsDisplayed()

        if (attachment != null) {
            compose
                .onNodeWithContentDescription(label(R.string.chat_attachment_count, 1))
                .assertIsDisplayed()
                .performClick()
            attachment.assertIsDisplayed()
        }
        setImeHeight(0.dp)
        if (attachment != null) {
            attachment.assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_attachment_done)).performClick()
            attachment.assertIsDisplayed()
            input.assertTextContains(SUGGESTION_NOTE)
        }
        toolbar.assertIsDisplayed()
        input.assertIsDisplayed()
        if (attachment != null) {
            setImeHeight(250.dp)
            toolbar.assertIsDisplayed()
            awaitDestination("Personal chat")
            val visibleDestination = destination.getUnclippedBoundsInRoot()
            val visibleCard =
                compose.onNodeWithTag("chat_input_card").fetchSemanticsNode().boundsInRoot
            val visibleCardTop = with(compose.density) { visibleCard.top.toDp() }
            assertTrue(
                "Destination overlaps the visible toolbar: $visibleDestination",
                visibleDestination.top >= toolbar.getUnclippedBoundsInRoot().bottom,
            )
            assertEquals(6f, (visibleCardTop - visibleDestination.bottom).value, 1f)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun skippedDirectionAttachmentStaysRemovedAfterRejectionAndResend() {
        openFeed()
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination("Personal chat")
        compose.onNodeWithTag("message_input").performTextInput(SUGGESTION_NOTE)

        val attachment = addUnreadableDirectionAttachment().assertIsEnabled()
        val submitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        feed.composer.rejectSend = true
        feed.composer.beforeSendReturn = {
            submitted.countDown()
            release.await()
        }
        try {
            compose.onNodeWithContentDescription(label(R.string.composer_send)).performClick()
            awaitText(label(R.string.composer_skip_attachments_title))
            compose.onNodeWithText(label(R.string.composer_skip_attachments_send)).performClick()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                submitted.count == 0L
            }
            attachment.assertDoesNotExist()
        } finally {
            release.countDown()
        }

        awaitText(label(R.string.composer_first_send_rejected))
        compose.onNodeWithTag("message_input").assertTextContains(SUGGESTION_NOTE)
        attachment.assertDoesNotExist()
        assertTrue(feed.composer.inputs.isEmpty())

        feed.composer.rejectSend = false
        compose.onNodeWithContentDescription(label(R.string.composer_send)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(2, feed.composer.requests.count { it.path == "/api/chat/events" })
        val send = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, send.getValue("threadId").jsonPrimitive.content)
        val parts = send.getValue("userMessage").jsonObject.getValue("parts").jsonArray
        assertTrue(parts.none { it.jsonObject.getValue("type").jsonPrimitive.content == "file" })
        val note = parts[1].jsonObject.getValue("note").jsonArray.single().jsonObject
        assertEquals(SUGGESTION_NOTE, note.getValue("text").jsonPrimitive.content)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun retryingAPreparedDraftUsesItsOriginalChatAfterThePresetChanges() {
        val fixture = feed
        val draftWriteStarted = CountDownLatch(1)
        val releaseDraftWrite = CountDownLatch(1)
        fixture.composer.beforeDraftWrite = {
            draftWriteStarted.countDown()
            releaseDraftWrite.await()
        }
        fixture.failConsume = true
        try {
            openFeed()
            val option = compose.onNodeWithText("Continue in the original chat")
            option.performScrollTo().performClick()
            awaitText(label(R.string.for_you_action_failed))
            assertEquals(1, fixture.consumes.size)
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                draftWriteStarted.count == 0L
            }

            fixture.firstPresetThread = null
            fixture.firstSuggestionTitle = "Updated interview follow-up"
            fixture.failConsume = false
            reloadFeed()
            awaitText("Updated interview follow-up")
            option.performScrollTo().performClick()

            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                fixture.consumes.size >= 2 || fixture.composer.inputs.isNotEmpty()
            }
            assertTrue(fixture.composer.inputs.isEmpty())
            assertTrue(fixture.composer.created.isEmpty())
            awaitText("Personal chat")
            compose
                .onNodeWithTag("message_input")
                .assertTextContains("Sort the interview notes into next steps.")
        } finally {
            releaseDraftWrite.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun retryingAPreparedDraftSettlesTheCardWhenItsOriginalChatIsGone() {
        val fixture = feed
        fixture.failConsume = true
        openFeed()
        val option = compose.onNodeWithText("Continue in the original chat")
        option.performScrollTo().performClick()
        awaitText(label(R.string.for_you_action_failed))
        assertEquals(1, fixture.consumes.size)

        fixture.missingSource = true
        fixture.failConsume = false
        compose.onNodeWithContentDescription(label(UiR.string.back)).performClick()
        openFeed()
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                CHAT_PERSONAL in
                    session.uiState.value.ready?.forYou?.state?.value?.unavailableSources.orEmpty()
            }
        }
        compose.onNodeWithText(label(R.string.retry)).assertDoesNotExist()
        compose.onNodeWithText("Continue in the original chat").performScrollTo().performClick()

        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(2, fixture.consumes.size)
        assertTrue(fixture.composer.created.isEmpty())
        assertTrue(fixture.composer.inputs.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun retryingAnAcceptedPresetDoesNotSwitchItToACurrentChatDraft() {
        val fixture = feed
        fixture.firstPresetThread = null
        fixture.failConsume = true
        openFeed()
        val option = compose.onNodeWithText("Continue in the original chat")
        option.performScrollTo().performClick()
        awaitText(label(R.string.for_you_action_failed))
        assertEquals(1, fixture.consumes.size)
        val input = fixture.composer.inputs.values.single()

        fixture.firstPresetThread = CHAT_PERSONAL
        fixture.firstSuggestionTitle = "Updated interview follow-up"
        fixture.failConsume = false
        reloadFeed()
        awaitText("Updated interview follow-up")
        option.performScrollTo().performClick()

        awaitText(NEXT_SUGGESTION_TITLE)
        assertNoSnackbar()
        assertEquals(listOf(input), fixture.composer.inputs.values.toList())
        assertEquals(1, fixture.composer.created.size)
        assertEquals(2, fixture.consumes.size)
        assertTrue(fixture.composer.drafts.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun retryingAnAcceptedPresetSettlesWhenRefreshedSourceChatIsGone() {
        val fixture = feed
        fixture.firstPresetThread = null
        fixture.failConsume = true
        openFeed()
        val option = compose.onNodeWithText("Continue in the original chat")
        option.performScrollTo().performClick()
        awaitText(label(R.string.for_you_action_failed))
        assertEquals(1, fixture.consumes.size)
        val input = fixture.composer.inputs.values.single()

        fixture.firstPresetThread = CHAT_PERSONAL
        fixture.firstSuggestionTitle = "Updated interview follow-up"
        fixture.missingSource = true
        fixture.failConsume = false
        compose.onNodeWithContentDescription(label(UiR.string.back)).performClick()
        openFeed("Updated interview follow-up")
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                CHAT_PERSONAL in
                    session.uiState.value.ready?.forYou?.state?.value?.unavailableSources.orEmpty()
            }
        }
        compose.onNodeWithText(label(R.string.retry)).assertDoesNotExist()
        option.performScrollTo().performClick()

        awaitText(NEXT_SUGGESTION_TITLE)
        assertNoSnackbar()
        assertEquals(listOf(input), fixture.composer.inputs.values.toList())
        assertEquals(1, fixture.composer.created.size)
        assertEquals(2, fixture.consumes.size)
        assertTrue(fixture.composer.drafts.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aRetainedPresetClickCannotSendAnOutdatedOption() {
        val fixture = feed
        fixture.firstPresetThread = null
        openFeed()
        val option = compose.onNode(hasText("Continue in the original chat") and isEnabled())
        option.performScrollTo()
        val outdatedClick =
            checkNotNull(option.fetchSemanticsNode().config[SemanticsActions.OnClick].action)

        fixture.firstPresetThread = CHAT_PERSONAL
        fixture.firstSuggestionTitle = "Updated interview follow-up"
        // Deliver the old click after the model refreshes but before recomposition rebinds it.
        compose.mainClock.autoAdvance = false
        try {
            val model = reloadFeed()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val card = model.state.value.current as? ForYouCard.Suggestion
                card?.content?.title == fixture.firstSuggestionTitle
            }
            compose.onNodeWithText(FIRST_SUGGESTION_TITLE).assertExists()
            compose.runOnIdle { assertTrue(outdatedClick()) }
        } finally {
            compose.mainClock.autoAdvance = true
        }

        awaitText(fixture.firstSuggestionTitle)
        compose.waitUntil(10_000) { option.fetchSemanticsNodeOrNull() != null }
        assertTrue(fixture.consumes.isEmpty())
        option.performScrollTo().performClick()

        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            fixture.consumes.isNotEmpty() || fixture.composer.inputs.isNotEmpty()
        }
        assertTrue(fixture.composer.inputs.isEmpty())
        assertTrue(fixture.composer.created.isEmpty())
        awaitText("Personal chat")
        compose
            .onNodeWithTag("message_input")
            .assertTextContains("Sort the interview notes into next steps.")
    }

    @Test
    fun editingAndSendingAPresetKeepsTheDestinationReferencesInPlace() {
        val fixture = feed
        val path = "/api/chat-threads/$CHAT_PERSONAL/draft"
        val presetSource =
            Json.parseToJsonElement("""{"type":"source","kind":"slack"}""").jsonObject
        fixture.presetSource = presetSource
        fixture.composer.drafts[path] =
            Json.parseToJsonElement(
                    """
            {"draftUserMessage":{"version":1,"parts":[
              {"type":"text","text":"My next step"},
              {"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Project chat","runId":"$HISTORY_RUN"},
              {"type":"text","text":" after the call"},
              {"type":"file","fileId":"$CHAT_EVENT","filenameSnapshot":"notes.txt","contentType":"text/plain"}
            ]},"draftAttachments":[{"id":"$CHAT_EVENT","filename":"notes.txt","contentType":"text/plain","size":35,"url":"https://static.example.test/notes.txt"}]}
            """
                        .trimIndent(),
                )
                .jsonObject
        openFeed()
        compose.onNodeWithText("Continue in the original chat").performScrollTo().performClick()
        awaitText("Personal chat")
        val input = compose.onNodeWithTag("message_input")
        val original = "Sort the interview notes into next steps.\n\nMy next step after the call"
        val firstEdit = original.replace("My next step", "My revised next step")
        input.assertTextContains(original)
        input.performTextReplacement(firstEdit)
        input.performTextReplacement("$firstEdit this week")
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            fixture.composer.drafts[path].toString().contains("after the call this week")
        }
        fun assertReferencedText(parts: JsonArray) {
            val suggestionContext =
                parts
                    .map { it.jsonObject }
                    .single {
                        it.getValue("type").jsonPrimitive.content == "additional_info"
                    }
            assertEquals(
                "Suggested action source context: $presetSource",
                suggestionContext.getValue("text").jsonPrimitive.content,
            )
            assertTrue(
                parts.none { it.jsonObject.getValue("type").jsonPrimitive.content == "source" },
            )
            val tail = parts.takeLast(4).map { it.jsonObject }
            assertEquals("My revised next step", tail[0].getValue("text").jsonPrimitive.content)
            assertEquals(CHAT_IN_PROJECT, tail[1].getValue("threadId").jsonPrimitive.content)
            assertEquals(HISTORY_RUN, tail[1].getValue("runId").jsonPrimitive.content)
            assertEquals(
                " after the call this week",
                tail[2].getValue("text").jsonPrimitive.content,
            )
            assertEquals(CHAT_EVENT, tail[3].getValue("fileId").jsonPrimitive.content)
        }
        val merged = checkNotNull(fixture.composer.drafts[path])
        assertReferencedText(
            merged.getValue("draftUserMessage").jsonObject.getValue("parts").jsonArray,
        )
        assertEquals(1, fixture.consumes.size)
        assertTrue(fixture.composer.inputs.isEmpty())
        compose.onNodeWithContentDescription(label(R.string.composer_send)).performClick()
        compose.waitUntil(10_000) { fixture.composer.inputs.isNotEmpty() }
        val sent = fixture.composer.inputs.values.single()
        assertReferencedText(sent.getValue("userMessage").jsonObject.getValue("parts").jsonArray)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun pagerBarUsesTopDividerLabelLargeTextAndBoundaryChevrons() {
        openFeed()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val pager = compose.onNodeWithTag("for_you_pager").assertIsDisplayed()
        pager.assertHeightIsAtLeast(57.dp)
        val pagerPixels = pager.captureToImage().toPixelMap()
        val topDivider = pagerPixels[pagerPixels.width / 2, 0]
        assertTrue(
            "Expected outlineVariant ${colors.outlineVariant} top divider, got $topDivider",
            kotlin.math.abs(topDivider.red - colors.outlineVariant.red) <= 1.5f / 255 &&
                kotlin.math.abs(topDivider.green - colors.outlineVariant.green) <= 1.5f / 255 &&
                kotlin.math.abs(topDivider.blue - colors.outlineVariant.blue) <= 1.5f / 255,
        )

        val position =
            compose
                .onNodeWithTag("for_you_pager_position", useUnmergedTree = true)
                .assertIsDisplayed()
        compose
            .onNodeWithContentDescription(label(R.string.for_you_position_description, 1, 3))
            .assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        position.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val style = layouts.single().layoutInput.style
        assertEquals(OkouTypography.labelLarge.fontSize, style.fontSize)
        assertEquals(OkouTypography.labelLarge.lineHeight, style.lineHeight)
        assertEquals(OkouTypography.labelLarge.fontWeight, style.fontWeight)
        assertEquals(colors.onSurfaceVariant, style.color)
        val positionPixels = position.captureToImage().toPixelMap()
        val edge = positionPixels[0, 0]
        assertTrue(
            "Expected surface ${colors.surface} behind pager position text, got $edge",
            kotlin.math.abs(edge.red - colors.surface.red) <= 1.5f / 255 &&
                kotlin.math.abs(edge.green - colors.surface.green) <= 1.5f / 255 &&
                kotlin.math.abs(edge.blue - colors.surface.blue) <= 1.5f / 255,
        )

        val previous = compose.onNodeWithContentDescription(label(R.string.for_you_previous))
        val next = compose.onNodeWithContentDescription(label(R.string.for_you_next))
        previous.assertIsNotEnabled()
        next.assertIsEnabled().performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        previous.assertIsEnabled()
    }

    private fun reloadFeed() = compose.runOnIdle {
        val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
        checkNotNull(session.uiState.value.ready?.forYou).also { it.load() }
    }

    private fun withHardwareKeyboard(run: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            run()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun SemanticsNodeInteraction.pressEnter() =
        performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused().performKeyInput {
            pressKey(Key.Enter)
        }

    private fun addUnreadableDirectionAttachment(): SemanticsNodeInteraction {
        val selection = Uri.parse("content://unavailable-test-document/unavailable.txt")
        shadowOf(application.contentResolver)
            .registerInputStream(
                selection,
                object : InputStream() {
                    override fun read(): Int = throw IOException("The file is unreadable")
                },
            )
        val target = ComposerTarget(threadId = CHAT_PERSONAL, suggestionId = FIRST_SUGGESTION)
        compose.runOnIdle {
            val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
            checkNotNull(session.uiState.value.ready?.composer)
                .addAttachments(DraftInput(target.key), listOf(selection))
        }
        val attachment = compose.onNodeWithContentDescription("unavailable.txt")
        val reselect = label(R.string.chat_attachment_reselect)
        compose.waitUntil(10_000) {
            attachment.fetchSemanticsNodeOrNull()?.config?.getOrElse(
                SemanticsProperties.StateDescription,
            ) {
                ""
            } == reselect
        }
        return attachment
    }
}
