package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.artifacts.*
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.feature.updates.R as UpdatesR
import ai.okou.android.foryou.*
import ai.okou.android.state.*
import ai.okou.android.updates.AppUpdateSettings
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.workflows.WorkflowCatalogBody
import ai.okou.android.workflows.WorkflowState
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouLiveTransitionTest : OkouLiveTransitionFixture() {
    private val homeFocus = FocusRequester()
    private val keyboardMode =
        object : InputModeManager {
            override val inputMode = InputMode.Keyboard

            override fun requestInputMode(inputMode: InputMode) = true
        }
    private var clicks = 0
    private var homeBacks = 0

    @Test
    fun revealIsInertAndCommitPromotesTheSameComposition() {
        render()
        compose.runOnIdle {
            assertEquals(setOf(true), owners.keys)
            assertEquals(Lifecycle.State.RESUMED, ownerState(true))
        }
        drag()
        compose.onNodeWithTag("home").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(Lifecycle.State.STARTED, ownerState(false))
            assertEquals(Lifecycle.State.STARTED, ownerState(true))
            assertFalse(homeFocus.requestFocus())
        }
        compose.onNodeWithTag("viewport").performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(0, clicks) }
        val homeOwner = compose.runOnIdle { owners.getValue(false) }
        val detailOwner = compose.runOnIdle { owners.getValue(true) }

        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("home").assertIsDisplayed()
        compose.runOnIdle {
            assertSame("Back remounted the revealed page", homeOwner, owners.getValue(false))
            assertEquals(Lifecycle.State.RESUMED, homeOwner.lifecycle.currentState)
            assertEquals(0, homeBacks)
            assertEquals(Lifecycle.State.DESTROYED, detailOwner.lifecycle.currentState)
        }
    }

    @Test
    fun nonPredictivePushAndPopCapExitingLifecycleAtCreatedAndAllowReversal() {
        showingDetail = false
        render()
        compose.runOnIdle {
            assertEquals(setOf(false), owners.keys)
            assertEquals(Lifecycle.State.RESUMED, ownerState(false))
        }
        compose.runWithManualClock {
            setDetailAndAdvance(true, 80)
            compose.onNodeWithTag("home").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(Lifecycle.State.RESUMED, ownerState(true))
                assertEquals(Lifecycle.State.CREATED, ownerState(false))
                assertFalse(homeFocus.requestFocus())
            }
            compose.onNodeWithTag("viewport").performTouchInput { click(center) }
            compose.runOnIdle { assertEquals(0, clicks) }

            val homeOwner = compose.runOnIdle { owners.getValue(false) }
            val detailOwner = compose.runOnIdle { owners.getValue(true) }
            setDetailAndAdvance(false, 80)
            compose.runOnIdle {
                assertSame(homeOwner, owners.getValue(false))
                assertEquals(Lifecycle.State.RESUMED, homeOwner.lifecycle.currentState)
                assertEquals(Lifecycle.State.CREATED, detailOwner.lifecycle.currentState)
            }
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            compose.onNodeWithTag("home").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(setOf(false), owners.keys)
                assertEquals(Lifecycle.State.DESTROYED, detailOwner.lifecycle.currentState)
            }
        }
    }

    @Test
    fun inactiveLayerSuppressesSeparateWindowsForImageViewerAndSuggestionPopup() {
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides false) {
                Box(Modifier.size(240.dp)) {
                    ImageViewerSurface(
                        wide = true,
                        expanded = true,
                        setExpanded = {},
                        toolbar = { _, _ -> },
                    ) { modifier ->
                        Box(modifier.testTag("expanded_inline_body"))
                    }
                    ModalLocalFileViewerDialog(onBack = {}) {
                        Box(Modifier.testTag("draft_modal_body"))
                    }
                    ComposerSuggestionPopup(
                        IntRect(0, 120, 200, 160),
                        100,
                        tag = "suggestion_popup",
                    ) {
                        Box(Modifier.size(40.dp))
                    }
                }
            }
        }
        assertWindows(present = false)
        compose.onNodeWithTag("expanded_inline_body").assertExists()
        compose.onNodeWithTag("draft_modal_body").assertDoesNotExist()
        compose.onNodeWithTag("suggestion_popup").assertDoesNotExist()
    }

    @Test
    fun inactiveSearchLayerDefersInputCommitsChatResolutionAnchorAndFailureRound() {
        val observedInput = TextFieldState("initial")
        val commits = mutableListOf<String>()
        val resolved = mutableListOf<Set<String>>()
        val chat = confirmedChat("chat-1", "Alpha chat", "2026-11-13T00:00:00Z")
        val search = ChatSearchState("alpha", anchor = SearchResultAnchor("chat-chat-1", 0, 0))
        val hit = SearchMessageHit("missing-chat", 1L, "alpha message", listOf(0..4))
        val remote =
            WorkspaceSearchResults("alpha", SearchRead.Ready(listOf(hit)), SearchRead.Failed)
        renderNav {
            ObserveCommittedSearchInput(observedInput) { commits += it }
            WorkspaceSearchScreen(
                ChatListUiState(
                    confirmedAt = 1L,
                    threads = listOf(chat),
                    threadsByRecency = listOf(chat),
                ),
                search,
                focusOnEntry = false,
                onFocused = {},
                onOpen = {},
                resolveMessageChats = { ids ->
                    resolved += ids
                    ids
                },
                remote = remote,
                onOpenArtifact = { _, _ -> },
            )
        }
        drag()
        compose.runOnIdle { observedInput.setTextAndPlaceCursorAtEnd("updated") }
        compose.runOnIdle {
            assertTrue("Inactive input must not commit", commits.isEmpty())
            assertTrue("Inactive search must not resolve missing chats", resolved.isEmpty())
            assertNotNull("Inactive search must preserve pending anchor", search.pendingAnchor)
            assertNull("Inactive search must not record read failure", search.readFailureRound)
        }
        commitBack()
        compose.runOnIdle {
            assertEquals(listOf("updated"), commits)
            assertEquals(listOf(setOf("missing-chat")), resolved)
            assertNull(search.pendingAnchor)
            assertNotNull(search.readFailureRound)
        }
    }

    @Test
    fun inactiveDirectoryCardReturnPreservesKeyboardFocusUntilInteractive() {
        var returnType by mutableStateOf<WorkspaceSearchType?>(WorkspaceSearchType.Workflows)
        renderNav(LocalInputModeManager provides keyboardMode) {
            WorkspaceSearchDirectoryEntries(
                listOf(WorkspaceSearchDirectory.Workflows),
                workflowCount = 2,
                connectedServiceCount = null,
                enabled = true,
                returnType = returnType,
                onReturnHandled = { returnType = null },
                onSelect = {},
            )
        }
        drag()
        compose.runOnIdle { assertEquals(WorkspaceSearchType.Workflows, returnType) }
        commitBack()
        compose.runOnIdle { assertNull(returnType) }
        compose.onNodeWithTag("search_directory_Workflows").assertIsFocused()
    }

    @Test
    fun inactiveArtifactReturnFocusDefersUntilLayerBecomesInteractive() {
        var toolbarRestored = 0
        var previewRestored = 0
        val source = ArtifactSourceChat(id = "source-chat", title = "Source chat")
        val preview =
            ArtifactPreviewState("art-1", ArtifactItem("art-1", "Summary", ArtifactKind.File, null))
        renderNav {
            Column(Modifier.fillMaxSize()) {
                ImageViewerToolbar(
                    backLabel = UiR.string.okou_back,
                    onBack = {},
                    wide = false,
                    expanded = false,
                    onExpand = null,
                    saveEnabled = true,
                    onSave = null,
                    onShare = null,
                    onSource = {},
                    links = null,
                    restoreSourceFocus = toolbarRestored == 0,
                    onSourceFocusRestored = { toolbarRestored++ },
                )
                ArtifactPreview(
                    ViewerMediaSource.Artifact(preview, model = null),
                    rememberScrollState(),
                    wide = false,
                    sourceChat = source,
                    restoreSourceFocus = previewRestored == 0,
                    onSourceFocusRestored = { previewRestored++ },
                    onSource = {},
                    chrome = ViewerPageChrome(),
                    onBrowserLaunchFailure = null,
                )
            }
        }
        drag()
        compose.runOnIdle {
            assertEquals(0, toolbarRestored)
            assertEquals(0, previewRestored)
        }
        commitBack()
        compose.runOnIdle {
            assertEquals(1, toolbarRestored)
            assertEquals(1, previewRestored)
        }
    }

    @Test
    fun inactiveLayerSuppressesDateTimePickerAndSettingsSnackbarWindows() {
        showingDetail = false
        val snackbar = SnackbarHostState()
        lateinit var scope: CoroutineScope
        renderNav(trackOwners = true) {
            scope = rememberCoroutineScope()
            Column(Modifier.fillMaxSize()) {
                ConversationDateTimeActions(
                    "2026-12-11",
                    "09:30",
                    enabled = true,
                    clear = null,
                    pickDate = {},
                    pickTime = {},
                )
                SettingsModalSnackbar(
                    SettingsSheetFeedback(snackbar, manageTimeout = false),
                    320.dp,
                    above = false,
                )
            }
        }
        compose
            .onNodeWithText(compose.activity.getString(BrowserR.string.browser_input_choose_date))
            .performClick()
        compose.runOnIdle { scope.launch { snackbar.showSnackbar("Saved") } }
        compose.waitForIdle()
        assertWindows(present = true)

        pushAndPopDetail {
            compose.runOnIdle { assertEquals(setOf(false, true), owners.keys) }
            assertWindows(present = false)
        }
        assertWindows(present = true)
    }

    @Test
    fun composerFocusOnOpenRunsOnceAcrossInteractiveCycles() {
        showingDetail = false
        var keyboardShows = 0
        val keyboard =
            object : SoftwareKeyboardController {
                override fun show() {
                    keyboardShows++
                }

                override fun hide() {}
            }
        val otherFocus = FocusRequester()
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            withViewModels { viewModels ->
                val composer = viewModels.createComposer(fixture.service, journal, fixture.identity)
                renderNav(LocalSoftwareKeyboardController provides keyboard) {
                    Column(Modifier.fillMaxSize()) {
                        FocusProbeBox(otherFocus, "other_control")
                        ChatComposerField(composer, ComposerTarget(), focusOnOpen = true)
                    }
                }
                compose.waitUntil(5_000) { keyboardShows == 1 }
                val message =
                    compose.onNodeWithContentDescription(
                        compose.activity.getString(R.string.composer_message),
                    )
                message.assertIsFocused()

                compose.runOnIdle { assertTrue(otherFocus.requestFocus()) }
                compose.onNodeWithTag("other_control").assertIsFocused()
                message.assertIsNotFocused()

                pushAndPopDetail()
                compose.runOnIdle { assertEquals(1, keyboardShows) }
                message.assertIsNotFocused()
            }
        }
    }

    @Test
    fun inactiveLayerDefersSettingsTriggerAndUpdateSettingsFocusRestore() {
        showingDetail = false
        var dismissTrigger: (() -> Unit)? = null
        var updateDetailsOpen by mutableStateOf(false)
        val triggerFocus = FocusRequester()
        renderNav(LocalInputModeManager provides keyboardMode) {
            Column(Modifier.fillMaxSize()) {
                SettingsTrigger(content = { dismissTrigger = it }) { modifier, open ->
                    Button(
                        open,
                        modifier.focusRequester(triggerFocus).testTag("settings_trigger"),
                    ) {
                        Text("Trigger")
                    }
                }
                AppUpdateSettings(
                    UpdateUiState(installedVersion = "1.0.0", sdk = 35),
                    open = { updateDetailsOpen = true },
                    detailsOpen = updateDetailsOpen,
                )
            }
        }
        compose.runOnIdle { assertTrue(triggerFocus.requestFocus()) }
        compose.onNodeWithTag("settings_trigger").assertIsFocused().performClick()
        compose.runOnIdle { assertNotNull(dismissTrigger) }

        pushAndPopDetail {
            compose.runOnIdle { checkNotNull(dismissTrigger)() }
            advanceFrameAndIdle()
        }
        compose.onNodeWithTag("settings_trigger").assertIsFocused()

        val updatesTitle = compose.activity.getString(UpdatesR.string.updates_title)
        compose
            .onNodeWithText(updatesTitle)
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused()
            .performClick()
        compose.runOnIdle { assertTrue(updateDetailsOpen) }

        pushAndPopDetail {
            compose.runOnIdle { updateDetailsOpen = false }
            advanceFrameAndIdle()
        }
        compose.onNodeWithText(updatesTitle).assertIsFocused()
    }

    @Test
    fun inactiveUnderlayDefersMailDraftActivationAndKeepsExitingCardMounted() {
        val draftId = "11111111-1111-4111-8111-111111111111"
        val reads = mutableListOf<String>()
        val service =
            mailDraftService(
                get = { id ->
                    reads += id
                    mailDraft(subject = "Quarterly update")
                },
            )
        withViewModels { viewModels ->
            val (cards, mailModel) = viewModels.mailCards(service)
            renderNav(LocalConversationActionCards provides cards) {
                MailReviewCard(
                    review = MailReviewLink.Single(draftId),
                    model = mailModel,
                    canOpen = false,
                    onOpen = {},
                    focusKey = "mail-$draftId",
                    restoreFocusKey = null,
                    onFocusRestored = {},
                    unavailable = {},
                )
            }
            dragCancelThenCommit(
                onInactive = { assertTrue("Underlay must not fetch mail draft", reads.isEmpty()) },
                afterCommit = {
                    waitForText("Quarterly update")
                    compose.runOnIdle { assertEquals(listOf(draftId), reads) }
                },
            )
            pushDetailAndVerifyDispose(
                midTransition = {
                    assertNotNull(
                        "Exiting card should keep cached draft until disposed",
                        mailModel.state.value[draftId]?.draft,
                    )
                },
                afterDispose = { assertNull(mailModel.state.value[draftId]) },
            )
        }
    }

    @Test
    fun inactiveConversationUnderlayKeepsMailCardRenderedAndSkipsSuspendedReadVisitEffects() {
        val draftId = "22222222-2222-4222-8222-222222222222"
        val promptId = "bbbbbbbb-bbbb-4bbb-8bbb-000000000101"
        val replyId = "bbbbbbbb-bbbb-4bbb-8bbb-000000000102"
        val completedId = "bbbbbbbb-bbbb-4bbb-8bbb-000000000103"
        val mailReads = mutableListOf<String>()
        val markReads = AtomicInteger(0)
        val followups = AtomicInteger(0)
        val mailService =
            mailDraftService(
                get = { id ->
                    mailReads += id
                    mailDraft(subject = "Quarterly update")
                },
            )
        val historyService =
            historyService(
                events = { threadId ->
                    listOf(
                            historyEventWire(
                                promptId,
                                1,
                                threadId,
                                type = "input.prompt",
                                payload =
                                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Send the update"}]}}""",
                            ),
                            historyEventWire(
                                replyId,
                                2,
                                threadId,
                                payload = """{"content":"/mail/drafts/$draftId"}""",
                            ),
                            historyEventWire(
                                completedId,
                                3,
                                threadId,
                                type = "run.completed",
                                payload = "null",
                            ),
                        )
                        .map(HistoryEvent::decode)
                },
                onMarkRead = {
                    val _ = markReads.incrementAndGet()
                },
                onFollowup = {
                    val _ = followups.incrementAndGet()
                    ConversationFollowup("Follow up", ConversationFollowupKind.Talk)
                },
            )
        val findTarget = ConversationFindTarget(replyId, null)
        val readVisit = mutableStateOf<ConversationReadSession?>(null)
        withViewModels { viewModels ->
            withConversationHistory(historyService) { history, list ->
                val (cards, mailModel) = viewModels.mailCards(mailService)
                try {
                    renderNav(LocalConversationActionCards provides cards) {
                        ConversationRoute(
                            history,
                            CHAT_PERSONAL,
                            list,
                            visible = LocalDestinationInteractive.current,
                            readVisit = readVisit,
                            findTarget = findTarget,
                            onFollowup = {},
                        )
                    }
                    compose.waitUntil(5_000) {
                        compose.runOnIdle { history.uiState.value.phase == HistoryPhase.Ready }
                    }
                    compose.runOnIdle {
                        readVisit.value =
                            history.beginVisit(CHAT_PERSONAL, history.uiState.value.generation)
                    }
                    dragCancelThenCommit(
                        onInactive = {
                            assertTrue("Underlay must not fetch mail draft", mailReads.isEmpty())
                            assertEquals("Underlay must not confirm read", 0, markReads.get())
                            assertEquals("Underlay must not request follow-up", 0, followups.get())
                            assertFalse(
                                "Underlay must not consume find reveal",
                                findTarget.positioned,
                            )
                            assertTrue("Underlay must keep find highlight", findTarget.highlighted)
                        },
                        afterCommit = {
                            waitForText("Quarterly update")
                            compose.waitUntil(5_000) {
                                compose.runOnIdle {
                                    markReads.get() >= 1 &&
                                        followups.get() >= 1 &&
                                        findTarget.positioned
                                }
                            }
                            compose.runOnIdle { assertEquals(listOf(draftId), mailReads) }
                        },
                    )
                    pushDetailAndVerifyDispose(
                        midTransition = {
                            assertNotNull(
                                "Exiting conversation should keep MailReviewCard mounted until dispose",
                                mailModel.state.value[draftId]?.draft,
                            )
                        },
                        afterDispose = { assertNull(mailModel.state.value[draftId]) },
                    )
                } finally {
                    compose.runOnUiThread {
                        val activeVisit = readVisit.value
                        if (activeVisit != null) history.endVisit(activeVisit)
                    }
                }
            }
        }
    }

    @Test
    fun forYouTitleFocusRunsOncePerSelectionAcrossInteractiveCycles() {
        showingDetail = false
        val otherFocus = FocusRequester()
        val cache =
            ChatCacheStore(compose.activity.application, temporary.newFolder(), Dispatchers.IO)
        val journal = ComposerJournalStore(compose.activity, temporary.newFolder())
        val json = Json { ignoreUnknownKeys = true }
        val chatService =
            object : TestChatService() {
                override suspend fun chatSnapshot(): ChatSnapshot =
                    json.decodeFromString(
                        """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
                    )

                override suspend fun chatEvents(since: Long?) = ChatEvents(emptyList(), false)

                override suspend fun indicators() = Indicators(emptyMap(), emptyMap())

                override suspend fun draftThreadIds() = emptyList<String>()
            }
        val forYouService =
            object : ForYouService {
                override suspend fun unreadCount() = 0L

                override suspend fun cards() = ForYouCards(emptyList())

                override suspend fun markRead(id: String) = Unit

                override suspend fun source(id: String): ChatThreadMetadata? = null

                override suspend fun consume(id: String, request: ForYouConsumeRequest) = Unit

                override suspend fun feedback(id: String, request: ForYouFeedbackRequest) = Unit

                override suspend fun dismissEvent(id: String) = Unit

                override suspend fun enableAutomation(id: String) = Unit
            }
        val card =
            ForYouCard.Automation(
                "card-1",
                AutomationContent("auto-1", "Daily digest", "Check morning updates", 2, false),
            )
        val state = mutableStateOf(ForYouState(cards = listOf(card), selectedId = card.id))
        withViewModels { viewModels ->
            val chats =
                viewModels.own(
                    "chats",
                    ChatListModel(chatService, cache, testIdentity, { true }, {}, Dispatchers.IO),
                )
            val composer = viewModels.createComposer(TestChatComposerService(), journal)
            val forYou =
                viewModels.own(
                    "forYou",
                    ForYouModel(forYouService, chats, CompletableDeferred(composer), { true }, {}),
                )
            renderNav(LocalInputModeManager provides keyboardMode) {
                Column(Modifier.fillMaxSize()) {
                    FocusProbeBox(otherFocus, "other_control")
                    Box(Modifier.weight(1f)) {
                        ForYouScreen(
                            model = forYou,
                            stateInput = state,
                            composer = composer,
                            attachmentPicker = null,
                            cardPositions = rememberForYouCardPositions(),
                            editorState = rememberForYouEditorState(),
                            wide = false,
                            compactEditor = false,
                            workflowOverlay = ComposerWorkflowOverlay(),
                            appBarHeight = 0.dp,
                            openUploadedAttachment = null,
                            attachmentImages = null,
                        )
                    }
                }
            }
            compose.waitForIdle()
            val title = compose.onNodeWithTag("for_you_card_title")
            title.assertIsFocused()

            compose.runOnIdle { assertTrue(otherFocus.requestFocus()) }
            compose.onNodeWithTag("other_control").assertIsFocused()
            title.assertIsNotFocused()

            pushAndPopDetail()
            title.assertIsNotFocused()
        }
    }

    @Test
    fun inactiveLayerDefersTriggerFindHighlightAndDraftAttachmentSideEffects() {
        compose.withKeyboardInput {
            withViewModels { viewModels ->
                var triggerRestored by mutableStateOf(0)
                var highlightReveals = 0
                var imageFocusRestored by mutableStateOf(0)
                val findTarget = ConversationFindTarget("msg-1", null)
                val attachment =
                    DraftChatAttachment(
                        "att-1",
                        "photo.png",
                        "image/png",
                        staged = false,
                        reference = ChatAttachmentReference("file-1", "photo.png", "image/png"),
                    )
                val journal = ComposerJournalStore(compose.activity, temporary.newFolder())
                val composer = viewModels.createComposer(TestChatComposerService(), journal)
                renderNav {
                    Column(Modifier.fillMaxSize()) {
                        ConversationTriggerSource(
                            "msg-1",
                            HistoryTriggerOrigin.Workflow(
                                "Morning brief",
                                "wf-1",
                                WorkflowTriggerKind.Scheduled,
                            ),
                            ConversationLinkActions(
                                { _, _ -> },
                                restoreKey =
                                    if (triggerRestored == 0) "trigger_source_msg-1" else null,
                                restored = { triggerRestored++ },
                                canOpenTrigger = { true },
                            ),
                        )
                        Box(
                            Modifier.size(48.dp)
                                .conversationFindHighlight(
                                    ConversationFindHighlight(
                                        findTarget,
                                        reveal = { highlightReveals++ },
                                    ),
                                ),
                        )
                        ChatDraftAttachments(
                            model = composer,
                            attachments = listOf(attachment),
                            progress = emptyMap(),
                            reselect = {},
                            openUploaded = {},
                            remoteImages = null,
                            threadId = CHAT_PERSONAL,
                            openLocalPreview = {},
                            restoreImage = if (imageFocusRestored == 0) attachment.key else null,
                            onImageFocusRestored = { imageFocusRestored++ },
                        )
                    }
                }
                fun assertCounts(expected: Int) {
                    assertEquals(expected, triggerRestored)
                    assertEquals(expected, highlightReveals)
                    assertEquals(expected, imageFocusRestored)
                }
                dragCancelThenCommit({ assertCounts(0) }) { compose.runOnIdle { assertCounts(1) } }
            }
        }
    }

    @Test
    fun imageViewerPageRestoresFailureAndUnavailableFocusAfterEntryFocus() {
        compose.withKeyboardInput {
            var interactive by mutableStateOf(true)
            var restorePending by mutableStateOf(false)
            var localFile by mutableStateOf<LocalFileState?>(null)
            var restored = 0
            val preview =
                ArtifactPreviewState(
                    "img-1",
                    ArtifactItem("img-1", "Photo", ArtifactKind.Image, null),
                    problem = ArtifactProblem.Temporary,
                )
            renderStaticLayer("Image viewer layer", { interactive }) {
                Column(Modifier.fillMaxSize()) {
                    Button({}, Modifier.testTag("sibling")) { Text("Sibling") }
                    ImageViewerPage(
                        localFile?.let(ViewerMediaSource::Local)
                            ?: ViewerMediaSource.Artifact(preview, model = null),
                        "Photo",
                        zoom = null,
                        viewer = null,
                        modifier = Modifier.size(360.dp, 400.dp),
                        animationScale = 0f,
                        pagingFocus =
                            ViewerPagingFocus(
                                listOf(CustomAccessibilityAction("Next") { true }),
                                focusForPaging = true,
                                onViewportFocusRestored =
                                    if (restorePending) {
                                        {
                                            restorePending = false
                                            restored++
                                        }
                                    } else null,
                            ),
                    )
                }
            }
            val unavailable =
                compose.onNodeWithContentDescription(
                    compose.activity.getString(MediaR.string.artifact_image_unavailable),
                )
            val photo = compose.onNodeWithContentDescription("Photo")
            val sibling = compose.onNodeWithTag("sibling")
            fun focusSibling() {
                sibling.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                sibling.assertIsFocused()
            }

            photo.assertIsFocused()
            focusSibling()
            photo.assertIsNotFocused()

            // Cancelling a transition must not re-run initial entry focus.
            cycleInactive { interactive = it }
            photo.assertIsNotFocused()

            // Returning from source onto an already-mounted failed page must still restore focus.
            compose.runOnIdle {
                interactive = false
                restorePending = true
            }
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(0, restored) }
            compose.runOnIdle { interactive = true }
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(1, restored) }
            photo.assertIsFocused()

            // Becoming unavailable later moves focus once without re-stealing on later cycles.
            focusSibling()
            compose.runOnIdle { localFile = LocalFileState.Unavailable }
            compose.waitForIdle()
            unavailable.assertIsFocused()

            focusSibling()
            cycleInactive { interactive = it }
            val _ = unavailable.assertIsNotFocused()
        }
    }

    @Test
    fun documentSequenceStillRestoresMissingSourceFocusAfterEntryFocus() {
        compose.withKeyboardInput {
            withViewModels { viewModels ->
                ChatListApiFixture().use { api ->
                    val fixture = ArtifactApiFixture(api)
                    fixture.install()
                    val visit =
                        ArtifactPreviewVisit(
                            threadId = null,
                            entries =
                                listOf(fixture.summary, fixture.checklist).map { doc ->
                                    ArtifactPreviewEntry(
                                        doc.id,
                                        doc.title,
                                        item =
                                            ArtifactItem(
                                                doc.id,
                                                doc.title,
                                                ArtifactKind.File,
                                                null,
                                            ),
                                    )
                                },
                            start = 0,
                        )
                    val model = compose.runOnUiThread {
                        viewModels
                            .own(
                                "catalog",
                                ArtifactCatalogModel(api.service.artifacts) {
                                    throw AssertionError(it)
                                },
                            )
                            .apply {
                                setActive(true, showCatalog = false)
                                showArtifactVisit(visit)
                            }
                    }
                    val page = ArtifactPageState(selectedId = fixture.summary.id)
                    var interactive by mutableStateOf(true)
                    renderStaticLayer(
                        "Document sequence layer",
                        { interactive },
                        useOkouTheme = true,
                    ) {
                        val saveLauncher =
                            rememberLauncherForActivityResult(
                                ActivityResultContracts.StartActivityForResult(),
                            ) {}
                        ArtifactPreviewSequence(
                            model,
                            visit,
                            false,
                            {},
                            UiR.string.okou_back,
                            page,
                            saveLauncher,
                            threads = emptyList(),
                            onSource = {},
                        )
                    }
                    compose.waitUntil(5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        model.observePreview(fixture.summary.id).value?.info != null
                    }
                    val summaryNode = compose.onNodeWithContentDescription(fixture.summary.title)
                    summaryNode.assertIsFocused()

                    // Clearing focus while inactive must not re-trigger entry focus on return.
                    cycleInactive { interactive = it }
                    summaryNode.assertIsNotFocused()

                    // Source return with a missing source still restores viewport focus and
                    // finishes.
                    compose.runOnIdle {
                        interactive = false
                        page.restoreSourceArtifactId = fixture.summary.id
                    }
                    compose.waitForIdle()
                    compose.runOnIdle {
                        assertEquals(fixture.summary.id, page.restoreSourceArtifactId)
                    }
                    compose.runOnIdle { interactive = true }
                    compose.waitForIdle()
                    summaryNode.assertIsFocused()
                    compose.runOnIdle { assertNull(page.restoreSourceArtifactId) }
                }
            }
        }
    }

    @Test
    fun inactiveUnderlayDefersMailBatchActivationAndKeepsExitingCardMounted() {
        val batchId = "33333333-3333-4333-8333-333333333333"
        val reads = mutableListOf<String>()
        val service =
            mailDraftService(
                getBatch = { id ->
                    reads += id
                    MailDraftBatch(
                        title = "Launch batch",
                        drafts =
                            listOf(
                                MailDraftBatchMember(
                                    mailDraftId = "44444444-4444-4444-8444-444444444444",
                                    provider = MailDraftProvider.GMAIL,
                                    status = MailDraftStatus.DRAFT,
                                ),
                            ),
                    )
                },
            )
        withViewModels { viewModels ->
            val (cards, mailModel) =
                viewModels.mailCards(service, setOf("mailBatchSend", "mailBounceStatus"))
            // A previous visit confirmed batches. Bounce visibility requires a fresh check.
            mailModel.mountSwitches()
            mailModel.observeSwitches()
            renderNav(LocalConversationActionCards provides cards) {
                ObserveMailSwitches(mailModel)
                MailReviewCard(
                    review = MailReviewLink.Batch(batchId),
                    model = mailModel,
                    canOpen = false,
                    onOpen = {},
                    focusKey = "mail-batch-$batchId",
                    restoreFocusKey = null,
                    onFocusRestored = {},
                    unavailable = {},
                )
            }
            compose.waitUntil(5_000) { mailModel.switches.value.batchEnabled == true }
            compose.runOnIdle {
                mailModel.stopObservingSwitches()
                mailModel.unmountSwitches()
            }
            dragCancelThenCommit(
                onInactive = {
                    assertFalse(mailModel.switches.value.bounceEnabled)
                    assertTrue("Underlay must not fetch mail batch", reads.isEmpty())
                },
                afterCommit = {
                    waitForText("Launch batch")
                    compose.runOnIdle {
                        assertTrue(mailModel.switches.value.bounceEnabled)
                        assertEquals(listOf(batchId), reads)
                    }
                },
            )
            pushDetailAndVerifyDispose(
                midTransition = {
                    assertTrue(mailModel.switches.value.bounceEnabled)
                    assertNotNull(
                        "Exiting batch card should keep cached batch until disposed",
                        mailModel.batches.value[batchId]?.batch,
                    )
                },
                afterDispose = {
                    assertNull(mailModel.batches.value[batchId])
                    assertFalse(mailModel.switches.value.bounceEnabled)
                },
            )
        }
    }

    @Test
    fun inactiveUnderlayDefersWorkflowCreateFallbackFocus() {
        compose.withKeyboardInput {
            val fallbackFocus = FocusRequester()
            val filterFocus = FocusRequester()
            var restoreCreateFocus by mutableStateOf(true)
            var restored = 0
            renderNav(LocalInputModeManager provides keyboardMode) {
                Column(Modifier.fillMaxSize()) {
                    FocusProbeBox(fallbackFocus, "workflow-fallback")
                    WorkflowCatalogBody(
                        state = WorkflowState(catalog = emptyList()),
                        scope = WorkflowScope.All,
                        selectedId = null,
                        keyword = "unmatched",
                        hasPendingInput = false,
                        position = rememberLazyListState(),
                        announced = PaneReadAnnouncements(),
                        canNavigate = true,
                        canCreate = true,
                        waitingForWorkspace = false,
                        startupRecovery = null,
                        keepCreateFocus = false,
                        createError = null,
                        onCreate = {},
                        restoreCreateFocus = restoreCreateFocus,
                        onCreateFocusRestored = {
                            restoreCreateFocus = false
                            restored++
                        },
                        onScope = {},
                        onClearQuery = {},
                        onSelect = {},
                        rowStillPresent = { false },
                        returnFocus = rememberDirectoryReturnFocus(),
                        fallbackFocus = fallbackFocus,
                        filterFocus = filterFocus,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            dragCancelThenCommit({ assertEquals(0, restored) }) {
                compose.runOnIdle { assertEquals(1, restored) }
                compose.onNodeWithTag("workflow-fallback").assertIsFocused()
            }
        }
    }

    @Composable
    private fun FocusProbeBox(focusRequester: FocusRequester, tag: String) {
        Box(Modifier.size(48.dp).testTag(tag).focusRequester(focusRequester).focusable())
    }

    private fun ownerState(detail: Boolean) = owners.getValue(detail).lifecycle.currentState

    private fun <T : ViewModel> ViewModelStore.own(key: String, model: T): T = model.also {
        put(key, it)
    }

    private fun ViewModelStore.createComposer(
        service: ChatComposerService,
        journal: ComposerJournalStore,
        identity: WorkspaceIdentity = testIdentity,
    ) = own("composer", ChatComposerModel(service, journal, identity, { true }, {}, {}))

    private fun ViewModelStore.mailCards(
        service: MailDraftService,
        enabledSwitches: Set<String> = emptySet(),
    ): Pair<ConversationActionCards, MailDraftModel> {
        val switches = own("switches", WorkspaceFeatureSwitches({ enabledSwitches }))
        val cards =
            own(
                "cards",
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        mailDrafts =
                            MailDraftModel(service, switches, { throw AssertionError(it) }, scope),
                    )
                },
            )
        return cards to checkNotNull(cards.mailDrafts)
    }

    private fun mailDraftService(
        get: suspend (String) -> MailDraft = { error("Unexpected draft read") },
        getBatch: suspend (String) -> MailDraftBatch = { error("Unexpected batch read") },
    ): MailDraftService =
        object : MailDraftService {
            override suspend fun get(id: String) = get(id)

            override suspend fun getBatch(id: String) = getBatch(id)

            override fun reviewBatch(id: String) = error("Unexpected batch review")

            override suspend fun sendReviewed(
                id: String,
                messageId: String,
                answer: GmailAnswer?,
            ): Nothing = error("Unexpected Gmail review")

            override suspend fun send(id: String): MailDraft = error("Unexpected send")

            override suspend fun sendBatch(ids: List<String>) = error("Unexpected batch send")

            override suspend fun delete(id: String) = error("Unexpected delete")

            override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray =
                error("Unexpected part")

            override suspend fun downloadPart(
                id: String,
                partId: String,
                file: File,
                maxBytes: Long,
            ) = error("Unexpected download")
        }

    private fun setDetailAndAdvance(detail: Boolean, extraMillis: Long) {
        compose.runOnIdle { showingDetail = detail }
        advanceFrameAndIdle(extraMillis)
    }

    private fun pushAndPopDetail(whileDetail: () -> Unit = {}) = compose.runWithManualClock {
        setDetailAndAdvance(true, 80)
        whileDetail()
        setDetailAndAdvance(false, 300)
    }

    private fun pushDetailAndVerifyDispose(midTransition: () -> Unit, afterDispose: () -> Unit) =
        compose.runWithManualClock {
            setDetailAndAdvance(true, 80)
            compose.runOnIdle(midTransition)
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            compose.runOnIdle(afterDispose)
        }

    private fun cycleInactive(setInteractive: (Boolean) -> Unit) {
        setAndWait { setInteractive(false) }
        setAndWait { setInteractive(true) }
    }

    private fun assertWindows(present: Boolean) {
        assertEquals(present, compose.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty())
        assertEquals(present, compose.onAllNodes(isPopup()).fetchSemanticsNodes().isNotEmpty())
    }

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun render() =
        renderNav(
            size = DpSize(240.dp, 240.dp),
            pauseOnDrag = true,
            trackOwners = true,
            withTheme = false,
        ) {
            LiveDestinationBackHandler { homeBacks++ }
            Box(Modifier.fillMaxSize().background(Color.Red), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(96.dp)
                        .testTag("home")
                        .focusRequester(homeFocus)
                        .clickable { clicks++ }
                        .focusable(),
                )
            }
        }

    private fun dragCancelThenCommit(onInactive: () -> Unit, afterCommit: () -> Unit) {
        drag()
        compose.runOnIdle(onInactive)
        cancelBack()
        compose.runOnIdle(onInactive)
        drag()
        compose.runOnIdle(onInactive)
        commitBack()
        afterCommit()
    }
}

internal abstract class OkouLiveTransitionFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    protected val input = DirectNavigationEventInput()
    protected val owners = mutableMapOf<Boolean, LifecycleOwner>()
    protected val testIdentity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    protected var showingDetail by mutableStateOf(true)

    protected fun attachBackInput() {
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
    }

    protected fun setAndWait(update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
    }

    protected fun advanceFrameAndIdle(extraMillis: Long = 0L) {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        if (extraMillis > 0L) {
            compose.mainClock.advanceTimeBy(extraMillis)
            compose.waitForIdle()
        }
    }

    protected fun drag(progress: Float = 0.72f) {
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backProgressed(
                NavigationEvent(progress = progress, swipeEdge = NavigationEvent.EDGE_LEFT),
            )
        }
        compose.waitForIdle()
    }

    protected fun commitBack() = setAndWait { input.backCompleted() }

    protected fun cancelBack() = setAndWait { input.backCancelled() }

    protected fun renderStaticLayer(
        label: String,
        interactive: () -> Boolean,
        useOkouTheme: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            val layer: @Composable () -> Unit = {
                LiveTransitionContent(
                    updateTransition(true, label = label),
                    enterMillis = 0,
                    enterDelayMillis = 0,
                    exitMillis = 0,
                    modifier = Modifier.size(360.dp, 640.dp),
                    liveState = interactive(),
                    enabled = false,
                ) {
                    content()
                }
            }
            if (useOkouTheme) OkouTheme(false, content = layer) else MaterialTheme(content = layer)
        }
    }

    protected fun renderNav(
        vararg locals: ProvidedValue<*>,
        size: DpSize = DpSize(360.dp, 640.dp),
        pauseOnDrag: Boolean = false,
        trackOwners: Boolean = false,
        withTheme: Boolean = true,
        detailModifier: Modifier = Modifier,
        home: @Composable () -> Unit,
    ) {
        attachBackInput()
        compose.setContent {
            val display: @Composable () -> Unit = {
                OkouNavDisplay(
                    backStack = if (showingDetail) listOf(false, true) else listOf(false),
                    modifier = Modifier.size(size).testTag("viewport"),
                    pauseOnDrag = pauseOnDrag,
                    onBack = if (showingDetail) ({ showingDetail = false }) else null,
                    transition = { _, to, _ ->
                        WorkspacePageTransition(
                            if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                        )
                    },
                ) { detail ->
                    if (trackOwners) {
                        val owner = LocalLifecycleOwner.current
                        DisposableEffect(owner) {
                            owners[detail] = owner
                            onDispose { owners.remove(detail) }
                        }
                    }
                    if (detail) {
                        Box(detailModifier.fillMaxSize().background(Color.Blue).testTag("detail"))
                    } else {
                        home()
                    }
                }
            }
            val provided: @Composable () -> Unit =
                if (locals.isEmpty()) display
                else ({ CompositionLocalProvider(*locals, content = display) })
            if (withTheme) MaterialTheme(content = provided) else provided()
        }
    }

    protected fun renderUnderlay(
        detailModifier: Modifier = Modifier,
        underlay: @Composable () -> Unit,
    ) = renderNav(detailModifier = detailModifier, home = underlay)

    protected fun confirmedChat(id: String, title: String, date: String) =
        ConfirmedChat(
            id = id,
            title = title,
            sortAt = date,
            createdAt = date,
            updatedAt = date,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
        )

    protected fun withViewModels(block: (ViewModelStore) -> Unit) {
        val viewModels = ViewModelStore()
        try {
            block(viewModels)
        } finally {
            compose.runOnUiThread { viewModels.clear() }
        }
    }

    protected fun historyService(
        events: (threadId: String) -> List<HistoryEvent>,
        onMarkRead: () -> Unit = {},
        onFollowup: (() -> ConversationFollowup)? = null,
    ): ConversationHistoryService =
        object : ConversationHistoryService {
            override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

            override suspend fun historyArchive(url: String): List<HistoryEvent> =
                error("No archive")

            override suspend fun historyRows(
                threadId: String,
                cursor: HistoryCursor,
            ): HistoryPage {
                val decoded = events(threadId)
                val last = decoded.last()
                if (cursor.seqId >= last.seqId) return HistoryPage(emptyList(), cursor, false)
                return HistoryPage(decoded, HistoryCursor(last.id, last.seqId), false)
            }

            override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

            override suspend fun markRead(
                threadId: String,
                throughEventId: String?,
            ): ReadState {
                onMarkRead()
                return ReadState(CHAT_DATE)
            }

            override suspend fun suggestFollowup(
                threadId: String,
                userEventId: String,
            ): ConversationFollowup? = onFollowup?.invoke()
        }

    protected fun withConversationHistory(
        service: ConversationHistoryService,
        block: (ConversationHistoryModel, MutableState<ChatListUiState>) -> Unit,
    ) {
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFolder(), Dispatchers.IO)
        val lease = storage.open(testIdentity) { true }
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val history =
            ConversationHistoryModel(
                service,
                lease,
                scope,
                { true },
                { throw AssertionError(it) },
                {},
                Dispatchers.IO,
            )
        val chat = confirmedChat(CHAT_PERSONAL, "Personal chat", CHAT_DATE)
        val list =
            mutableStateOf(
                ChatListUiState(
                    confirmedAt = 1L,
                    threads = listOf(chat),
                    threadsByRecency = listOf(chat),
                ),
            )
        val failures = mutableListOf<Throwable>()
        try {
            compose.runOnUiThread { history.open(chat) }
            block(history, list)
        } catch (error: Throwable) {
            failures += error
        } finally {
            val steps =
                listOf(
                    { compose.runOnUiThread { history.close() } },
                    { scope.cancel() },
                    { lease.close() },
                    { runBlocking { storage.close() } },
                )
            for (step in steps) {
                try {
                    step()
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
