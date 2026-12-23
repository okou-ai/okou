package ai.okou.android

import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.foryou.ForYouCard
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouService
import android.graphics.Insets
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import android.view.WindowInsets
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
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
        compose.waitUntil(10_000) {
            tag("for_you_entry").fetchSemanticsNodeOrNull() != null
        }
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
        text(label(R.string.for_you_later)).performScrollTo().performClick()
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
        val label = str(R.string.composer_project_destination, str(R.string.for_you_note), name)
        awaitDescription(label).assertIsDisplayed()
        tag("composer_destination")
            .assertIsDisplayed()
            .assertHasNoClickAction()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
    }

    protected fun awaitText(text: String) {
        awaitLabel(text).assertIsDisplayed()
    }

    protected fun SemanticsNodeInteraction.clickAction() =
        checkNotNull(assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)

    protected fun SemanticsNodeInteraction.fetchSemanticsNodeOrNull() =
        try {
            fetchSemanticsNode()
        } catch (_: AssertionError) {
            null
        }

    protected fun assertNoSnackbar() {
        unmergedNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion),
            )
            .assertDoesNotExist()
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

    protected fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    protected fun JsonObject.parts() =
        getValue("userMessage").jsonObject.getValue("parts").jsonArray.map { it.jsonObject }

    protected fun label(id: Int, vararg args: Any) = str(id, *args)

    protected fun withHardwareKeyboard(run: () -> Unit) {
        compose.withKeyboardInput(block = run)
    }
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
        val inboxProject = awaitProjectBounds()
        assertEquals(OkouControl.listRow, forYou.bottom - forYou.top)
        assertEquals(0.dp, inboxProject.top - forYou.bottom)
        val showAll = text(label(R.string.chat_show_all))
        showAll.assertDoesNotExist()
        for (filter in listOf(R.string.chat_unread, R.string.chat_archived, R.string.chat_muted)) {
            selectFilter(filter)
            assertEquals(forYou, awaitForYouEntry())
            showAll.assertIsDisplayed()
            if (filter == R.string.chat_unread)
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
        val inboxProject = awaitProjectBounds()
        assertTrue(
            "Expected a scaled For You row at 2x font scale: $forYou",
            forYou.bottom - forYou.top > OkouControl.listRow,
        )
        assertEquals(0.dp, inboxProject.top - forYou.bottom)
        selectFilter(R.string.chat_unread)
        assertEquals(forYou, awaitForYouEntry())
        assertEquals(inboxProject.top, awaitProjectBounds().top)
        val showAll = unmergedText(label(R.string.chat_show_all))
        assertEquals(1, showAll.textLayoutResult().lineCount)
    }

    @Test
    fun savingSystemUpdatesRefreshesUnreadAndKeepsTheDeliveredCard() {
        val proactive = application.proactive
        feed.composer.chats.interceptCommandPath("/api/feed/summary") {
            if (!proactive.systemUpdates) jsonResponse("""{"unreadCount":2,"hasUnread":true}""")
            else null
        }
        application.releaseSummary.countDown()
        tag("for_you_entry").awaitStateDescription("3 unread cards")
        compose.openChatListSettings()
        text(label(SettingsR.string.settings_proactive_services)).performScrollTo().performClick()
        val systemUpdates = text(label(SettingsR.string.settings_system_updates))
        compose.waitUntil(10_000) { systemUpdates.fetchSemanticsNodeOrNull() != null }
        systemUpdates.performScrollTo().performClick()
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
        source.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
        source.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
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
        tag("chat_list").assertIsDisplayed()
        title.assertDoesNotExist()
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
            firstTitle.assertIsDisplayed().assertIsFocused()
            compose.waitUntil(10_000) { feed.reads == listOf(FIRST_SUGGESTION) }
            unmergedText(NEXT_SUGGESTION_TITLE).assertDoesNotExist()
            // Handling the card from the keyboard brings the next one to the front and moves
            // keyboard focus to its title.
            dockDismiss.performSemanticsAction(SemanticsActions.RequestFocus)
            dockDismiss.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            val later = text(label(R.string.for_you_later)).performScrollTo()
            later.performSemanticsAction(SemanticsActions.RequestFocus)
            later.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            awaitText(NEXT_SUGGESTION_TITLE)
            compose.waitUntil(10_000) {
                feed.reads == listOf(FIRST_SUGGESTION, NEXT_SUGGESTION)
            }
            text(NEXT_SUGGESTION_TITLE).assertIsFocused()
            firstTitle.assertDoesNotExist()
        }

    @Test
    fun unavailableDestinationCheckLeavesTheDirectionUnsentAndEditable() {
        startDirectionDraft()
        val restore = overrideChatResponse { req ->
            if (req.path == "/api/chat-threads/$CHAT_PERSONAL/metadata") {
                jsonResponse("{}").setResponseCode(503)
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
        assertEquals(CHAT_PERSONAL, accepted.string("threadId"))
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
        val failure = hasText(str(R.string.composer_first_send_rejected))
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
        val (first, second) = sentRequests().map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(fixture.composer.created.single()["clientThreadId"], first["threadId"])
        assertNotEquals(first["clientEventId"], second["clientEventId"])
        val accepted = fixture.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.string("threadId"))
        assertEquals(edited, accepted.note())
        val file = accepted.parts().single { it.string("type") == "file" }
        assertEquals(CHAT_EVENT, file.string("fileId"))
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
            val optionsBounds = options.getUnclippedBoundsInRoot()
            val inputBounds = input.getUnclippedBoundsInRoot()
            val originalTap =
                checkNotNull(send.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            send.performClick()
            waitUntilMainIdle(200) { readLatches[0].count == 0L }
            assertChecking()
            assertEquals(optionsBounds, options.getUnclippedBoundsInRoot())
            assertEquals(inputBounds, input.getUnclippedBoundsInRoot())
            compose.runOnIdle {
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
        assertEquals(
            List(2) { "/api/chat-threads/$CHAT_PERSONAL/inputs/$event/status" },
            statusPaths,
        )
        assertEquals(CHAT_PERSONAL, accepted.string("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.note())
        assertTrue(accepted.parts().first().string("text").contains(FIRST_SUGGESTION))
        assertTrue(feed.consumes.isEmpty())
    }

    @Test
    fun anExactRejectionDuringConfirmationRestoresTheOriginalDraft() {
        feed.composer.disconnectSend = true
        feed.composer.inputDisposition = "rejected"
        startDirectionDraft()
        send.performClick()
        awaitIdlingText(str(R.string.composer_first_send_rejected))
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
        compose.runOnIdle {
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
                    jsonResponse(
                        """{"url":"$remote","downloadUrl":"$remote","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                    )
                }
                "/direction-notes" -> jsonResponse("Interview notes")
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
        assertTrue(
            "Expected For You draft preview in detail route rather than Dialog",
            !hasAny(isDialog()),
        )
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

        send.assertIsEnabled().performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.string("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.note())
        assertEquals(
            CHAT_EVENT,
            accepted.parts().single { it.string("type") == "file" }.string("fileId"),
        )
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

    private fun <T> withComposer(block: (ChatComposerModel) -> T) = compose.runOnIdle {
        val session = compose.activity.sessionModel()
        block(checkNotNull(session.uiState.value.ready?.composer))
    }

    private fun assertFailureKeepsNote() {
        val message = str(R.string.composer_first_send_rejected)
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
        desc(str(R.string.chat_attachment_remove, "notes.txt")).assertIsNotEnabled()
    }

    private fun awaitIdlingText(label: String) =
        waitUntilMainIdle(200) { text(label).fetchSemanticsNodeOrNull() != null }

    private fun sentRequests() =
        feed.composer.requests
            .filter { it.path == "/api/chat/events" }
            .map { it.body.clone().readUtf8() }

    private fun JsonObject.note() =
        parts()
            .single { it.string("type") == "feedback" }
            .getValue("note")
            .jsonArray
            .single()
            .jsonObject
            .string("text")

    private fun addUploadedAttachment() {
        val upload = feed.composer.chats.server.url("/put/notes")
        val content = "Interview notes".toByteArray()
        val meta =
            """"id":"$CHAT_EVENT","filename":"notes.txt","contentType":"text/plain","size":${content.size},"url":"/artifacts/66666666666646668666666666666666.txt""""
        val _ = overrideChatResponse { req ->
            when (req.path) {
                "/api/uploads/prepare" ->
                    jsonResponse("""{$meta,"uploadUrl":"$upload","uploadHeaders":{}}""")
                "/put/notes" -> jsonResponse("")
                "/api/uploads/complete" -> jsonResponse("{$meta}")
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
        val entry = tag("for_you_entry").getUnclippedBoundsInRoot()
        val project = text("Research").getUnclippedBoundsInRoot()
        assertEquals(0.dp, project.top - entry.bottom)
        tag("for_you_entry")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        assertEquals(0, fixture.listVisits)
        assertTrue(fixture.reads.isEmpty())
        application.releaseSummary.countDown()
        val entryNode = tag("for_you_entry")
        entryNode.awaitStateDescription("3 unread cards")
        val entryBounds = entryNode.getUnclippedBoundsInRoot()
        entryNode.performClick()
        awaitText(FIRST_SUGGESTION_TITLE)
        // One card stands in front with the dock under it: no pager, no position, no Previous
        // or Next, and the next card is not composed behind the front one.
        assertMissing(tag("for_you_pager"), tag("for_you_card_pager"))
        unmergedText(NEXT_SUGGESTION_TITLE).assertDoesNotExist()
        val write = dockWrite.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        assertEquals(
            label(R.string.for_you_write),
            write.fetchSemanticsNode().config[SemanticsActions.OnClick].label,
        )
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
        val titleBefore = title.getUnclippedBoundsInRoot().top
        rationale.performTouchInput { swipeUp() }
        assertTrue(title.getUnclippedBoundsInRoot().top < titleBefore)
        handleLater()
        awaitText(NEXT_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION, NEXT_SUGGESTION) }
        assertEquals("later", fixture.feedback.single().getValue("kind").jsonPrimitive.content)
        desc(label(UiR.string.okou_back)).performClick()
        entryNode.awaitStateDescription("1 unread card")
        assertEquals(entryBounds, entryNode.getUnclippedBoundsInRoot())
        entryNode
            .assert(
                stateDesc("1 unread card"),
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
        // The reminder keeps its place in the deck, right after the first suggestion.
        handleLater()
        awaitText(label(R.string.for_you_credit_expiry_last_day))
        text(label(R.string.for_you_enable)).assertDoesNotExist()
        // A reminder is settled on its own card, so no dock stands under it.
        dockWrite.assertDoesNotExist()
        dockDismiss.assertDoesNotExist()
        compose.waitUntil(10_000) { EXPIRING_CREDITS in feed.reads }
        // The refreshed deck still holds the reminder second, and it stays in front.
        compose.waitUntil(10_000) {
            compose.runOnIdle { forYouModel().state.value.cards?.map { it.id } } ==
                listOf(NEXT_SUGGESTION, EXPIRING_CREDITS, PAUSED_AUTOMATION)
        }
        val acknowledge = text(label(R.string.for_you_credit_expiry_acknowledge))
        acknowledge.performScrollTo().assertIsDisplayed()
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
        dismissReminder.assertIsEnabled().performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertActionRow(dockWrite, dockDismiss)
        assertEquals(
            listOf(EXPIRING_CREDITS, PAUSED_AUTOMATION, PAUSED_AUTOMATION),
            feed.dismissals,
        )
        assertTrue(feed.consumes.isEmpty())
        assertEquals(
            listOf(FIRST_SUGGESTION to "later"),
            feed.feedback.map { request ->
                request.getValue("snapshot").jsonObject.getValue("id").jsonPrimitive.content to
                    request.getValue("kind").jsonPrimitive.content
            },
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
        fixture.beforeCards = {
            requestGate.hold()
        }
        val entry = tag("for_you_entry")
        val skeleton = desc(str(R.string.for_you_loading))
        releaseLatches(requestGate.release) {
            waitTag("for_you_entry")
            entry.performClick()
            compose.waitUntil(10_000) { requestGate.started.count == 0L }
            val startedAt = compose.runOnIdle {
                checkNotNull(forYouModel().state.value.initialReadStartedAt)
            }
            back.performClick()
            entry.assertIsDisplayed()
            skeleton.assertDoesNotExist()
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
        text(label(R.string.for_you_feedback_done)).performScrollTo().performClick()
        awaitText(label(R.string.for_you_automation_paused))
        assertNoSnackbar()
        assertEquals(
            listOf(FIRST_SUGGESTION to "later", NEXT_SUGGESTION to "already_done"),
            feed.feedback.map { request ->
                request.getValue("snapshot").jsonObject.getValue("id").jsonPrimitive.content to
                    request.getValue("kind").jsonPrimitive.content
            },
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
        val automation =
            WorkflowApiFixture(chats = chats).schedule(PAUSED_AUTOMATION, enabled = true)
        chats.interceptCommandPath("/api/workflow-automations/$PAUSED_AUTOMATION") {
            jsonResponse(automation)
        }
        text(str(R.string.for_you_enable)).performScrollTo().performClick()
        val confirmation = str(R.string.for_you_automation_enabled)
        awaitText(confirmation)
        val interrupted = compose.runOnIdle { checkNotNull(forYouModel().state.value.notice) }
        tapUnavailableWorkspaceNotification()
        awaitText(str(R.string.auth_switch_workspace_failed))
        text(confirmation).assertDoesNotExist()
        compose.runOnIdle {
            val model = forYouModel()
            assertNull(model.state.value.notice)
            model.chatUnavailable()
            model.dismissNotice(interrupted)
        }
        val newer = str(R.string.for_you_chat_failed)
        text(newer).assertDoesNotExist()
        advance(5_300)
        text(newer).assertIsDisplayed()
        text(confirmation).assertDoesNotExist()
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
        fixture.beforeCards = {
            refreshGate.hold()
        }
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
            if (source != null && earlierLookup.complete(currentCoroutineContext().job)) {
                releaseEarlierLookup.await()
            }
        }
        val source = sourceChip
        completeOnExit(releaseEarlierLookup) {
            openFeed()
            waitUntilMainIdle { earlierLookup.isCompleted }
            feed.missingSource = true
            source.performScrollTo().performClick()
            awaitText(label(R.string.for_you_chat_failed))
            text(label(UiR.string.okou_retry)).assertDoesNotExist()
            source.assertDoesNotExist()
            text("Continue in the original chat").assertDoesNotExist()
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
        menu.performKeyInput { pressKey(Key.Escape) }
        menu.assertDoesNotExist()
        feedback.assertIsFocused()
        // The title can remain above the viewport when the trigger was scrolled into view.
        text(FIRST_SUGGESTION_TITLE).assertExists()
        assertTrue(fixture.feedback.isEmpty())
        feedback.pressEnter()
        text(label(R.string.for_you_feedback_done)).performScrollTo().performClick()
        // The menu is gone with the choice; what went wrong is said on the page, over the card.
        awaitText(label(R.string.for_you_action_failed))
        menu.assertDoesNotExist()
        text(FIRST_SUGGESTION_TITLE).assertExists()
        fixture.cardsFailureStatus = 400
        reloadFeed()
        compose.waitUntil(10_000) {
            compose.runOnIdle { forYouModelOrNull()?.state?.value?.refreshFailure != null }
        }
        val refreshedTitle = "Prepare the updated research plan"
        val releaseRefresh = CountDownLatch(1)
        fixture.beforeCards = { releaseRefresh.await() }
        fixture.nextSuggestionTitle = refreshedTitle
        fixture.cardsFailureStatus = null
        fixture.failFeedback = false
        releaseLatches(releaseRefresh) {
            text(label(UiR.string.okou_retry)).assertDoesNotExist()
            feedback.assertIsEnabled().pressEnter()
            text(label(R.string.for_you_feedback_done))
                .performScrollTo()
                .assertIsDisplayed()
                .pressEnter()
            awaitText(NEXT_SUGGESTION_TITLE)
        }
        // The cached next card can appear before the recovery refresh clears its failure.
        awaitText(refreshedTitle)
        assertNoSnackbar()
        assertEquals(2, fixture.feedback.size)
        assertEquals(fixture.feedback[0], fixture.feedback[1])
        assertNotNull(fixture.feedback[0]["snapshot"])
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
        val destination = unmergedTag("composer_destination")
        val destinationBounds = destination.getUnclippedBoundsInRoot()
        val inputCard = tag("chat_input_card").getUnclippedBoundsInRoot()
        assertTrue(
            "Destination crosses the status bar: $destinationBounds",
            destinationBounds.top >= 24.dp,
        )
        assertEquals(6f, (inputCard.top - destinationBounds.bottom).value, 1f)
        if (keepListPane) tag("for_you_entry").assertIsDisplayed()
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
            text(label(R.string.chat_attachment_done)).performClick()
            // A failed file's chip is as tall as on iOS; in a short window its top scrolls in.
            tag("chat-draft-attachments").performScrollTo()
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
            // The attachment row stands above the card, and the destination above both.
            val visibleCard = tag("chat_composer").fetchSemanticsNode().boundsInRoot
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
    fun returningToEditRejectsALateSkipConfirmation() {
        openFeed()
        openDirectionEditor()
        input.performTextInput(SUGGESTION_NOTE)
        val attachment = addUnreadableDirectionAttachment().assertIsEnabled()
        send.performClick()
        val title = str(R.string.composer_skip_attachments_title)
        awaitText(title)
        val edit = text(str(R.string.composer_skip_attachments_edit)).clickAction()
        val proceed = text(str(R.string.composer_skip_attachments_send)).clickAction()
        compose.runOnIdle {
            assertTrue(edit())
            assertTrue(proceed())
        }

        text(title).assertDoesNotExist()
        input.assertTextContains(SUGGESTION_NOTE)
        attachment.assertIsDisplayed()
        assertTrue(feed.composer.requests.none { it.path == "/api/chat/events" })

        send.assertIsEnabled().performClick()
        awaitText(title)
        text(str(R.string.composer_skip_attachments_send)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.string("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.string("prompt"))
        assertTrue(accepted.parts().none { it.string("type") == "file" })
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
        feed.composer.beforeSendReturn = {
            submissionGate.hold()
        }
        releaseLatches(submissionGate.release) {
            desc(label(UiR.string.composer_send)).performClick()
            awaitText(label(R.string.composer_skip_attachments_title))
            text(label(R.string.composer_skip_attachments_send)).performClick()
            waitUntilMainIdle { submissionGate.started.count == 0L }
            attachment.assertDoesNotExist()
        }
        awaitText(label(R.string.composer_first_send_rejected))
        tag("message_input").assertTextContains(SUGGESTION_NOTE)
        attachment.assertDoesNotExist()
        assertTrue(feed.composer.inputs.isEmpty())
        feed.composer.rejectSend = false
        desc(label(UiR.string.composer_send)).performClick()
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
        val draftWriteGate = LatchGate()
        fixture.composer.beforeDraftWrite = {
            draftWriteGate.hold()
        }
        fixture.failConsume = true
        releaseLatches(draftWriteGate.release) {
            openFeed()
            val option = text("Continue in the original chat")
            option.performScrollTo().performClick()
            awaitText(str(R.string.for_you_action_failed))
            assertEquals(1, fixture.consumes.size)
            waitUntilMainIdle(idleMillis = 500) { draftWriteGate.started.count == 0L }
            fixture.firstPresetThread = null
            fixture.firstSuggestionTitle = "Updated interview follow-up"
            fixture.failConsume = false
            reloadFeed()
            awaitText("Updated interview follow-up")
            option.performScrollTo().performClick()
            waitUntilMainIdle {
                fixture.consumes.size >= 2 || fixture.composer.inputs.isNotEmpty()
            }
            assertTrue(fixture.composer.inputs.isEmpty())
            assertTrue(fixture.composer.created.isEmpty())
            awaitText("Personal chat")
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
        option.performScrollTo().performClick()
        awaitText(str(R.string.for_you_action_failed))
        assertEquals(1, fixture.consumes.size)
        fixture.missingSource = true
        fixture.failConsume = false
        back.performClick()
        openFeed()
        awaitUnavailableSource(CHAT_PERSONAL)
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        option.performScrollTo().performClick()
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
        option.performScrollTo().performClick()
        awaitText(str(R.string.for_you_action_failed))
        assertEquals(1, fixture.consumes.size)
        val sentInput = fixture.composer.inputs.values.single()
        fixture.firstPresetThread = CHAT_PERSONAL
        fixture.firstSuggestionTitle = "Updated interview follow-up"
        fixture.failConsume = false
        beforeRetry(fixture)
        option.performScrollTo().performClick()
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
            compose.runOnIdle {
                assertTrue(previousSend())
                assertFalse(model.state.value.busy)
            }
        }

        input.assertTextContains(SUGGESTION_NOTE)
        assertTrue(feed.composer.inputs.isEmpty())
        send.assertIsEnabled().performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.string("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.string("prompt"))
        assertEquals(quote, accepted.parts()[1].string("quote"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aNewBackgroundRequiresANewAttachmentConfirmation() {
        openFeed()
        openDirectionEditor()
        input.performTextInput(SUGGESTION_NOTE)
        val attachment = addUnreadableDirectionAttachment()
        val title = str(R.string.composer_skip_attachments_title)
        val confirm = text(str(R.string.composer_skip_attachments_send))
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
        assertEquals(quote, accepted.parts()[1].string("quote"))
        assertEquals(SUGGESTION_NOTE, accepted.string("prompt"))
        assertTrue(accepted.parts().none { it.string("type") == "file" })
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
        send.assertIsEnabled().performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(feed.composer.created.single()["clientThreadId"], accepted["threadId"])
        assertEquals(SUGGESTION_NOTE, accepted.string("prompt"))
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
        option.performScrollTo().performClick()
        waitUntilMainIdle {
            fixture.consumes.isNotEmpty() || fixture.composer.inputs.isNotEmpty()
        }
        assertTrue(fixture.composer.inputs.isEmpty())
        assertTrue(fixture.composer.created.isEmpty())
        awaitText("Personal chat")
        input.assertTextContains("Sort the interview notes into next steps.")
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
        text("Continue in the original chat").performScrollTo().performClick()
        // The card's source chip names the same chat while the conversation takes its place.
        compose.waitUntil(10_000) {
            val named = compose.onAllNodesWithText("Personal chat")
            (0 until named.fetchSemanticsNodes().size).any { named[it].isDisplayed() } &&
                tag("conversation").fetchSemanticsNodeOrNull() != null
        }
        val input = tag("message_input")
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
        compose.runOnIdle {
            val session = compose.activity.sessionModel()
            checkNotNull(session.uiState.value.ready?.composer)
                .addAttachments(DraftInput(target.key), listOf(selection))
        }
        val attachment = desc("unavailable.txt")
        attachment.awaitStateDescription(label(R.string.chat_attachment_failed))
        return attachment
    }
}
