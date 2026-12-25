package ai.okou.android

import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.foryou.*
import android.graphics.Insets
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import android.view.WindowInsets
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.*
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowSystemClock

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
        workflows = feed.composer.service.workflowService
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
                compose.closeAndDrainReadyJobs()
            } finally {
                runBlocking { checkNotNull(journalStore).close() }
            }
        }
    }
}

@Config(sdk = [35], application = ForYouRootApplication::class)
internal abstract class ForYouRootFixture : MainActivityFixture() {
    protected val application
        get() = RuntimeEnvironment.getApplication() as ForYouRootApplication

    internal val feed
        get() = application.feed

    protected val input
        get() = tag("message_input")

    protected val send
        get() = desc(str(UiR.string.composer_send))

    protected val back
        get() = desc(str(UiR.string.okou_back))

    protected val optionsButton
        get() = tag("chat-options-button")

    @After fun close() = application.close(compose)

    protected fun openFeed(expectedTitle: String = FIRST_SUGGESTION_TITLE) {
        application.releaseSummary.countDown()
        compose.waitUntil(10_000) { tag("for_you_entry").fetchSemanticsNodeOrNull() != null }
        tag("for_you_entry").performClick()
        awaitCardTitle(expectedTitle)
    }

    /**
     * Waits for the front card's [title]. In a very short window at a large text size the source
     * chip above the title can fill the card's visible part, so the card scrolls to its title.
     */
    protected fun awaitCardTitle(title: String) {
        val node = text(title)
        compose.waitUntil(10_000) { node.fetchSemanticsNodeOrNull() != null }
        if (!node.isDisplayed()) node.performScrollTo()
        node.assertIsDisplayed()
    }

    /** The dock's capsule under a suggestion, which opens the direction editor. */
    protected val dockWrite
        get() = tag("for_you_direction")

    /** The dock's ✕ under a suggestion, which opens Dismiss with its reasons. */
    protected val dockDismiss
        get() = tag("for_you_dismiss")

    /** The front card's source chip, read as "View source", with the chat's name once known. */
    protected val sourceChip
        get() =
            compose.onNodeWithContentDescription(label(R.string.for_you_source), substring = true)

    /** Settles the front suggestion with Later from Dismiss, which brings the next card forward. */
    protected fun handleLater() {
        dockDismiss.performClick()
        text(label(R.string.for_you_later)).scrollAndClick()
    }

    /** Back puts the input away once the keyboard is down, as a tap beside the card does. */
    protected fun closeDirection() {
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        tag("message_input").assertDoesNotExist()
        dockWrite.assertIsDisplayed()
    }

    /** A direction for an existing chat names it; one that starts a new chat says nothing. */
    protected fun openDirectionEditor(destination: String? = "Personal chat") {
        dockWrite.performClick()
        if (destination != null) awaitDestination(destination)
        else {
            compose.waitUntil(10_000) { input.fetchSemanticsNodeOrNull() != null }
            tag("composer_destination").assertDoesNotExist()
        }
    }

    protected fun awaitDestination(name: String) {
        val label =
            str(ComposerR.string.composer_project_destination, str(R.string.for_you_note), name)
        awaitDescription(label).assertIsDisplayed()
        tag("composer_destination")
            .assertIsDisplayed()
            .assertHasNoClickAction()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
    }

    protected fun awaitText(text: String) {
        awaitLabel(text).assertIsDisplayed()
    }

    // The card's source chip names the same chat while the conversation takes its place.
    protected fun awaitConversation(title: String) {
        val heading =
            node(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.waitUntil(10_000) { tag("conversation").isDisplayed() && heading.isDisplayed() }
    }

    protected fun SemanticsNodeInteraction.fetchSemanticsNodeOrNull() =
        try {
            fetchSemanticsNode()
        } catch (_: AssertionError) {
            null
        }

    protected fun assertNoSnackbar() {
        val matcher =
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        unmergedNode(matcher).assertDoesNotExist()
    }

    protected fun SemanticsNodeInteraction.awaitStateDescription(description: String) =
        compose.waitUntil(10_000) {
            fetchSemanticsNodeOrNull()?.config?.getOrElse(SemanticsProperties.StateDescription) {
                ""
            } == description
        }

    protected fun forYouModelOrNull(): ForYouModel? =
        compose.activity.sessionModel().uiState.value.ready?.forYou

    protected fun forYouModel(): ForYouModel = checkNotNull(forYouModelOrNull())

    protected fun reloadFeed() = compose.runOnIdle { forYouModel().also { it.load() } }

    protected fun awaitUnavailableSource(threadId: String) = waitIdle {
        threadId in forYouModelOrNull()?.state?.value?.unavailableSources.orEmpty()
    }

    protected fun waitUntilMainIdle(idleMillis: Long = 0, condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            val mainLooper = shadowOf(Looper.getMainLooper())
            if (idleMillis > 0) mainLooper.idleFor(idleMillis, TimeUnit.MILLISECONDS)
            else mainLooper.idle()
            condition()
        }

    protected fun JsonObject.parts() =
        getValue("userMessage").jsonObject.getValue("parts").jsonArray.map { it.jsonObject }

    protected fun label(id: Int, vararg args: Any) = str(id, *args)

    protected fun withHardwareKeyboard(run: () -> Unit) = compose.withKeyboardInput(block = run)
}

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouChromeAndNavigationRootTest : ForYouRootFixture() {
    private val notesAttachment
        get() = desc("notes.txt")

    @Test
    fun everyFilterLeadsWithForYouAndEndsWithTheWayBack() {
        application.releaseSummary.countDown()
        val forYou = awaitForYouEntry()
        awaitText("Personal chat")
        val inboxProject = awaitProjectBounds()
        assertEquals(OkouControl.listRow, forYou.bottom - forYou.top)
        assertEquals(0.dp, inboxProject.top - forYou.bottom)
        val showAll = text(label(ChatListR.string.chat_show_all))
        showAll.assertDoesNotExist()
        for (filter in
            listOf(
                ChatListR.string.chat_unread,
                ChatListR.string.chat_archived,
                ChatListR.string.chat_muted,
            )) {
            selectFilter(filter)
            assertEquals(forYou, awaitForYouEntry())
            showAll.assertIsDisplayed()
            if (filter == ChatListR.string.chat_unread)
                assertEquals(inboxProject.top, awaitProjectBounds().top)
        }
        showAll.performClick()
        showAll.assertDoesNotExist()
        assertEquals(forYou, awaitForYouEntry())
        assertEquals(inboxProject.top, awaitProjectBounds().top)
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h800dp")
    fun theForYouRowGrowsWithLargeTextAndKeepsItsPlaceInAFilter() = withLargeText {
        application.releaseSummary.countDown()
        val forYou = awaitForYouEntry()
        awaitText("Personal chat")
        val inboxProject = awaitProjectBounds()
        val diagnostic = "Expected a scaled For You row at 2x font scale: $forYou"
        assertTrue(diagnostic, forYou.bottom - forYou.top > OkouControl.listRow)
        assertEquals(0.dp, inboxProject.top - forYou.bottom)
        selectFilter(ChatListR.string.chat_unread)
        assertEquals(forYou, awaitForYouEntry())
        assertEquals(inboxProject.top, awaitProjectBounds().top)
        val actual =
            unmergedText(label(ChatListR.string.chat_show_all)).textLayoutResult().lineCount
        assertEquals(1, actual)
    }

    @Test
    fun savingSystemUpdatesRefreshesUnreadAndKeepsTheDeliveredCard() {
        val proactive = application.proactive
        feed.composer.chats.interceptCommandPath("/api/feed/summary") {
            if (!proactive.systemUpdates) """{"unreadCount":2,"hasUnread":true}""".toJsonResponse()
            else null
        }
        application.releaseSummary.countDown()
        tag("for_you_entry").awaitStateDescription("3 unread cards")
        compose.openChatListSettings()
        text(label(SettingsR.string.settings_proactive_services)).scrollAndClick()
        val systemUpdates = text(label(SettingsR.string.settings_system_updates))
        compose.waitUntil(10_000) { systemUpdates.fetchSemanticsNodeOrNull() != null }
        systemUpdates.scrollAndClick()
        desc(label(UiR.string.okou_back)).performClick()
        desc(label(UiR.string.okou_back)).performClick()
        tag("for_you_entry").awaitStateDescription("2 unread cards")
        openFeed()
        handleLater()
        awaitText(NEXT_SUGGESTION_TITLE)
        handleLater()
        awaitText(label(R.string.for_you_automation_paused))
    }

    @Test
    fun sourceReturnRestoresSourceButtonFocusAfterPredictiveBackCommit() = withHardwareKeyboard {
        openFeed()
        val source = sourceChip
        source.performScrollTo().focus(assertSuccess = false)
        source.assertIsFocused().press(Key.Enter)
        val conversation = tag("conversation")
        compose.waitUntil(10_000) { conversation.fetchSemanticsNodeOrNull() != null }
        val back = PredictiveBackGesture(compose)
        back.start()
        back.cancel()
        conversation.assertIsDisplayed()
        back.assertSlides(conversation)
        back.commit()
        awaitText(FIRST_SUGGESTION_TITLE)
        conversation.assertDoesNotExist()
        sourceChip.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideForYouStaysStillUntilBackReleases() {
        openFeed()
        val title = text(FIRST_SUGGESTION_TITLE)
        val bounds = title.bounds()
        val backGesture = PredictiveBackGesture(compose)
        backGesture.start()
        assertEquals(bounds, title.bounds())
        backGesture.commit()
        assertDisplayedWithout(tag("chat_list"), title)
    }

    @Test
    fun onlyTheFrontCardIsShownAndKeyboardFocusMovesToTheNextCardOnceHandled() =
        withHardwareKeyboard {
            openFeed()
            val firstTitle = text(FIRST_SUGGESTION_TITLE)
            firstTitle.assertIsFocused()
            // One card stands in front: the next card is not composed behind it, and a
            // sideways swipe leaves the front card and its focus in place without reading on.
            unmergedText(NEXT_SUGGESTION_TITLE).assertDoesNotExist()
            tag("for_you_card_title").performTouchInput { swipeLeft() }
            firstTitle.assertDisplayedAndFocused()
            compose.waitUntil(10_000) { feed.reads == listOf(FIRST_SUGGESTION) }
            unmergedText(NEXT_SUGGESTION_TITLE).assertDoesNotExist()
            // Handling the card from the keyboard brings the next one to the front and moves
            // keyboard focus to its title.
            dockDismiss.focus(assertSuccess = false)
            dockDismiss.assertIsFocused().press(Key.Enter)
            val later = text(label(R.string.for_you_later)).performScrollTo()
            later.focus(assertSuccess = false)
            later.assertIsFocused().press(Key.Enter)
            awaitText(NEXT_SUGGESTION_TITLE)
            compose.waitUntil(10_000) { feed.reads == listOf(FIRST_SUGGESTION, NEXT_SUGGESTION) }
            text(NEXT_SUGGESTION_TITLE).assertIsFocused()
            firstTitle.assertDoesNotExist()
        }

    @Test
    fun unavailableDestinationCheckLeavesTheDirectionUnsentAndEditable() {
        startDirectionDraft()
        val restore = overrideChatResponse { req ->
            if (req.path == "/api/chat-threads/$CHAT_PERSONAL/metadata") {
                "{}".toJsonResponse(503)
            } else null
        }
        sendAndFail()
        awaitDestination("Personal chat")
        assertTrue(sentRequests().isEmpty())
        assertTrue(feed.composer.created.isEmpty())
        restore()
        input.performTextReplacement("Use the existing chat for this direction")
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals("Use the existing chat for this direction", accepted.note())
    }

    @Test
    fun failedChatCreationReleasesTheUnsentDirection() {
        startRejectedNewDirection()
        assertTrue(sentRequests().isEmpty())
        feed.composer.rejectCreate = false
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val created = feed.composer.created.single().getValue("clientThreadId")
        assertEquals(created, feed.composer.inputs.values.single().getValue("threadId"))
    }

    @Test
    fun directionFailureMovesIntoOptionsAndBackWithOneSnackbar() {
        startRejectedNewDirection()
        val failure = hasText(str(UiR.string.composer_first_send_rejected))
        val sheet = inTag("connector-sheet")
        optionsButton.performClick()
        node(failure and sheet).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        desc("Drag handle").performSemanticsAction(SemanticsActions.Dismiss)
        waitGone(hasTestTag("connector-sheet"), 8_000)
        node(failure and !sheet).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        input.assertTextContains(SUGGESTION_NOTE)
    }

    @Test
    fun rejectedDirectionKeepsItsUploadedAttachmentAndCanBeEditedAndSentAgain() {
        val fixture = feed
        fixture.firstDirectionThread = null
        fixture.composer.rejectSend = true
        val revisedTitle = "Prioritize the revised interview notes"
        fixture.composer.beforeSendReturn = {
            fixture.firstSuggestionTitle = revisedTitle
            fixture.firstDirectionThread = CHAT_PERSONAL
        }
        startDirectionDraft(destination = null, withAttachment = true)
        sendAndFail()
        awaitText(revisedTitle)
        awaitDestination("Personal chat")
        notesAttachment.assertIsDisplayed()
        assertTrue(fixture.composer.inputs.isEmpty())
        fixture.composer.rejectSend = false
        val edited = "Prioritize the onboarding problems and include the notes"
        input.performTextReplacement(edited)
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertNoSnackbar()
        val (first, second) = sentRequests().map { parseJsonObject(it) }
        assertEquals(fixture.composer.created.single()["clientThreadId"], first["threadId"])
        assertNotEquals(first["clientEventId"], second["clientEventId"])
        val accepted = fixture.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(edited, accepted.note())
        val file = accepted.parts().single { it.str("type") == "file" }
        assertEquals(CHAT_EVENT, file.str("fileId"))
    }

    @Test
    fun lostResponseKeepsTheDraftLockedUntilTheSameMessageIsConfirmed() {
        val fixture = feed.composer
        ComposerWorkflowApiFixture(fixture)
        fixture.disconnectSend = true
        fixture.inputDisposition = "unavailable"
        val readLatches = List(2) { CountDownLatch(1) }
        val releases = List(2) { CountDownLatch(1) }
        val reads = AtomicInteger()
        fixture.beforeInputStatusReturn = {
            val idx = reads.getAndIncrement()
            if (idx < 2) {
                readLatches[idx].countDown()
                releases[idx].await()
            }
        }
        releaseLatches(*releases.toTypedArray()) {
            startDirectionDraft(withAttachment = true)
            closeDirection()
            openDirectionEditor()
            input.assertTextContains(SUGGESTION_NOTE)
            val options = optionsButton.assertIsEnabled()
            val optionsBounds = options.bounds()
            val inputBounds = input.bounds()
            val originalTap =
                checkNotNull(send.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            send.performClick()
            waitUntilMainIdle(200) { readLatches[0].count == 0L }
            assertChecking()
            assertEquals(optionsBounds, options.bounds())
            assertEquals(inputBounds, input.bounds())
            onIdle {
                val _ = originalTap()
            }
            assertEquals(1, sentRequests().size)
            fixture.rejectSend = true
            releases[0].countDown()
            waitUntilMainIdle(200) { readLatches[1].count == 0L }
            assertChecking()
            fixture.rejectSend = false
            fixture.disconnectSend = false
            fixture.inputDisposition = "queued"
        }
        awaitText(NEXT_SUGGESTION_TITLE)
        input.assertDoesNotExist()
        assertNoSnackbar()
        val attempts = sentRequests()
        assertEquals(3, attempts.size)
        assertEquals(1, attempts.distinct().size)
        val (event, accepted) = fixture.inputs.entries.single()
        val statusPaths =
            fixture.requests.mapNotNull {
                it.path?.takeIf { p -> p.endsWith("/status") && "/inputs/" in p }
            }
        val expectedList = List(2) { "/api/chat-threads/$CHAT_PERSONAL/inputs/$event/status" }
        assertEquals(expectedList, statusPaths)
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.note())
        assertTrue(accepted.parts().first().str("text").contains(FIRST_SUGGESTION))
        assertTrue(feed.consumes.isEmpty())
    }

    @Test
    fun anExactRejectionDuringConfirmationRestoresTheOriginalDraft() {
        feed.composer.disconnectSend = true
        feed.composer.inputDisposition = "rejected"
        startDirectionDraft()
        send.performClick()
        awaitIdlingText(str(UiR.string.composer_first_send_rejected))
        assertFailureKeepsNote()
        assertEquals(1, sentRequests().size)
    }

    @Test
    fun confirmedInputStaysHandledWhenTheFeedStillOffersTheCard() {
        val fixture = feed.composer
        fixture.disconnectSend = true
        val refreshedNext = "Plan the updated research"
        fixture.beforeInputStatusReturn = {
            fixture.rejectSend = true
            feed.nextSuggestionTitle = refreshedNext
        }
        startDirectionDraft()
        send.performClick()
        awaitIdlingText(refreshedNext)
        awaitText(refreshedNext)
        // The handled card leaves the deck for good, though the feed still offers it.
        unmergedText(FIRST_SUGGESTION_TITLE).assertDoesNotExist()
        onIdle {
            assertTrue(forYouModel().state.value.cards.orEmpty().none { it.id == FIRST_SUGGESTION })
        }
        input.assertDoesNotExist()
        assertNoSnackbar()
        assertEquals(1, fixture.inputs.size)
        assertEquals(2, sentRequests().size)
    }

    @Test
    fun uploadedDirectionFileOpensWithoutItsLocalCopyAndReturnsToTheDraft() {
        startDirectionDraft(withAttachment = true)
        val selection = TextRange(4, 12)
        input.performTextInputSelection(selection)
        val remote = feed.composer.chats.server.url("/direction-notes")
        val _ = overrideChatResponse { req ->
            when (req.requestUrl?.encodedPath) {
                "/api/web/file-url" -> {
                    assertEquals(CHAT_EVENT, req.requestUrl?.queryParameter("file_id"))
                    assertEquals("Bearer fixture-token", req.getHeader("Authorization"))
                    """{"url":"$remote","downloadUrl":"$remote","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}"""
                        .toJsonResponse()
                }
                "/direction-notes" -> "Interview notes".toJsonResponse()
                else -> null
            }
        }
        val target = ComposerTarget(suggestionId = FIRST_SUGGESTION)
        withComposer { composer ->
            val local =
                composer.attachmentFile(composer.uiState.value.attachments(target).single().key)
            assertTrue(local.delete())
            assertFalse(local.exists())
        }
        notesAttachment.performClick()
        awaitText("Interview notes")
        returnAndAssertDraft(selection)
    }

    @Test
    fun stagedDirectionFileOpensInRouteAndReturnsWithoutStealingEditorFocus() {
        startDirectionDraft(withAttachment = true, checkFocus = true)
        val caret = TextRange(12, 12)
        input.performTextInputSelection(caret)
        notesAttachment.performClick()
        waitTag("artifact_preview_title")
        awaitText("Interview notes")
        val diagnostic = "Expected For You draft preview in detail route rather than Dialog"
        assertTrue(diagnostic, !hasAny(isDialog()))
        withComposer { composer ->
            val visit = checkNotNull(composer.draftPreviewVisit)
            assertFalse(visit.inModal)
            assertFalse(visit.restoreKeyboard)
        }
        returnAndAssertDraft(caret, expectUnfocused = true)
        withComposer { composer ->
            assertNull(composer.draftPreviewVisit)
            assertNull(composer.draftPreviewReturn)
        }
    }

    @Test
    fun openingADraftPreviewBlocksSendBeforeTheDirectionEditorRecomposes() {
        startDirectionDraft(withAttachment = true)
        val selection = input.selectionRange()
        notesAttachment.performClick()
        awaitText("Interview notes")
        val preview = withComposer { checkNotNull(it.draftPreviewVisit) }
        returnAndAssertDraft(selection)

        val sendClick = send.clickAction()
        withComposer { composer ->
            composer.showDraftPreview(preview)
            assertTrue(sendClick())
        }
        awaitText("Interview notes")
        returnAndAssertDraft(selection)

        send.assertEnabledAndClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.note())
        assertEquals(CHAT_EVENT, accepted.parts().single { it.str("type") == "file" }.str("fileId"))
    }

    @Test
    fun hiddenCustomTargetDisablesSendWithoutRedirectingAndKeepsDraftAndAttachment() {
        startDirectionDraft(withAttachment = true)
        feed.hiddenSource = true
        send.performClick()
        awaitText(label(R.string.for_you_chat_failed))
        send.assertIsNotEnabled()
        input.assertIsEnabled().assertTextContains(SUGGESTION_NOTE)
        notesAttachment.assertIsDisplayed()
        awaitDestination(label(UiR.string.inline_reference_chat))
        onIdle {
            assertEquals(
                ChatThreadMetadata(CHAT_PERSONAL, null),
                forYouModel().state.value.direction?.chat,
            )
        }
        assertTrue(sentRequests().isEmpty())
        assertTrue(feed.composer.created.isEmpty())

        feed.firstDirectionThread = CHAT_IN_PROJECT
        reloadFeed()
        waitIdle {
            val state = forYouModel().state.value
            val direction = state.direction
            direction != null &&
                direction.chat == ChatThreadMetadata(CHAT_IN_PROJECT, null) &&
                !direction.verified &&
                CHAT_IN_PROJECT in state.unavailableSources
        }
        send.assertIsNotEnabled()
        input.assertIsEnabled().assertTextContains(SUGGESTION_NOTE)
        notesAttachment.assertIsDisplayed()
        awaitDestination(label(UiR.string.inline_reference_chat))
        assertTrue(sentRequests().isEmpty())
        assertTrue(feed.composer.created.isEmpty())

        feed.hiddenSource = false
        feed.missingSource = true
        reloadFeed()
        waitIdle {
            val direction = forYouModel().state.value.direction
            direction != null && direction.chat == null && direction.verified
        }
        tag("composer_destination").assertDoesNotExist()
        input.assertTextContains(SUGGESTION_NOTE)
        notesAttachment.assertIsDisplayed()
        send.assertEnabledAndClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val created = feed.composer.created.single().getValue("clientThreadId")
        val accepted = feed.composer.inputs.values.single()
        assertEquals(created, accepted["threadId"])
        assertEquals(SUGGESTION_NOTE, accepted.note())
        assertEquals(CHAT_EVENT, accepted.parts().single { it.str("type") == "file" }.str("fileId"))
    }

    @Test
    fun alreadySubmittedDirectionKeepsItsOriginalDestinationWhenChatBecomesHidden() {
        val fixture = feed.composer
        fixture.disconnectSend = true
        fixture.inputDisposition = "unavailable"
        val statusReached = CountDownLatch(1)
        val releaseStatus = CountDownLatch(1)
        fixture.beforeInputStatusReturn = {
            statusReached.countDown()
            releaseStatus.await()
        }
        releaseLatches(releaseStatus) {
            startDirectionDraft()
            send.performClick()
            waitUntilMainIdle(200) { statusReached.count == 0L }
            feed.hiddenSource = true
            onIdle {
                val model = forYouModel()
                model.visible(false)
                model.visible(true)
                model.checkSource(CHAT_PERSONAL)
            }
            awaitUnavailableSource(CHAT_PERSONAL)
            onIdle {
                val direction = checkNotNull(forYouModel().state.value.direction)
                assertEquals(CHAT_PERSONAL, direction.chat?.id)
                assertTrue(direction.verified)
            }
            awaitDestination("Personal chat")
            fixture.disconnectSend = false
            fixture.inputDisposition = "queued"
        }
        awaitIdlingText(NEXT_SUGGESTION_TITLE)
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = fixture.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertTrue(fixture.created.isEmpty())
    }

    private fun awaitForYouEntry(): DpRect {
        return awaitTagNode("for_you_entry").displayedBounds()
    }

    private fun awaitProjectBounds(): DpRect {
        awaitText("Research")
        return text("Research").displayedBounds()
    }

    private fun selectFilter(labelId: Int) {
        desc(str(R.string.chat_filter)).performClick()
        text(str(labelId)).performClick()
    }

    private fun startDirectionDraft(
        destination: String? = "Personal chat",
        withAttachment: Boolean = false,
        checkFocus: Boolean = false,
    ) {
        openFeed()
        openDirectionEditor(destination)
        if (checkFocus) input.assertIsFocused()
        input.performTextInput(SUGGESTION_NOTE)
        if (withAttachment) addUploadedAttachment()
    }

    private fun startRejectedNewDirection() {
        feed.firstDirectionThread = null
        feed.composer.rejectCreate = true
        startDirectionDraft(destination = null)
        sendAndFail()
    }

    private fun sendAndFail() {
        send.performClick()
        assertFailureKeepsNote()
    }

    private fun returnAndAssertDraft(selection: TextRange, expectUnfocused: Boolean = false) {
        back.performClick()
        awaitDestination("Personal chat")
        compose.waitForIdle()
        if (expectUnfocused) input.assertIsNotFocused()
        input.assertTextContains(SUGGESTION_NOTE)
        assertEquals(selection, input.selectionRange())
        notesAttachment.assertIsDisplayed()
        assertTrue(sentRequests().isEmpty())
    }

    private fun overrideChatResponse(handler: (RecordedRequest) -> MockResponse?): () -> Unit {
        val chat = feed.composer.chats
        val previous = chat.commandResponse
        chat.commandResponse = { req -> handler(req) ?: previous(req) }
        return { chat.commandResponse = previous }
    }

    private fun <T> withComposer(block: (ChatComposerModel) -> T) = onIdle {
        val session = compose.activity.sessionModel()
        block(checkNotNull(session.uiState.value.ready?.composer))
    }

    private fun assertFailureKeepsNote() {
        val message = str(UiR.string.composer_first_send_rejected)
        awaitText(message)
        compose.onAllNodes(hasText(message)).assertCountEquals(1)
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        assertTrue(text(message).bounds().bottom <= tag("chat_input_card").bounds().top)
        input.assertIsEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsEnabled()
        optionsButton.assertIsEnabled()
    }

    private fun assertChecking() {
        assertNoSnackbar()
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        awaitDestination("Personal chat")
        input.assertIsNotEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsNotEnabled()
        optionsButton.assertIsDisplayed().assertIsNotEnabled()
        notesAttachment.assertIsDisplayed()
        desc(str(ComposerR.string.chat_attachment_remove, "notes.txt")).assertIsNotEnabled()
    }

    private fun awaitIdlingText(label: String) =
        waitUntilMainIdle(200) { text(label).fetchSemanticsNodeOrNull() != null }

    private fun sentRequests() =
        feed.composer.requests
            .filter { it.path == "/api/chat/events" }
            .map { it.body.clone().readUtf8() }

    private fun JsonObject.note() =
        parts()
            .single { it.str("type") == "feedback" }
            .getValue("note")
            .jsonArray
            .single()
            .jsonObject
            .str("text")

    private fun addUploadedAttachment() {
        val upload = feed.composer.chats.server.url("/put/notes")
        val content = "Interview notes".toByteArray()
        val meta =
            """"id":"$CHAT_EVENT","filename":"notes.txt","contentType":"text/plain","size":${content.size},"url":"/artifacts/66666666666646668666666666666666.txt""""
        val _ = overrideChatResponse { req ->
            when (req.path) {
                "/api/uploads/prepare" ->
                    """{$meta,"uploadUrl":"$upload","uploadHeaders":{}}""".toJsonResponse()
                "/put/notes" -> "".toJsonResponse()
                "/api/uploads/complete" -> "{$meta}".toJsonResponse()
                else -> null
            }
        }
        val uri = Uri.parse("content://test-document/notes.txt")
        shadowOf(application.contentResolver).registerInputStream(uri, content.inputStream())
        val target = ComposerTarget(suggestionId = FIRST_SUGGESTION)
        withComposer { it.addAttachments(DraftInput(target.key), listOf(uri)) }
        val size = Formatter.formatShortFileSize(compose.activity, content.size.toLong())
        compose.waitUntil(10_000) {
            notesAttachment
                .fetchSemanticsNodeOrNull()
                ?.config
                ?.getOrNull(SemanticsProperties.StateDescription) == size
        }
        notesAttachment.assertIsDisplayed()
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRootTest : ForYouRootFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp-mdpi")
    fun inboxOpensWhileSummaryIsPendingAndCountFollowsVisibleCards() {
        val fixture = feed
        compose.waitUntil(10_000) { application.summaryRequested.count == 0L }
        awaitText("Personal chat")
        awaitText("Research")
        val entry = tag("for_you_entry").bounds()
        assertEquals(0.dp, text("Research").bounds().top - entry.bottom)
        tag("for_you_entry")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        assertEquals(0, fixture.listVisits)
        assertTrue(fixture.reads.isEmpty())
        application.releaseSummary.countDown()
        val entryNode = tag("for_you_entry")
        entryNode.awaitStateDescription("3 unread cards")
        val entryBounds = entryNode.bounds()
        entryNode.performClick()
        awaitText(FIRST_SUGGESTION_TITLE)
        // One card stands in front with the dock under it: no pager, no position, no Previous
        // or Next, and the next card is not composed behind the front one.
        assertMissing(tag("for_you_pager"), tag("for_you_card_pager"))
        unmergedText(NEXT_SUGGESTION_TITLE).assertDoesNotExist()
        val write = dockWrite.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        val expected = label(R.string.for_you_write)
        assertEquals(expected, write.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        dockDismiss
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
            .assertContentDescriptionEquals(label(R.string.for_you_dismiss))
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION) }
        val title = text(FIRST_SUGGESTION_TITLE)
        val rationale = partialText("Two interviews mentioned first-time setup.")
        // A sideways swipe neither pages nor reads the next card.
        rationale.performTouchInput { swipeLeft() }
        title.assertIsDisplayed()
        assertEquals(listOf(FIRST_SUGGESTION), fixture.reads)
        // A card taller than the room scrolls inside the front card.
        val titleBefore = title.bounds().top
        rationale.performTouchInput { swipeUp() }
        assertTrue(title.bounds().top < titleBefore)
        handleLater()
        awaitText(NEXT_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION, NEXT_SUGGESTION) }
        assertEquals("later", fixture.feedback.single().str("kind"))
        desc(label(UiR.string.okou_back)).performClick()
        entryNode.awaitStateDescription("1 unread card")
        assertEquals(entryBounds, entryNode.bounds())
        entryNode.assert(stateDesc("1 unread card")).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(listOf(FIRST_SUGGESTION, NEXT_SUGGESTION), fixture.reads)
    }

    @Test
    @Config(qualifiers = "en-rUS-w260dp-h800dp")
    fun purchasedCreditReminderKeepsItsDeckPositionAndCanBeAcknowledged() {
        feed.creditReminderDays = 1
        openFeed()
        // The reminder keeps its place in the deck, right after the first suggestion.
        handleLater()
        awaitText(label(R.string.for_you_credit_expiry_last_day))
        text(label(R.string.for_you_enable)).assertDoesNotExist()
        // A reminder is settled on its own card, so no dock stands under it.
        assertMissing(dockWrite, dockDismiss)
        compose.waitUntil(10_000) { EXPIRING_CREDITS in feed.reads }
        // The refreshed deck still holds the reminder second, and it stays in front.
        compose.waitUntil(10_000) {
            compose.runOnIdle { forYouModel().state.value.cards?.map { it.id } } ==
                listOf(NEXT_SUGGESTION, EXPIRING_CREDITS, PAUSED_AUTOMATION)
        }
        val acknowledge = text(label(R.string.for_you_credit_expiry_acknowledge))
        acknowledge.scrollAndAssertDisplayed()
        val tap = acknowledge.fetchSemanticsNode().boundsInRoot.center
        val root = compose.onRoot()
        root.performTouchInput { click(tap) }
        // The card after it comes forward; the one before it waits its turn.
        val paused = label(R.string.for_you_automation_paused)
        awaitText(paused)
        assertEquals(listOf(EXPIRING_CREDITS), feed.dismissals)
        assertNoSnackbar()
        val dismissReminder = text(label(R.string.for_you_dismiss))
        compose.waitUntil(10_000) {
            val config = dismissReminder.fetchSemanticsNodeOrNull()?.config
            config != null && !config.contains(SemanticsProperties.Disabled)
        }
        // A second tap where the acknowledgement stood never acts on the next card.
        root.performTouchInput { click(tap) }
        tag("for_you_card_title").assertTextContains(paused)
        assertEquals(listOf(EXPIRING_CREDITS), feed.dismissals)
        // The automation is named in its own box, and the page says when it stopped.
        assertExists(text("Interview summary"), partialText("Paused on"))
        // A 260 dp window has no room for both buttons at their own width: Dismiss wraps below.
        val enable = text(label(R.string.for_you_enable)).fetchSemanticsNode().boundsInRoot
        val dismiss = dismissReminder.fetchSemanticsNode().boundsInRoot
        assertEquals(enable.left, dismiss.left)
        assertTrue(dismiss.top >= enable.bottom)
        // Dismiss stands where the acknowledgement stood, so its own tap comes after that guard.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        advance(1_000)
        feed.failDismiss = true
        dismissReminder.performClick()
        awaitText(label(R.string.for_you_action_failed))
        text(label(UiR.string.okou_retry)).assertDoesNotExist()
        feed.failDismiss = false
        dismissReminder.assertEnabledAndClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertActionRow(dockWrite, dockDismiss)
        val expected = listOf(EXPIRING_CREDITS, PAUSED_AUTOMATION, PAUSED_AUTOMATION)
        assertEquals(expected, feed.dismissals)
        assertTrue(feed.consumes.isEmpty())
        assertEquals(
            listOf(FIRST_SUGGESTION to "later"),
            feed.feedback.map { it.getValue("snapshot").jsonObject.str("id") to it.str("kind") },
        )
        assertTrue(feed.composer.inputs.isEmpty())
    }

    /** Actions side by side on one line, 8 dp apart, as the iOS card and dock lay them out. */
    private fun assertActionRow(vararg actions: SemanticsNodeInteraction) {
        val bounds = actions.map { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        val gap = with(compose.density) { 8.dp.toPx() }
        for ((left, right) in bounds.zipWithNext()) {
            assertEquals(left.center.y, right.center.y, 1f)
            assertEquals(gap, right.left - left.right, 1f)
        }
    }

    @Test
    fun reopeningForYouUsesThePendingReadDeadline() {
        application.releaseSummary.countDown()
        val fixture = feed
        val requestGate = LatchGate()
        fixture.beforeCards = { requestGate.hold() }
        val entry = tag("for_you_entry")
        val skeleton = desc(str(R.string.for_you_loading))
        releaseLatches(requestGate.release) {
            waitTag("for_you_entry")
            entry.performClick()
            compose.waitUntil(10_000) { requestGate.started.count == 0L }
            val startedAt = onIdle { checkNotNull(forYouModel().state.value.initialReadStartedAt) }
            back.performClick()
            assertDisplayedWithout(entry, skeleton)
            // The read's monotonic clock advances independently of the test clocks.
            val deadline = startedAt + ContentReadFeedbackDelayMillis.milliseconds
            compose.waitUntil(10_000) { deadline.hasPassedNow() }
            compose.runWithManualClock {
                entry.performClick()
                // Keep the reentry window shorter than a fresh skeleton delay.
                advance(128)
                skeleton.assertIsDisplayed()
                assertEquals(1, fixture.listVisits)
            }
        }
        awaitText(FIRST_SUGGESTION_TITLE)
        skeleton.assertDoesNotExist()
    }

    @Test
    fun aClickRetainedFromThePreviousCardCannotSubmitFeedbackForTheCurrentCard() {
        openFeed()
        val model = compose.runOnIdle { forYouModel() }
        dockDismiss.performClick()
        val later = text(label(R.string.for_you_later)).performScrollTo()
        val laterClick =
            checkNotNull(later.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        // Later settles the first card; a second Later from the same panel arrives once the next
        // card is in front, before recomposition can update the click targets.
        compose.runWithManualClock {
            compose.runOnIdle { assertTrue(laterClick()) }
            waitUntilMainIdle {
                val state = model.state.value
                state.current?.id == NEXT_SUGGESTION && !state.busy
            }
            compose.runOnIdle { assertTrue(laterClick()) }
        }
        awaitText(NEXT_SUGGESTION_TITLE)
        dockDismiss.performClick()
        text(label(R.string.for_you_feedback_done)).scrollAndClick()
        awaitText(label(R.string.for_you_automation_paused))
        assertNoSnackbar()
        assertEquals(
            listOf(FIRST_SUGGESTION to "later", NEXT_SUGGESTION to "already_done"),
            feed.feedback.map { it.getValue("snapshot").jsonObject.str("id") to it.str("kind") },
        )
    }

    @Test
    fun switchFailureConsumesTheInterruptedConfirmationAndKeepsANewerNotice() {
        openFeed()
        for (next in listOf(NEXT_SUGGESTION_TITLE, str(R.string.for_you_automation_paused))) {
            handleLater()
            awaitText(next)
        }
        val chats = feed.composer.chats
        val automation = WorkflowApiFixture(chats).schedule(PAUSED_AUTOMATION, enabled = true)
        chats.interceptCommandPath("/api/workflow-automations/$PAUSED_AUTOMATION") {
            automation.toJsonResponse()
        }
        text(str(R.string.for_you_enable)).scrollAndClick()
        val confirmation = str(R.string.for_you_automation_enabled)
        awaitText(confirmation)
        val interrupted = compose.runOnIdle { checkNotNull(forYouModel().state.value.notice) }
        tapUnavailableWorkspaceNotification()
        awaitText(str(R.string.auth_switch_workspace_failed))
        text(confirmation).assertDoesNotExist()
        onIdle {
            val model = forYouModel()
            assertNull(model.state.value.notice)
            model.chatUnavailable()
            model.dismissNotice(interrupted)
        }
        val newer = str(R.string.for_you_chat_failed)
        text(newer).assertDoesNotExist()
        advance(5_300)
        assertDisplayedWithout(text(newer), text(confirmation))
    }

    @Test
    fun failedFeedbackRestartsTheRefreshInterruptedByTheAction() {
        openFeed()
        val fixture = feed
        val refreshFailure = label(R.string.for_you_read_failed)
        fixture.cardsFailureStatus = 400
        reloadFeed()
        awaitText(refreshFailure)
        text(FIRST_SUGGESTION_TITLE).assertExists()
        val refreshedTitle = "Updated interview next steps"
        fixture.firstSuggestionTitle = refreshedTitle
        fixture.cardsFailureStatus = null
        reloadFeed()
        awaitText(refreshedTitle)
        text(refreshFailure).assertDoesNotExist()
        val refreshGate = LatchGate()
        fixture.beforeCards = { refreshGate.hold() }
        releaseLatches(refreshGate.release) {
            compose.runOnIdle { forYouModel().load() }
            compose.waitUntil(10_000) { refreshGate.started.count == 0L }
            fixture.empty = true
            fixture.failFeedback = true
            handleLater()
            compose.waitUntil(10_000) { fixture.feedback.isNotEmpty() }
        }
        awaitText(label(R.string.for_you_empty))
    }

    @Test
    fun aLateSourceReadCannotRestoreAConfirmedRemovedChat() {
        val earlierLookup = CompletableDeferred<Job>()
        val releaseEarlierLookup = CompletableDeferred<Unit>()
        application.afterSourceResponse = { source ->
            if (source != null && earlierLookup.complete(currentCoroutineContext().job))
                releaseEarlierLookup.await()
        }
        val source = sourceChip
        completeOnExit(releaseEarlierLookup) {
            openFeed()
            waitUntilMainIdle { earlierLookup.isCompleted }
            feed.missingSource = true
            source.scrollAndClick()
            awaitText(label(R.string.for_you_chat_failed))
            text(label(UiR.string.okou_retry)).assertDoesNotExist()
            assertMissing(source, text("Continue in the original chat"))
        }
        val earlierJob = runBlocking { earlierLookup.await() }
        waitUntilMainIdle { earlierJob.isCompleted }
        source.assertDoesNotExist()
        text("Start a new chat and send").assertExists()
    }

    @Test
    fun deletedCustomTargetCreatesAChatAndKeepsTheWorkspaceDraft() {
        val fixture = feed
        val path = "/api/chat-drafts/composer"
        val workspaceDraft = ai.okou.android.chat.plainDraftDocument("Keep these notes")
        fixture.composer.drafts[path] = workspaceDraft
        openFeed()
        dockWrite.performClick()
        awaitDestination("Personal chat")
        tag("message_input").performTextInput(SUGGESTION_NOTE)
        fixture.missingSource = true
        desc(label(UiR.string.composer_send)).performClick()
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
        val feedback = dockDismiss
        val menu = tag("workspace_popup")
        feedback.pressEnter()
        awaitText(label(R.string.for_you_feedback_title))
        menu.press(Key.Escape)
        menu.assertDoesNotExist()
        feedback.assertIsFocused()
        // The title can remain above the viewport when the trigger was scrolled into view.
        text(FIRST_SUGGESTION_TITLE).assertExists()
        assertTrue(fixture.feedback.isEmpty())
        feedback.pressEnter()
        text(label(R.string.for_you_feedback_done)).scrollAndClick()
        // The menu is gone with the choice; what went wrong is said on the page, over the card.
        awaitText(label(R.string.for_you_action_failed))
        menu.assertDoesNotExist()
        text(FIRST_SUGGESTION_TITLE).assertExists()
        fixture.cardsFailureStatus = 400
        reloadFeed()
        waitIdle(10_000) { forYouModelOrNull()?.state?.value?.refreshFailure != null }
        val refreshedTitle = "Prepare the updated research plan"
        val releaseRefresh = CountDownLatch(1)
        fixture.beforeCards = { releaseRefresh.await() }
        fixture.nextSuggestionTitle = refreshedTitle
        fixture.cardsFailureStatus = null
        fixture.failFeedback = false
        releaseLatches(releaseRefresh) {
            text(label(UiR.string.okou_retry)).assertDoesNotExist()
            feedback.assertIsEnabled().pressEnter()
            text(label(R.string.for_you_feedback_done)).scrollAndAssertDisplayed().pressEnter()
            awaitText(NEXT_SUGGESTION_TITLE)
        }
        // The cached next card can appear before the recovery refresh clears its failure.
        awaitText(refreshedTitle)
        assertNoSnackbar()
        assertEquals(2, fixture.feedback.size)
        assertEquals(fixture.feedback[0], fixture.feedback[1])
        assertNotNull(fixture.feedback[0]["snapshot"])
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aRetainedSourceClickCannotOpenThePreviousChatAfterInPlaceRefresh() {
        val fixture = feed
        openFeed()
        awaitDescription(str(R.string.for_you_source_named, "Personal chat")).assertIsDisplayed()
        assertEquals(listOf(CHAT_PERSONAL), fixture.sourceReads)
        val outdatedSourceClick = sourceChip.clickAction()

        // Keep CHAT_PERSONAL as customOption.threadId while the first option moves to
        // CHAT_IN_PROJECT.
        fixture.firstPresetThread = CHAT_IN_PROJECT
        fixture.firstSuggestionTitle = "Updated interview follow-up"
        // Deliver the old source click after the model refreshes but before recomposition rebinds
        // it.
        compose.runWithManualClock {
            val model = reloadFeed()
            waitUntilMainIdle {
                val card = model.state.value.current as? ForYouCard.Suggestion
                card?.content?.title == fixture.firstSuggestionTitle
            }
            text(FIRST_SUGGESTION_TITLE).assertExists()
            compose.runOnIdle {
                assertTrue(outdatedSourceClick())
                assertFalse(model.state.value.busy)
                assertNull(model.state.value.openChat)
            }
        }

        awaitText(fixture.firstSuggestionTitle)
        awaitDescription(str(R.string.for_you_source_named, "Project chat")).assertIsDisplayed()
        assertNoSnackbar()
        tag("conversation").assertDoesNotExist()
        assertEquals(1, fixture.sourceReads.count { it == CHAT_PERSONAL })
        sourceChip.scrollAndClick()
        awaitConversation("Project chat")
        assertTrue(fixture.sourceReads.count { it == CHAT_IN_PROJECT } >= 2)
    }

    private fun SemanticsNodeInteraction.pressEnter() =
        focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouDirectionRootTest : ForYouRootFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w412dp-h470dp")
    fun theDirectionEditorStaysVisibleWhenTheImeFillsAShortWindow() =
        assertDirectionEditorAvoidsTallIme()

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h490dp")
    fun theDirectionEditorStaysVisibleWhenTheImeLeavesLittleSpaceInARegularWindow() =
        assertDirectionEditorAvoidsTallIme(withAttachment = true)

    @Test
    @Config(qualifiers = "en-rUS-w920dp-h490dp")
    fun theDirectionEditorReclaimsTheDetailToolbarSpaceInATwoPaneWindow() =
        assertDirectionEditorAvoidsTallIme(keepListPane = true)

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h470dp")
    fun theLargeDirectionDestinationStaysBelowTheStatusBarWithTheImeOpen() = withLargeText {
        assertDirectionEditorAvoidsTallIme()
    }

    private fun assertDirectionEditorAvoidsTallIme(
        keepListPane: Boolean = false,
        withAttachment: Boolean = false,
    ) {
        openFeed()
        dockWrite.performClick()
        awaitDestination("Personal chat")
        val toolbar = desc(label(UiR.string.okou_back))
        val input = tag("message_input")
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
            onIdle {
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
        assertDisplayedWithout(input, toolbar)
        awaitDestination("Personal chat")
        val destination = unmergedTag("composer_destination")
        val destinationBounds = destination.bounds()
        val inputCard = tag("chat_input_card").bounds()
        val diagnostic = "Destination crosses the status bar: $destinationBounds"
        assertTrue(diagnostic, destinationBounds.top >= 24.dp)
        assertEquals(6f, (inputCard.top - destinationBounds.bottom).value, 1f)
        if (keepListPane) tag("for_you_entry").assertIsDisplayed()
        if (attachment != null) {
            desc(label(ComposerR.string.chat_attachment_count, 1)).assertDisplayedAndClick()
            attachment.assertIsDisplayed()
        }
        setImeHeight(0.dp)
        if (attachment != null) {
            attachment.assertIsDisplayed()
            text(label(UiR.string.chat_attachment_done)).performClick()
            // A failed file's chip is as tall as on iOS; in a short window its top scrolls in.
            tag("chat-draft-attachments").performScrollTo()
            attachment.assertIsDisplayed()
            input.assertTextContains(SUGGESTION_NOTE)
        }
        assertDisplayed(toolbar, input)
        if (attachment != null) {
            setImeHeight(250.dp)
            toolbar.assertIsDisplayed()
            awaitDestination("Personal chat")
            val visibleDestination = destination.bounds()
            // The attachment row stands above the card, and the destination above both.
            val visibleCard = tag("chat_composer").fetchSemanticsNode().boundsInRoot
            val visibleCardTop = with(compose.density) { visibleCard.top.toDp() }
            val message = "Destination overlaps the visible toolbar: $visibleDestination"
            assertTrue(message, visibleDestination.top >= toolbar.bounds().bottom)
            assertEquals(6f, (visibleCardTop - visibleDestination.bottom).value, 1f)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun returningToEditRejectsALateSkipConfirmation() {
        openFeed()
        openDirectionEditor()
        input.performTextInput(SUGGESTION_NOTE)
        val attachment = addUnreadableDirectionAttachment().assertIsEnabled()
        send.performClick()
        val title = str(ComposerR.string.composer_skip_attachments_title)
        awaitText(title)
        val edit = text(str(ComposerR.string.composer_skip_attachments_edit)).clickAction()
        val proceed = text(str(ComposerR.string.composer_skip_attachments_send)).clickAction()
        onIdle {
            assertTrue(edit())
            assertTrue(proceed())
        }

        text(title).assertDoesNotExist()
        input.assertTextContains(SUGGESTION_NOTE)
        attachment.assertIsDisplayed()
        assertTrue(feed.composer.requests.none { it.path == "/api/chat/events" })

        send.assertEnabledAndClick()
        awaitText(title)
        text(str(ComposerR.string.composer_skip_attachments_send)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.str("prompt"))
        assertTrue(accepted.parts().none { it.str("type") == "file" })
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun skippedDirectionAttachmentStaysRemovedAfterRejectionAndResend() {
        openFeed()
        dockWrite.performClick()
        awaitDestination("Personal chat")
        tag("message_input").performTextInput(SUGGESTION_NOTE)
        val attachment = addUnreadableDirectionAttachment().assertIsEnabled()
        val submissionGate = LatchGate()
        feed.composer.rejectSend = true
        feed.composer.beforeSendReturn = { submissionGate.hold() }
        releaseLatches(submissionGate.release) {
            desc(label(UiR.string.composer_send)).performClick()
            awaitText(label(ComposerR.string.composer_skip_attachments_title))
            text(label(ComposerR.string.composer_skip_attachments_send)).performClick()
            waitUntilMainIdle { submissionGate.started.count == 0L }
            attachment.assertDoesNotExist()
        }
        awaitText(label(UiR.string.composer_first_send_rejected))
        tag("message_input").assertTextContains(SUGGESTION_NOTE)
        attachment.assertDoesNotExist()
        assertTrue(feed.composer.inputs.isEmpty())
        feed.composer.rejectSend = false
        desc(label(UiR.string.composer_send)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(2, feed.composer.requests.count { it.path == "/api/chat/events" })
        val send = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, send.str("threadId"))
        val parts = send.getValue("userMessage").jsonObject.getValue("parts").jsonArray
        assertTrue(parts.none { it.jsonObject.str("type") == "file" })
        val note = parts[1].jsonObject.getValue("note").jsonArray.single().jsonObject
        assertEquals(SUGGESTION_NOTE, note.str("text"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun retryingAPreparedDraftUsesItsOriginalChatAfterThePresetChanges() {
        val fixture = feed
        val draftWriteGate = LatchGate()
        fixture.composer.beforeDraftWrite = { draftWriteGate.hold() }
        fixture.failConsume = true
        releaseLatches(draftWriteGate.release) {
            openFeed()
            val option = text("Continue in the original chat")
            option.scrollAndClick()
            awaitText(str(R.string.for_you_action_failed))
            assertEquals(1, fixture.consumes.size)
            waitUntilMainIdle(idleMillis = 500) { draftWriteGate.started.count == 0L }
            fixture.firstPresetThread = null
            fixture.firstSuggestionTitle = "Updated interview follow-up"
            fixture.failConsume = false
            reloadFeed()
            awaitText("Updated interview follow-up")
            option.scrollAndClick()
            waitUntilMainIdle { fixture.consumes.size >= 2 || fixture.composer.inputs.isNotEmpty() }
            assertTrue(fixture.composer.inputs.isEmpty())
            assertTrue(fixture.composer.created.isEmpty())
            awaitConversation("Personal chat")
            input.assertTextContains("Sort the interview notes into next steps.")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun retryingAPreparedDraftSettlesTheCardWhenItsOriginalChatIsGone() {
        val fixture = feed
        fixture.failConsume = true
        openFeed()
        val option = text("Continue in the original chat")
        option.scrollAndClick()
        awaitText(str(R.string.for_you_action_failed))
        assertEquals(1, fixture.consumes.size)
        fixture.missingSource = true
        fixture.failConsume = false
        back.performClick()
        openFeed()
        awaitUnavailableSource(CHAT_PERSONAL)
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        option.scrollAndClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(2, fixture.consumes.size)
        assertTrue(fixture.composer.created.isEmpty())
        assertTrue(fixture.composer.inputs.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun retryingAnAcceptedPresetDoesNotSwitchItToACurrentChatDraft() =
        assertRetryingAcceptedPresetKeepsOriginalSend {
            reloadFeed()
            awaitText("Updated interview follow-up")
        }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun retryingAnAcceptedPresetSettlesWhenRefreshedSourceChatIsGone() =
        assertRetryingAcceptedPresetKeepsOriginalSend { fixture ->
            fixture.missingSource = true
            back.performClick()
            openFeed("Updated interview follow-up")
            awaitUnavailableSource(CHAT_PERSONAL)
            text(str(UiR.string.okou_retry)).assertDoesNotExist()
        }

    private fun assertRetryingAcceptedPresetKeepsOriginalSend(
        beforeRetry: (ForYouApiFixture) -> Unit,
    ) {
        val fixture = feed
        fixture.firstPresetThread = null
        fixture.failConsume = true
        openFeed()
        val option = text("Continue in the original chat")
        option.scrollAndClick()
        awaitText(str(R.string.for_you_action_failed))
        assertEquals(1, fixture.consumes.size)
        val sentInput = fixture.composer.inputs.values.single()
        fixture.firstPresetThread = CHAT_PERSONAL
        fixture.firstSuggestionTitle = "Updated interview follow-up"
        fixture.failConsume = false
        beforeRetry(fixture)
        option.scrollAndClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertNoSnackbar()
        assertEquals(listOf(sentInput), fixture.composer.inputs.values.toList())
        assertEquals(1, fixture.composer.created.size)
        assertEquals(2, fixture.consumes.size)
        assertTrue(fixture.composer.drafts.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun changingOnlyTheBackgroundRejectsTheOldSendAndKeepsTheNote() {
        openFeed()
        openDirectionEditor()
        input.performTextInput(SUGGESTION_NOTE)
        val previousSend = send.clickAction()
        val quote = "The latest interviews highlighted notification settings."
        compose.runWithManualClock {
            val model = refreshDirectionQuote(quote)
            onIdle {
                assertTrue(previousSend())
                assertFalse(model.state.value.busy)
            }
        }

        input.assertTextContains(SUGGESTION_NOTE)
        assertTrue(feed.composer.inputs.isEmpty())
        send.assertEnabledAndClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.str("prompt"))
        assertEquals(quote, accepted.parts()[1].str("quote"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aNewBackgroundRequiresANewAttachmentConfirmation() {
        openFeed()
        openDirectionEditor()
        input.performTextInput(SUGGESTION_NOTE)
        val attachment = addUnreadableDirectionAttachment()
        val title = str(ComposerR.string.composer_skip_attachments_title)
        val confirm = text(str(ComposerR.string.composer_skip_attachments_send))
        send.performClick()
        awaitText(title)
        confirm.assertIsEnabled()

        val quote = "Use the revised setup notes."
        refreshDirectionQuote(quote)
        waitGone(hasText(title), 8_000)
        confirm.assertDoesNotExist()
        input.assertTextContains(SUGGESTION_NOTE)
        attachment.assertIsDisplayed()
        assertTrue(feed.composer.requests.none { it.path == "/api/chat/events" })

        send.performClick()
        awaitText(title)
        confirm.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(quote, accepted.parts()[1].str("quote"))
        assertEquals(SUGGESTION_NOTE, accepted.str("prompt"))
        assertTrue(accepted.parts().none { it.str("type") == "file" })
    }

    private fun refreshDirectionQuote(quote: String): ForYouModel {
        val previous = compose.runOnIdle { forYouModel().state.value.current }
        feed.revisedDirectionQuote = quote
        val model = reloadFeed()
        waitUntilMainIdle { model.state.value.current != previous }
        return model
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun refreshingTheDirectionTargetKeepsTheNoteAndIgnoresThePreviousSend() {
        openFeed()
        openDirectionEditor()
        input.performTextInput(SUGGESTION_NOTE)
        val previousSend = send.clickAction()

        feed.firstDirectionThread = null
        feed.firstSuggestionTitle = "Plan a separate follow-up"
        compose.runWithManualClock {
            val model = reloadFeed()
            waitUntilMainIdle {
                val card = model.state.value.current as? ForYouCard.Suggestion
                card?.content?.title == feed.firstSuggestionTitle
            }
            text(FIRST_SUGGESTION_TITLE).assertExists()
            compose.runOnIdle { assertTrue(previousSend()) }
        }

        tag("composer_destination").assertDoesNotExist()
        input.assertTextContains(SUGGESTION_NOTE)
        assertTrue(feed.composer.created.isEmpty())
        assertTrue(feed.composer.inputs.isEmpty())
        send.assertEnabledAndClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(feed.composer.created.single()["clientThreadId"], accepted["threadId"])
        assertEquals(SUGGESTION_NOTE, accepted.str("prompt"))
    }

    @Test
    fun closingTheEditorDuringADestinationRefreshKeepsItClosedAndPreservesTheNote() {
        feed.firstDirectionThread = null
        feed.firstPresetThread = null
        openFeed()
        openDirectionEditor(null)
        input.performTextInput(SUGGESTION_NOTE)

        val lookup = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        application.afterSourceResponse = {
            if (lookup.complete(Unit)) release.await()
        }
        completeOnExit(release) {
            feed.firstDirectionThread = CHAT_PERSONAL
            feed.firstSuggestionTitle = "Continue the interview follow-up"
            reloadFeed()
            waitUntilMainIdle { lookup.isCompleted }
            closeDirection()
        }

        awaitText(feed.firstSuggestionTitle)
        input.assertDoesNotExist()
        openDirectionEditor()
        input.assertTextContains(SUGGESTION_NOTE)
        assertTrue(feed.composer.inputs.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aRetainedPresetClickCannotSendAnOutdatedOption() {
        val fixture = feed
        fixture.firstPresetThread = null
        openFeed()
        val option = node(hasText("Continue in the original chat") and isEnabled())
        option.performScrollTo()
        val outdatedClick =
            checkNotNull(option.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        fixture.firstPresetThread = CHAT_PERSONAL
        fixture.firstSuggestionTitle = "Updated interview follow-up"
        // Deliver the old click after the model refreshes but before recomposition rebinds it.
        compose.runWithManualClock {
            val model = reloadFeed()
            waitUntilMainIdle {
                val card = model.state.value.current as? ForYouCard.Suggestion
                card?.content?.title == fixture.firstSuggestionTitle
            }
            text(FIRST_SUGGESTION_TITLE).assertExists()
            compose.runOnIdle { assertTrue(outdatedClick()) }
        }
        awaitText(fixture.firstSuggestionTitle)
        compose.waitUntil(10_000) { option.fetchSemanticsNodeOrNull() != null }
        assertTrue(fixture.consumes.isEmpty())
        option.scrollAndClick()
        waitUntilMainIdle { fixture.consumes.isNotEmpty() || fixture.composer.inputs.isNotEmpty() }
        assertTrue(fixture.composer.inputs.isEmpty())
        assertTrue(fixture.composer.created.isEmpty())
        awaitConversation("Personal chat")
        input.assertTextContains("Sort the interview notes into next steps.")
    }

    @Test
    fun editingAndSendingAPresetKeepsTheDestinationReferencesInPlace() {
        val fixture = feed
        val path = "/api/chat-threads/$CHAT_PERSONAL/draft"
        val presetSource = parseJsonObject("""{"type":"source","kind":"slack"}""")
        fixture.presetSource = presetSource
        fixture.composer.drafts[path] =
            parseJsonObject(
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

        openFeed()
        text("Continue in the original chat").scrollAndClick()
        awaitConversation("Personal chat")
        val original = "Sort the interview notes into next steps.\n\nMy next step after the call"
        val firstEdit = original.replace("My next step", "My revised next step")
        input.assertTextContains(original)
        input.performTextReplacement(firstEdit)
        input.performTextReplacement("$firstEdit this week")
        waitUntilMainIdle(idleMillis = 500) {
            fixture.composer.drafts[path].toString().contains("after the call this week")
        }
        fun assertReferencedText(parts: JsonArray) {
            val suggestionContext =
                parts.map { it.jsonObject }.single { it.str("type") == "additional_info" }
            val expectedText = "Suggested action source context: $presetSource"
            assertEquals(expectedText, suggestionContext.str("text"))
            assertTrue(parts.none { it.jsonObject.str("type") == "source" })
            val tail = parts.takeLast(4).map { it.jsonObject }
            assertEquals("My revised next step", tail[0].str("text"))
            assertEquals(CHAT_IN_PROJECT, tail[1].str("threadId"))
            assertEquals(HISTORY_RUN, tail[1].str("runId"))
            assertEquals(" after the call this week", tail[2].str("text"))
            assertEquals(CHAT_EVENT, tail[3].str("fileId"))
        }
        val merged = checkNotNull(fixture.composer.drafts[path])
        val mergedParts = merged.getValue("draftUserMessage").jsonObject.getValue("parts").jsonArray
        assertReferencedText(mergedParts)
        assertEquals(1, fixture.consumes.size)
        assertTrue(fixture.composer.inputs.isEmpty())
        desc(label(UiR.string.composer_send)).performClick()
        compose.waitUntil(10_000) { fixture.composer.inputs.isNotEmpty() }
        val sent = fixture.composer.inputs.values.single()
        assertReferencedText(sent.getValue("userMessage").jsonObject.getValue("parts").jsonArray)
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
        onIdle {
            checkNotNull(compose.activity.sessionModel().uiState.value.ready?.composer)
                .addAttachments(DraftInput(target.key), listOf(selection))
        }
        val attachment = desc("unavailable.txt")
        attachment.awaitStateDescription(label(ComposerR.string.chat_attachment_failed))
        return attachment
    }
}
