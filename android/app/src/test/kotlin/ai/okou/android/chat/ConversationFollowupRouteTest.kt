package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ConversationShareCreated
import ai.okou.android.api.generated.ConversationShareVisibility
import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import ai.okou.android.historyEventWire
import ai.okou.android.jsonBody
import ai.okou.android.jsonResponse
import ai.okou.android.releaseLatches
import ai.okou.android.releaseLatchesResult
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal abstract class ConversationRouteTestFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    protected val owners = ViewModelStore()
    protected val fixture = ChatListApiFixture()
    protected var cache: ChatCacheStore? = null
    private val trackedJobs = mutableListOf<Job>()

    protected fun scrollEventId(sequence: Long) =
        "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"

    protected fun scrollEventId(sequence: Int) = scrollEventId(sequence.toLong())

    protected fun createListModel(
        wallMillis: () -> Long = System::currentTimeMillis,
    ): ChatListModel = compose.runOnUiThread {
        val storage = ChatCacheStore(compose.activity.application, temporary.newFolder())
        cache = storage
        ViewModelProvider(
                owners,
                viewModelFactory {
                    initializer {
                        ChatListModel(
                            fixture.service,
                            storage,
                            fixture.identity,
                            { true },
                            {},
                            wallMillis = wallMillis,
                        )
                    }
                },
            )[ChatListModel::class.java]
            .also {
                it.viewModelScope.coroutineContext[Job]?.let(trackedJobs::add)
                it.refresh()
            }
    }

    protected fun createRunControlsModel(history: ConversationHistoryModel): RunControlsModel =
        compose.runOnUiThread {
            ViewModelProvider(
                    owners,
                    viewModelFactory {
                        initializer {
                            RunControlsModel(
                                fixture.service,
                                RunControlOwners(),
                                fixture.identity,
                                history,
                                { true },
                                {},
                            )
                        }
                    },
                )[RunControlsModel::class.java]
                .also { it.viewModelScope.coroutineContext[Job]?.let(trackedJobs::add) }
        }

    protected fun openRoute(
        threadId: String = CHAT_PERSONAL,
        waitForIdle: Boolean = false,
        content: @Composable (ChatListModel, State<ChatListUiState>) -> Unit,
    ): ChatListModel {
        val model = createListModel()
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            content(model, list)
        }
        awaitOpen(model, threadId)
        if (waitForIdle) compose.waitForIdle()
        return model
    }

    protected fun awaitOpen(model: ChatListModel, threadId: String = CHAT_PERSONAL) {
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == threadId })
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
    }

    protected open fun beforeClose() = Unit

    private fun awaitCleared(): Boolean = trackedJobs.all(Job::isCompleted)

    @After
    fun close() {
        val failures = mutableListOf<Throwable>()
        val steps =
            listOf(
                { beforeClose() },
                { compose.runOnUiThread { owners.clear() } },
                {
                    if (!awaitCleared()) {
                        compose.waitUntil(10_000) {
                            shadowOf(Looper.getMainLooper()).idle()
                            awaitCleared()
                        }
                    }
                },
                {
                    val storage = cache
                    if (storage != null) runBlocking { storage.close() }
                },
                { fixture.close() },
            )
        for (step in steps) {
            try {
                step()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
internal class ConversationFollowupRouteTest : ConversationRouteTestFixture() {

    @Test
    fun optionsLinkKeepsTheSelectedActionsAndOnlyTheNextPlainTurnRequestsASuggestion() {
        val first = completedTurn(1, "Choose a draft.", optionsFixtureLink())
        fixture.setHistoryEvents(CHAT_PERSONAL, first)
        val requests = CopyOnWriteArrayList<String>()
        fixture.followup = { request ->
            val key = request.jsonBody().getValue("userEventId").jsonPrimitive.content
            requests += key
            jsonResponse(
                """{"userEventId":"$key","followup":{"prompt":"Review the draft","kind":"talk"},"status":"available"}""",
            )
        }
        val composer = RecordingChatComposerService()
        var inserted: String? = null
        val model = openRoute { chats, list ->
            val cards = viewModel {
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        optionsActions =
                            OptionsActionModel(
                                composer,
                                chats.history.uiState,
                                {},
                                { throw it },
                                scope,
                            ),
                    )
                }
            }
            OkouTheme {
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    ConversationRoute(
                        chats.history,
                        CHAT_PERSONAL,
                        list,
                        onFollowup = { inserted = it },
                    )
                    ConversationCardOverlayHost(cards)
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("options-action-prefill"), 5_000)
        compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
        compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
        compose.onNodeWithTag("options-action-selector").performClick()
        compose.onNodeWithText("Warm intro").performClick()
        compose.onNodeWithTag("options-action-prefill").performClick()
        compose.runOnIdle { assertEquals("Tweak Warm intro to sound more casual", inserted) }
        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("options-action-confirmed"), 5_000)
        compose.onNodeWithTag("options-action-confirmed").assert(hasText("Warm intro"))
        compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
        assertTrue(requests.isEmpty())

        val next =
            completedTurn(4, "Continue.", "Draft saved.", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        fixture.setHistoryEvents(CHAT_PERSONAL, first + next)
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntilExactlyOneExists(hasText("Review the draft") and hasClickAction(), 5_000)
        compose.onNodeWithTag("conversation_followup").assertIsDisplayed()
        assertEquals(listOf(eventId(4)), requests)
    }

    @Test
    fun aLinkHiddenByALocalizedTimeDoesNotSuppressTheSuggestion() {
        val reply =
            """Scheduled for <time datetime="2026-02-02T18:30:00Z">[Choose](${optionsFixtureLink()})</time>."""
        fixture.setHistoryEvents(CHAT_PERSONAL, completedTurn(1, "When?", reply))
        fixture.followup = {
            jsonResponse(
                """{"userEventId":"${eventId(1)}","followup":{"prompt":"Add a reminder","kind":"talk"},"status":"available"}""",
            )
        }

        val _ = openConversation {}
        compose
            .onNode(
                hasText("Scheduled for", substring = true) and hasText("2026", substring = true),
            )
            .assertIsDisplayed()
        compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_followup"), 5_000)
        compose.onNodeWithTag("conversation_followup").assert(hasText("Add a reminder"))
    }

    @Test
    fun inlineOptionsHideACachedSuggestionWithAndWithoutAnAttachedVisit() {
        fixture.setHistoryEvents(CHAT_PERSONAL, completedTurn(1, "Choose.", PlanOptionsFence))
        val requests = AtomicInteger()
        fixture.followup = {
            requests.incrementAndGet()
            jsonResponse(
                """{"userEventId":"${eventId(1)}","followup":{"prompt":"Use Brief","kind":"talk"},"status":"available"}""",
            )
        }
        val enabled = mutableStateOf(false)
        val showing = mutableStateOf(true)
        val visit = mutableStateOf<ConversationReadSession?>(null)
        val model =
            openConversation(readVisit = visit, showing = showing, chatFormsEnabled = enabled) {}
        compose.runOnIdle {
            visit.value =
                checkNotNull(
                    model.history.beginVisit(CHAT_PERSONAL, model.history.uiState.value.generation),
                )
        }
        val chip = hasText("Use Brief") and hasClickAction()
        compose.waitUntilExactlyOneExists(chip, 5_000)
        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithTag("conversation_finish_row").assertIsDisplayed()
        compose.onNode(chip).assertDoesNotExist()
        compose.runOnIdle {
            model.history.endVisit(checkNotNull(visit.value))
            visit.value = null
            showing.value = false
        }
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        compose.runOnIdle { showing.value = true }
        compose.onNodeWithTag("conversation_finish_row").assertIsDisplayed()
        compose.onNode(chip).assertDoesNotExist()
        compose.runOnIdle { enabled.value = false }
        compose.onNode(chip).assertIsDisplayed()
        assertEquals(1, requests.get())
    }

    @Test
    fun inlineOptionsRetireAnInFlightSuggestionForTheSameInput() {
        fixture.setHistoryEvents(CHAT_PERSONAL, completedTurn(1, "Choose.", PlanOptionsFence))
        val enabled = mutableStateOf(true)
        val requests = AtomicInteger()
        val delayed = CountDownLatch(1)
        fixture.followup = {
            val attempt = requests.incrementAndGet()
            if (attempt == 1) {
                check(delayed.await(5, TimeUnit.SECONDS)) { "The card did not replace the code" }
            }
            jsonResponse(
                """{"userEventId":"${eventId(1)}","followup":{"prompt":"Suggestion $attempt","kind":"talk"},"status":"available"}""",
            )
        }
        releaseLatches(delayed) {
            val _ = openConversation(chatFormsEnabled = enabled) {}
            compose.onNodeWithTag("conversation_finish_row").assertIsDisplayed()
            assertEquals(0, requests.get())
            compose.runOnIdle { enabled.value = false }
            compose.waitUntil("follow-up request started for ordinary code", 5_000) {
                compose.runOnIdle { requests.get() == 1 }
            }
            compose.runOnIdle { enabled.value = true }
            compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
        }

        // Returning to ordinary code must not reuse the request retired by the card.
        compose.runOnIdle { enabled.value = false }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_followup"), 5_000)
        compose.onNodeWithTag("conversation_followup").assert(hasText("Suggestion 2"))
        assertEquals(2, requests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h500dp")
    fun completionAfterAFrameKeepsTheCurrentLongReplyInPlaceWhileReading() {
        val body =
            (1..30).joinToString("\n\n") { "Reading line $it" } +
                "\n\n| State |\n| --- |\n| Ready |"
        val events = completedTurn(1, "Prepare the release.", body)
        fixture.setHistoryEvents(CHAT_PERSONAL, events.dropLast(1))
        val model = openConversation()
        compose.waitUntilExactlyOneExists(hasText("Ready"), 10_000)
        val conversation = compose.onNodeWithTag("conversation")
        conversation.performScrollToIndex(2)
        val reading = compose.onNodeWithText("Reading line 24").assertIsDisplayed()
        conversation.performTouchInput {
            down(center)
            moveBy(Offset(x = 0f, y = 22.dp.toPx()))
        }
        val duringDrag =
            try {
                val bounds = reading.getUnclippedBoundsInRoot()
                fixture.setHistoryEvents(CHAT_PERSONAL, events)
                compose.runOnIdle { model.history.refresh() }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.history.uiState.value.transcript?.execution ==
                            HistoryExecution.Completed
                    }
                }
                assertEquals(bounds, reading.getUnclippedBoundsInRoot())
                bounds
            } finally {
                conversation.performTouchInput { cancel() }
            }
        assertEquals(duringDrag, reading.getUnclippedBoundsInRoot())
        conversation.performScrollToIndex(0)
        compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun aDelayedFollowupStaysVisibleAtTheEndOfTheConversation() {
        val inputId = eventId(1)
        val prompt = "Review the checklist"
        val longReply =
            "The release is ready." + "\n\nPrepare each release checklist entry.".repeat(12)
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            completedTurn(1, "Prepare the release.", longReply),
        )
        val response = CountDownLatch(1)
        fixture.followup = {
            check(response.await(5, TimeUnit.SECONDS)) { "The finish row was not displayed" }
            jsonResponse(
                """{"userEventId":"$inputId","followup":{"prompt":"$prompt","kind":"talk"},"status":"available"}""",
            )
        }
        val conversation = compose.onNodeWithTag("conversation")
        releaseLatches(response) {
            val _ = openConversation {}
            val finishGroup = compose.onNodeWithTag("conversation_finish_row").assertIsDisplayed()
            val viewport = conversation.getUnclippedBoundsInRoot()
            assertEquals(20f, (viewport.bottom - finishGroup.getBoundsInRoot().bottom).value, 1f)
            compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
        }

        val action = hasText(prompt) and hasClickAction()
        compose.waitUntilExactlyOneExists(action, 5_000)
        val suggestion = compose.onNode(action).assertIsDisplayed()
        val viewport = conversation.getUnclippedBoundsInRoot()
        assertEquals(20f, (viewport.bottom - suggestion.getBoundsInRoot().bottom).value, 1f)
        val bounds = suggestion.getUnclippedBoundsInRoot()
        val finishRow = compose.onNodeWithTag("conversation_finish_row").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected follow-up $bounds below the finish row $finishRow",
            bounds.top >= finishRow.bottom,
        )
        assertTrue(
            "Expected follow-up $bounds inside the conversation viewport $viewport",
            bounds.top >= viewport.top && bounds.bottom <= viewport.bottom,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun reentryLaysOutTheCachedFollowupBeforeTheReadVisitAttaches() {
        val prompt = "Review the checklist"
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            completedTurn(1, "Prepare the release.", "Prepare the checklist.\n\n".repeat(12)),
        )
        val requests = AtomicInteger()
        fixture.followup = {
            requests.incrementAndGet()
            jsonResponse(
                """{"userEventId":"${eventId(1)}","followup":{"prompt":"$prompt","kind":"talk"},"status":"available"}""",
            )
        }
        val showing = mutableStateOf(true)
        val visit = mutableStateOf<ConversationReadSession?>(null)
        val model = openConversation(readVisit = visit, showing = showing) {}
        fun attachVisit() = compose.runOnIdle {
            visit.value =
                checkNotNull(
                    model.history.beginVisit(CHAT_PERSONAL, model.history.uiState.value.generation),
                )
        }
        attachVisit()
        val action = hasText(prompt) and hasClickAction()
        compose.waitUntilExactlyOneExists(action, 5_000)
        compose.runOnIdle {
            model.history.endVisit(checkNotNull(visit.value))
            visit.value = null
            showing.value = false
        }
        compose.onNodeWithTag("conversation").assertDoesNotExist()

        compose.runOnIdle { showing.value = true }
        val finish = compose.onNodeWithTag("conversation_finish_row")
        compose.onNode(action).assertIsDisplayed()
        val firstLayout = finish.getUnclippedBoundsInRoot()
        attachVisit()

        assertEquals(firstLayout, finish.getUnclippedBoundsInRoot())
        assertEquals(1, requests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aDelayedFollowupPreservesThePositionAboveTheEnd() {
        val earlierReply =
            "The release is ready." + "\n\nPrepare each release checklist entry.".repeat(32)
        val firstTurn = completedTurn(1, "Prepare the release.", earlierReply)
        val secondTurn =
            completedTurn(
                4,
                "Announce it.",
                "The announcement is drafted.",
                "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            )
        fixture.setHistoryEvents(CHAT_PERSONAL, firstTurn)
        val requested = CopyOnWriteArrayList<String>()
        val secondResponse = CountDownLatch(1)
        fixture.followup = { request ->
            val key = request.jsonBody().getValue("userEventId").jsonPrimitive.content
            requested += key
            val prompt =
                if (key == eventId(1)) "Draft the announcement"
                else {
                    check(secondResponse.await(5, TimeUnit.SECONDS)) {
                        "The older reading position was not established"
                    }
                    "Schedule the launch"
                }
            jsonResponse(
                """{"userEventId":"$key","followup":{"prompt":"$prompt","kind":"email"},"status":"available"}""",
            )
        }
        var inserted: String? = null
        val reply = compose.onNodeWithText("The announcement is drafted.")
        val conversation = compose.onNodeWithTag("conversation")
        val beforeSuggestion =
            releaseLatchesResult(secondResponse) {
                val model = openConversation { inserted = it }
                val first = hasText("Draft the announcement") and hasClickAction()
                compose.waitUntilExactlyOneExists(first, 5_000)
                conversation.performScrollToIndex(0)
                compose.onNode(first).assertIsDisplayed().performClick()
                compose.runOnIdle { assertEquals("Draft the announcement", inserted) }

                compose.runOnIdle {
                    fixture.setHistoryEvents(CHAT_PERSONAL, firstTurn + secondTurn)
                    model.history.refresh()
                }
                compose.waitUntilExactlyOneExists(hasText("The announcement is drafted."), 5_000)
                compose.waitUntil("the new key is requested", 5_000) { requested.size == 2 }
                compose.onNodeWithTag("conversation_finish_mark").assertExists()
                compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
                // The previous key's suggestion never stands in while the current key is pending.
                compose.onNodeWithText("Draft the announcement").assertDoesNotExist()
                conversation.performScrollToIndex(0)
                val atEnd = reply.getUnclippedBoundsInRoot()
                val density = compose.activity.resources.displayMetrics.density
                conversation.performSemanticsAction(SemanticsActions.ScrollBy) {
                    assertTrue(it(0f, 8f * density))
                }
                reply.getUnclippedBoundsInRoot().also {
                    assertEquals(8f, (it.bottom - atEnd.bottom).value, 1f)
                }
            }
        val second = hasText("Schedule the launch") and hasClickAction()
        compose.waitUntilExactlyOneExists(second, 5_000)
        compose.onNodeWithTag("conversation_finish_mark").assertExists()
        assertEquals(beforeSuggestion, reply.getUnclippedBoundsInRoot())
        conversation.performScrollToIndex(0)
        compose.onNode(second).assertIsDisplayed()
        assertEquals(listOf(eventId(1), eventId(4)), requested.toList())
    }

    private data class PickInvocation(
        val photos: Boolean,
        val draftKey: String,
        val source: String,
        val replace: String?,
    )

    private fun testPicker(
        active: Boolean = false,
        picks: MutableList<PickInvocation> = mutableListOf(),
    ) =
        ChatAttachmentPicker(
            active = active,
            canTakePhoto = false,
            pick = { photos, draftKey, source, replace ->
                picks += PickInvocation(photos, draftKey, source, replace)
            },
            takePhoto = { _, _, _ -> },
        )

    @Test
    fun standaloneAndBareCurrentThreadLinksRenderCardAndLaunchFilePicker() {
        val picks = mutableListOf<PickInvocation>()
        var launches = 0
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        val onPick =
            conversationAttachmentPickerAction(
                hasComposer = true,
                confirmedTarget = target,
                draftKey = target.key,
                sharing = false,
                attachmentPicker = testPicker(picks = picks),
                onLaunch = { launches++ },
            )
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalConversationAttachmentPicker provides onPick) {
                    Column {
                        HistoryMarkdown(
                            source =
                                "Save invoice.pdf in Gmail.\n\n[Choose file](/chats/$CHAT_PERSONAL#gmail-attachment)",
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-markdown",
                            artifactTurnKey = "",
                            actionContext = ConversationActionContext(CHAT_PERSONAL),
                        )
                        HistoryMarkdown(
                            source = "/chats/$CHAT_PERSONAL#gmail-attachment",
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-bare",
                            artifactTurnKey = "",
                            actionContext = ConversationActionContext(CHAT_PERSONAL),
                        )
                    }
                }
            }
        }

        // Two cards render and neither duplicates the standalone Markdown link label as prose.
        compose.onAllNodesWithText("Add a Gmail attachment").fetchSemanticsNodes().let {
            assertEquals(2, it.size)
        }
        compose
            .onAllNodesWithText("Choose a saved file. Review it in chat before sending.")
            .fetchSemanticsNodes()
            .let { assertEquals(2, it.size) }
        val buttons =
            compose.onAllNodes(hasTestTag("gmail-attachment-choose-file") and hasClickAction())
        assertEquals(2, buttons.fetchSemanticsNodes().size)
        compose.onAllNodesWithText("Choose file").fetchSemanticsNodes().let {
            assertEquals(2, it.size)
        }

        buttons[0].assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, launches)
            assertEquals(
                listOf(
                    PickInvocation(false, "thread:$CHAT_PERSONAL", "thread:$CHAT_PERSONAL", null),
                ),
                picks,
            )
        }
    }

    @Test
    fun nonMatchingTableAndUserMessageLinksStayOutOfNativeCardAndKeepChatLinksWorking() {
        val opened = mutableListOf<ConversationLink>()
        val markdown =
            """
            | Attachment |
            | --- |
            | [In table](/chats/$CHAT_PERSONAL#gmail-attachment) |

            [Other thread](/chats/$CHAT_IN_PROJECT#gmail-attachment)

            [External](https://example.org/chats/$CHAT_PERSONAL#gmail-attachment)

            [Query](/chats/$CHAT_PERSONAL?foo=1#gmail-attachment)

            [Open chat](/chats/$CHAT_IN_PROJECT)

            [Open event](/chats/$CHAT_IN_PROJECT#event-evt-1)

            [Open run](/chats/$CHAT_IN_PROJECT#run-run-1)
            """
                .trimIndent()
        val userEntry =
            ConversationMessage(
                HistoryMessage(
                    id = "user-msg",
                    runId = HISTORY_RUN,
                    role = HistoryRole.User,
                    blocks =
                        listOf(
                            HistoryBlock(
                                HistoryBlockKind.Text,
                                "[User link](/chats/$CHAT_PERSONAL#gmail-attachment)",
                            ),
                        ),
                ),
            )
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalConversationAttachmentPicker provides {}) {
                    Column {
                        ConversationMessageRow(
                            userEntry,
                            actionContext = ConversationActionContext(CHAT_PERSONAL),
                        )
                        HistoryMarkdown(
                            source = markdown,
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-non-matches",
                            artifactTurnKey = "",
                            actionContext = ConversationActionContext(CHAT_PERSONAL),
                            links =
                                ConversationLinkActions(
                                    open = { link, _ -> opened += link },
                                    restoreKey = null,
                                    restored = {},
                                ),
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("gmail-attachment-card").assertDoesNotExist()
        compose.onNodeWithText("In table").performFirstLinkClick()
        compose.onNodeWithText("Other thread").performFirstLinkClick()
        compose.onNodeWithText("Open chat", substring = true).performFirstLinkClick()
        compose.onNodeWithText("Open event", substring = true).performFirstLinkClick()
        compose.onNodeWithText("Open run", substring = true).performFirstLinkClick()

        compose.runOnIdle {
            assertEquals(5, opened.size)
            assertTrue(opened[0] is ConversationLink.Web)
            assertTrue(opened[1] is ConversationLink.Web)
            assertEquals(ConversationLink.Chat(CHAT_IN_PROJECT, null), opened[2])
            assertEquals(
                ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("evt-1", false)),
                opened[3],
            )
            assertEquals(
                ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("run-1", true)),
                opened[4],
            )
        }
    }

    @Test
    fun pickerUnavailableStatesDisableChooseFileButton() {
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        val idlePicker = testPicker(active = false)
        fun action(
            hasComposer: Boolean = true,
            confirmedTarget: ComposerTarget? = target,
            draftKey: String? = target.key,
            sharing: Boolean = false,
            attachmentPicker: ChatAttachmentPicker? = idlePicker,
        ) =
            conversationAttachmentPickerAction(
                hasComposer = hasComposer,
                confirmedTarget = confirmedTarget,
                draftKey = draftKey,
                sharing = sharing,
                attachmentPicker = attachmentPicker,
            )
        assertNull(action(hasComposer = false))
        assertNull(action(confirmedTarget = null))
        assertNull(action(draftKey = null))
        assertNull(action(sharing = true))
        assertNull(action(attachmentPicker = null))
        assertNull(action(attachmentPicker = testPicker(active = true)))

        var clicks = 0
        val onPick = mutableStateOf<(() -> Unit)?>(null)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalConversationAttachmentPicker provides onPick.value) {
                    GmailAttachmentCard()
                }
            }
        }
        compose.onNodeWithTag("gmail-attachment-card").assertIsDisplayed()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(0, clicks) }

        compose.runOnUiThread { onPick.value = { clicks++ } }
        compose.waitForIdle()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }

        compose.runOnUiThread { onPick.value = null }
        compose.waitForIdle()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun conversationRouteWiresPickerAndDisablesItInShareMode() {
        val reply =
            "Save invoice.pdf in Gmail.\n\n[Choose file](/chats/$CHAT_PERSONAL#gmail-attachment)"
        fixture.setHistoryEvents(CHAT_PERSONAL, completedTurn(1, "Check the invoice", reply))
        var clicks = 0
        val shareVisit = mutableStateOf<ConversationShareVisit?>(null)
        val model = openRoute { listModel, list ->
            OkouTheme {
                ConversationRoute(
                    listModel.history,
                    CHAT_PERSONAL,
                    list,
                    shareVisit = shareVisit.value,
                    onPickAttachment = { clicks++ },
                )
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("gmail-attachment-card"), 5_000)
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, clicks) }

        compose.runOnUiThread {
            shareVisit.value =
                ConversationShareVisit(
                    CHAT_PERSONAL,
                    NoopShareService,
                    model.viewModelScope,
                    { model.history.uiState.value.transcript },
                    { true },
                    {},
                    {},
                )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, clicks) }

        compose.runOnUiThread { shareVisit.value = null }
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        compose.onNodeWithTag("gmail-attachment-choose-file").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(2, clicks) }
    }

    @Test
    fun narrowWidthAt200PercentFontScaleKeepsChooseFileWithinCardBounds() {
        compose.setContent {
            OkouTheme {
                val base = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(base.density, fontScale = 2f),
                    LocalConversationAttachmentPicker provides {},
                ) {
                    GmailAttachmentCard(modifier = Modifier.width(320.dp))
                }
            }
        }

        val cardBounds = compose.onNodeWithTag("gmail-attachment-card").getUnclippedBoundsInRoot()
        val buttonBounds =
            compose
                .onNode(
                    hasTestTag("gmail-attachment-choose-file") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("gmail-attachment-card")),
                )
                .getUnclippedBoundsInRoot()
        assertTrue(buttonBounds.right <= cardBounds.right + 1.dp)
        assertTrue(buttonBounds.bottom <= cardBounds.bottom + 1.dp)
    }

    private object NoopShareService : ConversationShareService {
        override suspend fun createConversationShare(
            threadId: String,
            request: CreateConversationShareRequest,
        ): ConversationShareCreated = error("unused")

        override suspend fun conversationShareVisibility(id: String): ConversationShareVisibility =
            error("unused")

        override suspend fun updateConversationShareVisibility(
            id: String,
            request: UpdateConversationShareVisibilityRequest,
        ): ConversationShareVisibility = error("unused")
    }

    private fun eventId(sequence: Int) = scrollEventId(sequence.toLong())

    private fun completedTurn(first: Int, input: String, reply: String, run: String = HISTORY_RUN) =
        listOf(
            historyEventWire(
                eventId(first),
                first.toLong(),
                type = "input.prompt",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(input)}}]}}""",
                run = run,
            ),
            historyEventWire(
                eventId(first + 1),
                first + 1L,
                payload = """{"content":${JsonPrimitive(reply)}}""",
                run = run,
            ),
            historyEventWire(
                eventId(first + 2),
                first + 2L,
                type = "run.completed",
                payload = "null",
                run = run,
            ),
        )

    private fun openConversation(
        readVisit: State<ConversationReadSession?>? = null,
        showing: State<Boolean>? = null,
        chatFormsEnabled: State<Boolean>? = null,
        onFollowup: ((String) -> Unit)? = null,
    ): ChatListModel = openRoute { model, list ->
        OkouTheme {
            if (showing?.value != false) {
                ConversationRoute(
                    model.history,
                    CHAT_PERSONAL,
                    list,
                    readVisit = readVisit,
                    chatFormsEnabled = chatFormsEnabled?.value == true,
                    onFollowup = onFollowup,
                )
            }
        }
    }
}
