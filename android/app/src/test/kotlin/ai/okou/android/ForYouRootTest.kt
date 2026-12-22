package ai.okou.android

import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.foryou.ForYouCard
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouService
import android.graphics.Insets
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import android.view.WindowInsets
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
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
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.IOException
import java.io.InputStream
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

internal abstract class ForYouRootFixture : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()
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

    protected fun label(id: Int, vararg args: Any) = str(id, *args)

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

    protected fun withHardwareKeyboard(run: () -> Unit) {
        compose.withKeyboardInput(block = run)
    }

    protected fun withLargeText(check: () -> Unit) {
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            check()
        }
    }

    protected fun SemanticsNodeInteraction.awaitStateDescription(description: String) {
        compose.waitUntil(10_000) {
            fetchSemanticsNodeOrNull()?.config?.getOrElse(SemanticsProperties.StateDescription) {
                ""
            } == description
        }
    }

    protected fun forYouModelOrNull(): ForYouModel? =
        ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready?.forYou

    protected fun forYouModel(): ForYouModel = checkNotNull(forYouModelOrNull())

    protected fun awaitUnavailableSource(threadId: String) {
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                threadId in forYouModelOrNull()?.state?.value?.unavailableSources.orEmpty()
            }
        }
    }

    protected fun waitUntilMainIdle(idleMillis: Long = 0, condition: () -> Boolean) {
        compose.waitUntil(10_000) {
            val mainLooper = shadowOf(Looper.getMainLooper())
            if (idleMillis > 0) mainLooper.idleFor(idleMillis, TimeUnit.MILLISECONDS)
            else mainLooper.idle()
            condition()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouChromeAndNavigationRootTest : ForYouRootFixture() {
    private val input
        get() = tag("message_input")

    private val send
        get() = desc(label(UiR.string.composer_send))

    private val optionsButton
        get() = tag("chat-options-button")

    private val notesAttachment
        get() = desc("notes.txt")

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
    fun singleLineScaledFilterHeaderMatchesForYouHeightAtLargeFontScale() = withLargeText {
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
        val backToInbox =
            compose.onNodeWithText(label(R.string.chat_back_to_inbox), useUnmergedTree = true)
        assertEquals(1, backToInbox.textLayoutResult().lineCount)
        assertEquals(forYou.top, unreadHeader.top)
        assertEquals(forYou.bottom, unreadHeader.bottom)
        assertEquals(inboxProject.top, unreadProject.top)
    }

    @Test
    fun savingSystemUpdatesRefreshesUnreadAndKeepsTheDeliveredCard() {
        val proactive = application.proactive
        feed.composer.chats.interceptCommandPath("/api/feed/summary") {
            if (!proactive.systemUpdates) jsonResponse("""{"unreadCount":2,"hasUnread":true}""")
            else null
        }
        application.releaseSummary.countDown()
        compose.onNodeWithTag("for_you_entry").awaitStateDescription("3 unread cards")

        compose.openChatListSettings()
        compose
            .onNodeWithText(label(SettingsR.string.settings_proactive_services))
            .performScrollTo()
            .performClick()
        val systemUpdates = compose.onNodeWithText(label(SettingsR.string.settings_system_updates))
        compose.waitUntil(10_000) { systemUpdates.fetchSemanticsNodeOrNull() != null }
        systemUpdates.performScrollTo().performClick()
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()
        compose.onNodeWithTag("for_you_entry").awaitStateDescription("2 unread cards")

        openFeed()
        repeat(2) {
            compose.onNodeWithContentDescription(label(R.string.for_you_next)).performClick()
        }
        awaitText(label(R.string.for_you_automation_paused, "Interview summary"))
    }

    @Test
    fun sourceReturnRestoresSourceButtonFocusAfterPredictiveBackCommit() = withHardwareKeyboard {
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

        back.assertSlides(conversation)
        back.commit()
        awaitText(FIRST_SUGGESTION_TITLE)
        conversation.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.for_you_source), substring = true).assertIsFocused()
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

    @Test
    fun keyboardSwipeToNextCardSettlesWithoutSnappingBackAndKeepsInactiveCardUnfocusable() =
        withHardwareKeyboard {
            openFeed()
            val firstTitle = text(FIRST_SUGGESTION_TITLE)
            firstTitle.assertIsFocused()
            // Focus can arrive before the test server receives the first read.
            compose.waitUntil("first card read", 10_000) { feed.reads.isNotEmpty() }
            assertEquals(listOf(FIRST_SUGGESTION), feed.reads)

            // Partial drag exposes card 1 alongside card 0; inactive card 1 stays hidden and
            // rejects focus entry even on its enabled buttons while card 0 remains active.
            val cards = tag("for_you_card_pager")
            cards.performTouchInput {
                down(center)
                moveBy(Offset(-width * 0.35f, 0f))
            }
            text(NEXT_SUGGESTION_TITLE, useUnmergedTree = true).assertIsDisplayed()
            text(NEXT_SUGGESTION_TITLE).assertDoesNotExist()
            val card1Buttons =
                compose.onAllNodes(
                    hasClickAction() and
                        hasAnyDescendant(hasText(label(R.string.for_you_feedback))),
                    useUnmergedTree = true,
                )
            val card1Feedback = card1Buttons[1]
            card1Feedback.performSemanticsAction(SemanticsActions.RequestFocus) {
                assertFalse(it())
            }
            card1Feedback.assertIsNotFocused()
            firstTitle.assertIsDisplayed().assertIsFocused()

            // Completing the swipe settles cleanly on card 1 and moves keyboard focus there.
            cards.performTouchInput {
                moveBy(Offset(-width * 0.40f, 0f))
                up()
            }
            awaitText(NEXT_SUGGESTION_TITLE)
            compose.waitUntil("second card read", 10_000) { feed.reads.size >= 2 }
            assertEquals(listOf(FIRST_SUGGESTION, NEXT_SUGGESTION), feed.reads)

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
        val failure = hasText(label(R.string.composer_first_send_rejected))
        val sheet = hasAnyAncestor(hasTestTag("connector-sheet"))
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
        startDirectionDraft(label(UiR.string.composer_new), withAttachment = true)
        sendAndFail()
        awaitText(revisedTitle)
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
            desc(label(R.string.for_you_hide_editor)).performClick()
            openDirection("Personal chat")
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
        awaitIdlingText(label(R.string.composer_first_send_rejected))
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
        desc(label(R.string.for_you_previous)).assertIsNotEnabled()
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
            compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty(),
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

    private fun awaitForYouEntry(): DpRect {
        val entry = tag("for_you_entry")
        compose.waitUntil(10_000) { entry.fetchSemanticsNodeOrNull() != null }
        return entry.assertIsDisplayed().getUnclippedBoundsInRoot()
    }

    private fun awaitProjectBounds(): DpRect {
        awaitText("Research")
        return text("Research").assertIsDisplayed().getUnclippedBoundsInRoot()
    }

    private fun selectFilter(labelId: Int) {
        desc(label(R.string.chat_filter)).performClick()
        text(label(labelId)).performClick()
    }

    private fun filterHeadingRowBounds(): DpRect =
        tag("chat_filter_heading_row").assertIsDisplayed().getUnclippedBoundsInRoot()

    private fun startDirectionDraft(
        destination: String = "Personal chat",
        withAttachment: Boolean = false,
        checkFocus: Boolean = false,
    ) {
        openFeed()
        openDirection(destination)
        if (checkFocus) input.assertIsFocused()
        input.performTextInput(SUGGESTION_NOTE)
        if (withAttachment) addUploadedAttachment()
    }

    private fun startRejectedNewDirection() {
        feed.firstDirectionThread = null
        feed.composer.rejectCreate = true
        startDirectionDraft(label(UiR.string.composer_new))
        sendAndFail()
    }

    private fun sendAndFail() {
        send.performClick()
        assertFailureKeepsNote()
    }

    private fun returnAndAssertDraft(selection: TextRange, expectUnfocused: Boolean = false) {
        desc(label(UiR.string.okou_back)).performClick()
        awaitDestination("Personal chat")
        compose.waitForIdle()
        if (expectUnfocused) input.assertIsNotFocused()
        input
            .assertTextContains(SUGGESTION_NOTE)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection))
        notesAttachment.assertIsDisplayed()
        assertTrue(sentRequests().isEmpty())
    }

    private fun overrideChatResponse(handler: (RecordedRequest) -> MockResponse?): () -> Unit {
        val chat = feed.composer.chats
        val previous = chat.commandResponse
        chat.commandResponse = { req -> handler(req) ?: previous(req) }
        return { chat.commandResponse = previous }
    }

    private fun withComposer(block: (ChatComposerModel) -> Unit) = compose.runOnIdle {
        val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
        block(checkNotNull(session.uiState.value.ready?.composer))
    }

    private fun openDirection(destination: String) {
        text(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination(destination)
    }

    private fun assertFailureKeepsNote() {
        val message = label(R.string.composer_first_send_rejected)
        awaitText(message)
        compose.onAllNodes(hasText(message)).assertCountEquals(1)
        text(label(UiR.string.okou_retry)).assertDoesNotExist()
        val notice = text(message).getUnclippedBoundsInRoot()
        val editor = tag("chat_input_card").getUnclippedBoundsInRoot()
        assertTrue(notice.bottom <= editor.top)
        input.assertIsEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsEnabled()
        optionsButton.assertIsEnabled()
    }

    private fun assertChecking() {
        assertNoSnackbar()
        text(label(UiR.string.okou_retry)).assertDoesNotExist()
        awaitDestination("Personal chat")
        input.assertIsNotEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsNotEnabled()
        optionsButton.assertIsDisplayed().assertIsNotEnabled()
        notesAttachment.assertIsDisplayed()
        desc(label(R.string.chat_attachment_remove, "notes.txt")).assertIsNotEnabled()
    }

    private fun awaitIdlingText(label: String) =
        waitUntilMainIdle(200) { text(label).fetchSemanticsNodeOrNull() != null }

    private fun sentRequests() =
        feed.composer.requests
            .filter { it.path == "/api/chat/events" }
            .map { it.body.clone().readUtf8() }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.parts() =
        getValue("userMessage").jsonObject.getValue("parts").jsonArray.map { it.jsonObject }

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
        val ready =
            label(
                UiR.string.okou_metadata,
                label(R.string.chat_attachment_type_text),
                size,
            )
        compose.waitUntil(10_000) {
            notesAttachment
                .fetchSemanticsNodeOrNull()
                ?.config
                ?.getOrNull(SemanticsProperties.StateDescription) == ready
        }
        notesAttachment.assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRootTest : ForYouRootFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp-mdpi")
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
        val entryNode = compose.onNodeWithTag("for_you_entry")
        entryNode.awaitStateDescription("3 unread cards")
        val entryBounds = entryNode.getUnclippedBoundsInRoot()
        entryNode.performClick()
        awaitText(FIRST_SUGGESTION_TITLE)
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
        val positionStyle = position.textLayoutResult().layoutInput.style
        assertEquals(OkouTypography.labelLarge.fontSize, positionStyle.fontSize)
        assertEquals(OkouTypography.labelLarge.lineHeight, positionStyle.lineHeight)
        assertEquals(OkouTypography.labelLarge.fontWeight, positionStyle.fontWeight)
        assertEquals(colors.onSurfaceVariant, positionStyle.color)
        val positionPixels = position.captureToImage().toPixelMap()
        val positionEdge = positionPixels[0, 0]
        assertTrue(
            "Expected surface ${colors.surface} behind pager position text, got $positionEdge",
            kotlin.math.abs(positionEdge.red - colors.surface.red) <= 1.5f / 255 &&
                kotlin.math.abs(positionEdge.green - colors.surface.green) <= 1.5f / 255 &&
                kotlin.math.abs(positionEdge.blue - colors.surface.blue) <= 1.5f / 255,
        )
        compose
            .onNodeWithContentDescription(label(R.string.for_you_position_description, 1, 3))
            .assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.for_you_previous)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(label(R.string.for_you_next)).assertIsEnabled()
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
        compose
            .onNodeWithContentDescription(label(R.string.for_you_previous))
            .assertIsEnabled()
            .performClick()
        feedback.assertIsDisplayed()
        assertEquals(feedbackTop, feedback.getUnclippedBoundsInRoot().top)
        compose.onNodeWithContentDescription(label(R.string.for_you_next)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION, NEXT_SUGGESTION) }
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()
        entryNode.awaitStateDescription("1 unread card")
        assertEquals(entryBounds, entryNode.getUnclippedBoundsInRoot())
        entryNode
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
        compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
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
        releaseLatches(release) {
            compose.waitUntil(10_000) { entry.fetchSemanticsNodeOrNull() != null }
            entry.performClick()
            compose.waitUntil(10_000) { requested.count == 0L }
            val startedAt = compose.runOnIdle {
                checkNotNull(forYouModel().state.value.initialReadStartedAt)
            }
            compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()
            entry.assertIsDisplayed()
            skeleton.assertDoesNotExist()

            // The read's monotonic clock advances independently of the test clocks.
            val deadline = startedAt + ContentReadFeedbackDelayMillis.milliseconds
            compose.waitUntil(10_000) { deadline.hasPassedNow() }
            compose.runWithManualClock {
                entry.performClick()
                // Keep the reentry window shorter than a fresh skeleton delay.
                compose.mainClock.advanceTimeBy(128)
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
        releaseLatches(releaseRefresh) {
            compose.runOnIdle { forYouModel().load() }
            compose.waitUntil(10_000) { refreshStarted.count == 0L }
            fixture.empty = true
            fixture.failFeedback = true
            compose.onNodeWithText(label(R.string.for_you_later)).performScrollTo().performClick()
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
        val source = compose.onNodeWithText(label(R.string.for_you_source), substring = true)
        try {
            openFeed()
            waitUntilMainIdle { earlierLookup.isCompleted }
            feed.missingSource = true
            source.performScrollTo().performClick()
            awaitText(label(R.string.for_you_chat_failed))
            compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
            source.assertDoesNotExist()
            compose.onNodeWithText("Continue in the original chat").assertDoesNotExist()
        } finally {
            releaseEarlierLookup.complete(Unit)
        }

        val earlierJob = runBlocking { earlierLookup.await() }
        waitUntilMainIdle { earlierJob.isCompleted }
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
        compose.onNodeWithContentDescription(label(UiR.string.composer_send)).performClick()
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
            compose.runOnIdle { forYouModelOrNull()?.state?.value?.refreshFailure != null }
        }
        compose.onNodeWithText(label(R.string.for_you_action_failed)).assertIsDisplayed()

        val refreshedTitle = "Prepare the updated research plan"
        val releaseRefresh = CountDownLatch(1)
        fixture.beforeCards = { releaseRefresh.await() }
        fixture.nextSuggestionTitle = refreshedTitle
        fixture.cardsFailureStatus = null
        fixture.failFeedback = false
        releaseLatches(releaseRefresh) {
            compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
            compose
                .onNodeWithText(label(R.string.for_you_feedback_done))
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
    fun theLargeDirectionDestinationStaysBelowTheStatusBarWithTheImeOpen() = withLargeText {
        assertDirectionEditorAvoidsTallIme()
    }

    private fun assertDirectionEditorAvoidsTallIme(
        keepListPane: Boolean = false,
        withAttachment: Boolean = false,
    ) {
        openFeed()
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination("Personal chat")
        val toolbar = compose.onNodeWithContentDescription(label(UiR.string.okou_back))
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
        releaseLatches(release) {
            compose.onNodeWithContentDescription(label(UiR.string.composer_send)).performClick()
            awaitText(label(R.string.composer_skip_attachments_title))
            compose.onNodeWithText(label(R.string.composer_skip_attachments_send)).performClick()
            waitUntilMainIdle { submitted.count == 0L }
            attachment.assertDoesNotExist()
        }

        awaitText(label(R.string.composer_first_send_rejected))
        compose.onNodeWithTag("message_input").assertTextContains(SUGGESTION_NOTE)
        attachment.assertDoesNotExist()
        assertTrue(feed.composer.inputs.isEmpty())

        feed.composer.rejectSend = false
        compose.onNodeWithContentDescription(label(UiR.string.composer_send)).performClick()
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
        releaseLatches(releaseDraftWrite) {
            openFeed()
            val option = compose.onNodeWithText("Continue in the original chat")
            option.performScrollTo().performClick()
            awaitText(label(R.string.for_you_action_failed))
            assertEquals(1, fixture.consumes.size)
            waitUntilMainIdle(idleMillis = 500) { draftWriteStarted.count == 0L }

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
            compose
                .onNodeWithTag("message_input")
                .assertTextContains("Sort the interview notes into next steps.")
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
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()
        openFeed()
        awaitUnavailableSource(CHAT_PERSONAL)
        compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
        compose.onNodeWithText("Continue in the original chat").performScrollTo().performClick()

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
            compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()
            openFeed("Updated interview follow-up")
            awaitUnavailableSource(CHAT_PERSONAL)
            compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
        }

    private fun assertRetryingAcceptedPresetKeepsOriginalSend(
        beforeRetry: (ForYouApiFixture) -> Unit,
    ) {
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
        beforeRetry(fixture)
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
        compose.runWithManualClock {
            val model = reloadFeed()
            waitUntilMainIdle {
                val card = model.state.value.current as? ForYouCard.Suggestion
                card?.content?.title == fixture.firstSuggestionTitle
            }
            compose.onNodeWithText(FIRST_SUGGESTION_TITLE).assertExists()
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
        compose.onNodeWithContentDescription(label(UiR.string.composer_send)).performClick()
        compose.waitUntil(10_000) { fixture.composer.inputs.isNotEmpty() }
        val sent = fixture.composer.inputs.values.single()
        assertReferencedText(sent.getValue("userMessage").jsonObject.getValue("parts").jsonArray)
    }

    private fun reloadFeed() = compose.runOnIdle { forYouModel().also { it.load() } }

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
        attachment.awaitStateDescription(label(R.string.chat_attachment_reselect))
        return attachment
    }
}
