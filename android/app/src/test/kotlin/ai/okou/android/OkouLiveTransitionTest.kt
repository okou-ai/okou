package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.api.generated.ForYouCards
import ai.okou.android.api.generated.ForYouConsumeRequest
import ai.okou.android.api.generated.ForYouFeedbackRequest
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftBatchDraftsItem
import ai.okou.android.api.generated.MailDraftBatchDraftsItemProvider
import ai.okou.android.api.generated.MailDraftBatchDraftsItemStatus
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreview
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewSequence
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerSurface
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.ViewerPageChrome
import ai.okou.android.artifacts.ViewerPagingFocus
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatDraftAttachments
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerSuggestionPopup
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationActionBlock
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.ConversationDateTimeActions
import ai.okou.android.chat.ConversationFindHighlight
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFollowup
import ai.okou.android.chat.ConversationFollowupKind
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationHistoryService
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationRoute
import ai.okou.android.chat.ConversationTriggerSource
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.HistoryTriggerOrigin
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.MailDraft
import ai.okou.android.chat.MailDraftModel
import ai.okou.android.chat.MailDraftService
import ai.okou.android.chat.MailReviewCard
import ai.okou.android.chat.MailReviewLink
import ai.okou.android.chat.ObserveMailSwitches
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.WorkflowTriggerKind
import ai.okou.android.chat.WorkspaceSearchDirectory
import ai.okou.android.chat.WorkspaceSearchDirectoryEntries
import ai.okou.android.chat.WorkspaceSearchResults
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.conversationFindHighlight
import ai.okou.android.chat.mailDraft
import ai.okou.android.foryou.AutomationContent
import ai.okou.android.foryou.ForYouCard
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouScreen
import ai.okou.android.foryou.ForYouService
import ai.okou.android.foryou.ForYouState
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.SearchResultAnchor
import ai.okou.android.state.WorkflowScope
import ai.okou.android.state.rememberDirectoryReturnFocus
import ai.okou.android.state.rememberForYouCardPositions
import ai.okou.android.state.rememberForYouEditorState
import ai.okou.android.updates.AppUpdateSettings
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.workflows.WorkflowCatalogBody
import ai.okou.android.workflows.WorkflowState
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouLiveTransitionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    private val input = DirectNavigationEventInput()
    private val owners = mutableMapOf<Boolean, LifecycleOwner>()
    private val homeFocus = FocusRequester()
    private var showingDetail by mutableStateOf(true)
    private var clicks = 0
    private var homeBacks = 0

    @Test
    fun revealIsInertAndCommitPromotesTheSameComposition() {
        render()
        compose.runOnIdle {
            assertEquals(setOf(true), owners.keys)
            assertEquals(Lifecycle.State.RESUMED, owners.getValue(true).lifecycle.currentState)
        }

        drag()
        compose.onNodeWithTag("home").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(Lifecycle.State.STARTED, owners.getValue(false).lifecycle.currentState)
            assertEquals(Lifecycle.State.STARTED, owners.getValue(true).lifecycle.currentState)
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
    fun cancellingDisposesOnlyTheRevealedPage() {
        render()
        drag()
        val homeOwner = compose.runOnIdle { owners.getValue(false) }
        val detailOwner = compose.runOnIdle { owners.getValue(true) }
        compose.runOnIdle { input.backCancelled() }

        compose.onNodeWithTag("detail").assertIsDisplayed()
        compose.runOnIdle {
            assertSame(detailOwner, owners.getValue(true))
            assertEquals(Lifecycle.State.RESUMED, detailOwner.lifecycle.currentState)
            assertEquals(Lifecycle.State.DESTROYED, homeOwner.lifecycle.currentState)
            assertEquals(setOf(true), owners.keys)
        }
    }

    @Test
    fun predictiveBackAtZeroProgressDoesNotBleedUnderlayThroughTransparentPage() {
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                Box(Modifier.size(240.dp).background(Color.White).testTag("viewport")) {
                    OkouNavDisplay(
                        backStack = if (showingDetail) listOf(false, true) else listOf(false),
                        viewport = IntSize(240, 240),
                        modifier = Modifier.fillMaxSize(),
                        onBack =
                            if (showingDetail) {
                                { showingDetail = false }
                            } else null,
                        transition = { _, to ->
                            WorkspacePageTransition(
                                if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                            )
                        },
                    ) { detail ->
                        if (detail) {
                            // Transparent root matching OkouApp's Scaffold-backed screens.
                            Box(Modifier.fillMaxSize().testTag("detail"))
                        } else {
                            Box(Modifier.fillMaxSize().background(Color.Red).testTag("home"))
                        }
                    }
                }
            }
        }

        val viewport = compose.onNodeWithTag("viewport")
        val idle = viewport.captureToImage().toPixelMap()
        assertEquals(Color.White, idle[8, 8])

        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
        }
        compose.waitForIdle()
        val zeroProgress = viewport.captureToImage().toPixelMap()
        assertEquals(
            "Underlay bled through transparent active page at progress=0",
            Color.White,
            zeroProgress[8, 8],
        )

        compose.runOnIdle {
            input.backProgressed(
                NavigationEvent(progress = 0.72f, swipeEdge = NavigationEvent.EDGE_LEFT),
            )
        }
        compose.waitForIdle()
        val dragged = viewport.captureToImage().toPixelMap()
        assertTrue(
            "Expected red underlay to appear on the revealed edge during drag, saw ${dragged[8, 8]}",
            dragged[8, 8].red > 0.7f && dragged[8, 8].green < 0.2f && dragged[8, 8].blue < 0.2f,
        )

        compose.runOnIdle { input.backCancelled() }
        compose.waitForIdle()
        assertEquals(Color.White, viewport.captureToImage().toPixelMap()[8, 8])
    }

    @Test
    fun nonPredictivePushAndPopCapExitingLifecycleAtCreatedAndAllowReversal() {
        showingDetail = false
        render()
        compose.runOnIdle {
            assertEquals(setOf(false), owners.keys)
            assertEquals(Lifecycle.State.RESUMED, owners.getValue(false).lifecycle.currentState)
        }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { showingDetail = true }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            compose.onNodeWithTag("home").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(Lifecycle.State.RESUMED, owners.getValue(true).lifecycle.currentState)
                assertEquals(Lifecycle.State.CREATED, owners.getValue(false).lifecycle.currentState)
                assertFalse(homeFocus.requestFocus())
            }
            compose.onNodeWithTag("viewport").performTouchInput { click(center) }
            compose.runOnIdle { assertEquals(0, clicks) }

            val homeOwner = compose.runOnIdle { owners.getValue(false) }
            val detailOwner = compose.runOnIdle { owners.getValue(true) }
            compose.runOnIdle { showingDetail = false }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reducedMotionDisablesPredictiveUnderlayAndCommitsCleanly() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val original = Settings.Global.getString(resolver, setting)
        Settings.Global.putFloat(resolver, setting, 0f)
        try {
            render()
            drag()
            compose.runOnIdle { assertEquals(setOf(true), owners.keys) }
            compose.runOnIdle { input.backCompleted() }
            compose.onNodeWithTag("home").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(setOf(false), owners.keys)
                assertEquals(Lifecycle.State.RESUMED, owners.getValue(false).lifecycle.currentState)
            }
        } finally {
            Settings.Global.putString(resolver, setting, original)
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
                        onBack = {},
                        toolbar = { _, _ -> },
                        content = { modifier -> Box(modifier.testTag("expanded_inline_body")) },
                    )
                    ImageViewerSurface(
                        wide = false,
                        expanded = false,
                        setExpanded = {},
                        onBack = {},
                        overlayStart = 0.dp,
                        toolbar = { _, _ -> },
                        content = { modifier -> Box(modifier.testTag("draft_modal_body")) },
                    )
                    ComposerSuggestionPopup(
                        anchor = IntRect(0, 120, 200, 160),
                        heightLimit = 100,
                        tag = "suggestion_popup",
                    ) {
                        Box(Modifier.size(40.dp))
                    }
                }
            }
        }

        assertTrue(compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodes(isPopup()).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("expanded_inline_body").assertExists()
        compose.onNodeWithTag("draft_modal_body").assertDoesNotExist()
        compose.onNodeWithTag("suggestion_popup").assertDoesNotExist()
    }

    @Test
    fun inactiveSearchLayerDefersInputCommitsChatResolutionAnchorAndFailureRound() {
        val observedInput = TextFieldState("initial")
        val commits = mutableListOf<String>()
        val resolved = mutableListOf<Set<String>>()
        val date = "2026-11-13T00:00:00Z"
        val chat =
            ConfirmedChat(
                id = "chat-1",
                title = "Alpha chat",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val search =
            ChatSearchState(
                initialQuery = "alpha",
                anchor = SearchResultAnchor("chat-chat-1", 0, 0),
            )
        val remote =
            WorkspaceSearchResults(
                keyword = "alpha",
                messages =
                    SearchRead.Ready(
                        listOf(
                            SearchMessageHit(
                                threadId = "missing-chat",
                                seqId = 1L,
                                content = "alpha message",
                                ranges = listOf(0..4),
                            ),
                        ),
                    ),
                artifacts = SearchRead.Failed,
            )
        renderUnderlay {
            ObserveCommittedSearchInput(observedInput) { commits += it }
            WorkspaceSearchScreen(
                state =
                    ChatListUiState(
                        confirmedAt = 1L,
                        threads = listOf(chat),
                        threadsByRecency = listOf(chat),
                    ),
                search = search,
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

        compose.runOnIdle { input.backCompleted() }
        compose.waitForIdle()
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
        val keyboardMode =
            object : InputModeManager {
                override val inputMode: InputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode): Boolean = true
            }
        renderUnderlay {
            CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                WorkspaceSearchDirectoryEntries(
                    directories = listOf(WorkspaceSearchDirectory.Workflows),
                    workflowCount = 2,
                    connectedServiceCount = null,
                    enabled = true,
                    returnType = returnType,
                    onReturnHandled = { returnType = null },
                    onSelect = {},
                )
            }
        }

        drag()
        compose.runOnIdle { assertEquals(WorkspaceSearchType.Workflows, returnType) }

        compose.runOnIdle { input.backCompleted() }
        compose.waitForIdle()
        compose.runOnIdle { assertNull(returnType) }
        compose.onNodeWithTag("search_directory_Workflows").assertIsFocused()
    }

    @Test
    fun inactiveArtifactReturnFocusDefersUntilLayerBecomesInteractive() {
        var toolbarRestored = 0
        var previewRestored = 0
        val date = "2026-11-13T00:00:00Z"
        val source =
            ConfirmedChat(
                id = "source-chat",
                title = "Source chat",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val preview =
            ArtifactPreviewState(
                id = "art-1",
                item = ArtifactItem("art-1", "Summary", ArtifactKind.File, null),
            )
        renderUnderlay {
            Column(Modifier.fillMaxSize()) {
                ImageViewerToolbar(
                    backLabel = R.string.back,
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
                    source = ViewerMediaSource.Artifact(preview, model = null),
                    position = rememberScrollState(),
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

        compose.runOnIdle { input.backCompleted() }
        compose.waitForIdle()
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
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            scope = rememberCoroutineScope()
            MaterialTheme {
                OkouNavDisplay(
                    backStack = if (showingDetail) listOf(false, true) else listOf(false),
                    viewport = IntSize(360, 640),
                    modifier = Modifier.size(360.dp, 640.dp).testTag("viewport"),
                    onBack =
                        if (showingDetail) {
                            { showingDetail = false }
                        } else null,
                    transition = { _, to ->
                        WorkspacePageTransition(
                            if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                        )
                    },
                ) { detail ->
                    val owner = LocalLifecycleOwner.current
                    DisposableEffect(owner) {
                        owners[detail] = owner
                        onDispose { owners.remove(detail) }
                    }
                    if (detail) {
                        Box(Modifier.fillMaxSize().background(Color.Blue).testTag("detail"))
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            ConversationDateTimeActions(
                                date = "2026-12-11",
                                time = "09:30",
                                enabled = true,
                                clear = null,
                                pickDate = {},
                                pickTime = {},
                            )
                            SettingsModalSnackbar(
                                feedback =
                                    SettingsSheetFeedback(
                                        state = snackbar,
                                        manageTimeout = false,
                                    ),
                                width = 320.dp,
                                above = false,
                            )
                        }
                    }
                }
            }
        }

        val chooseDate = compose.activity.getString(R.string.browser_input_choose_date)
        compose.onNodeWithText(chooseDate).performClick()
        compose.runOnIdle { scope.launch { snackbar.showSnackbar("Saved") } }
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(isPopup()).fetchSemanticsNodes().isNotEmpty())

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { showingDetail = true }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(setOf(false, true), owners.keys) }
            assertTrue(compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
            assertTrue(compose.onAllNodes(isPopup()).fetchSemanticsNodes().isEmpty())

            compose.runOnIdle { showingDetail = false }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            assertTrue(compose.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty())
            assertTrue(compose.onAllNodes(isPopup()).fetchSemanticsNodes().isNotEmpty())
        } finally {
            compose.mainClock.autoAdvance = true
        }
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
            val viewModels = ViewModelStore()
            try {
                val composer =
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ChatComposerModel(
                                        fixture.service,
                                        journal,
                                        fixture.identity,
                                        { true },
                                        {},
                                        {},
                                    )
                                }
                            },
                        )[ChatComposerModel::class]
                compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
                compose.setContent {
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalSoftwareKeyboardController provides keyboard,
                        ) {
                            OkouNavDisplay(
                                backStack =
                                    if (showingDetail) listOf(false, true) else listOf(false),
                                viewport = IntSize(360, 640),
                                modifier = Modifier.size(360.dp, 640.dp).testTag("viewport"),
                                onBack =
                                    if (showingDetail) {
                                        { showingDetail = false }
                                    } else null,
                                transition = { _, to ->
                                    WorkspacePageTransition(
                                        if (to) WorkspacePageDirection.Push
                                        else WorkspacePageDirection.Pop,
                                    )
                                },
                            ) { detail ->
                                if (detail) {
                                    Box(Modifier.fillMaxSize().background(Color.Blue))
                                } else {
                                    Column(Modifier.fillMaxSize()) {
                                        Box(
                                            Modifier.size(48.dp)
                                                .testTag("other_control")
                                                .focusRequester(otherFocus)
                                                .focusable(),
                                        )
                                        ChatComposerField(
                                            model = composer,
                                            target = ComposerTarget(),
                                            focusOnOpen = true,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                compose.waitUntil(5_000) { keyboardShows == 1 }
                val messageLabel = compose.activity.getString(R.string.composer_message)
                compose.onNodeWithContentDescription(messageLabel).assertIsFocused()

                compose.runOnIdle { assertTrue(otherFocus.requestFocus()) }
                compose.onNodeWithTag("other_control").assertIsFocused()
                compose.onNodeWithContentDescription(messageLabel).assertIsNotFocused()

                compose.mainClock.autoAdvance = false
                try {
                    compose.runOnIdle { showingDetail = true }
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                    compose.mainClock.advanceTimeBy(80)
                    compose.waitForIdle()

                    compose.runOnIdle { showingDetail = false }
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                    compose.mainClock.advanceTimeBy(300)
                    compose.waitForIdle()
                } finally {
                    compose.mainClock.autoAdvance = true
                }

                compose.runOnIdle { assertEquals(1, keyboardShows) }
                compose.onNodeWithContentDescription(messageLabel).assertIsNotFocused()
            } finally {
                viewModels.clear()
            }
        }
    }

    @Test
    fun inactiveLayerDefersSettingsTriggerAndUpdateSettingsFocusRestore() {
        showingDetail = false
        var dismissTrigger: (() -> Unit)? = null
        var updateDetailsOpen by mutableStateOf(false)
        val triggerFocus = FocusRequester()
        val keyboardMode =
            object : InputModeManager {
                override val inputMode: InputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode): Boolean = true
            }
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                    OkouNavDisplay(
                        backStack = if (showingDetail) listOf(false, true) else listOf(false),
                        viewport = IntSize(360, 640),
                        modifier = Modifier.size(360.dp, 640.dp).testTag("viewport"),
                        onBack =
                            if (showingDetail) {
                                { showingDetail = false }
                            } else null,
                        transition = { _, to ->
                            WorkspacePageTransition(
                                if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                            )
                        },
                    ) { detail ->
                        if (detail) {
                            Box(Modifier.fillMaxSize().background(Color.Blue))
                        } else {
                            Column(Modifier.fillMaxSize()) {
                                SettingsTrigger(
                                    content = { dismiss -> dismissTrigger = dismiss },
                                ) { modifier, open ->
                                    Button(
                                        onClick = open,
                                        modifier =
                                            modifier
                                                .focusRequester(triggerFocus)
                                                .testTag("settings_trigger"),
                                    ) {
                                        Text("Trigger")
                                    }
                                }
                                AppUpdateSettings(
                                    state = UpdateUiState(installedVersion = "1.0.0", sdk = 35),
                                    open = { updateDetailsOpen = true },
                                    detailsOpen = updateDetailsOpen,
                                )
                            }
                        }
                    }
                }
            }
        }

        compose.runOnIdle { assertTrue(triggerFocus.requestFocus()) }
        compose.onNodeWithTag("settings_trigger").assertIsFocused().performClick()
        compose.runOnIdle { assertNotNull(dismissTrigger) }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { showingDetail = true }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()

            compose.runOnIdle { checkNotNull(dismissTrigger).invoke() }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            compose.runOnIdle { showingDetail = false }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("settings_trigger").assertIsFocused()

        val updatesTitle = compose.activity.getString(R.string.updates_title)
        compose
            .onNodeWithText(updatesTitle)
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused()
            .performClick()
        compose.runOnIdle { assertTrue(updateDetailsOpen) }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { showingDetail = true }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()

            compose.runOnIdle { updateDetailsOpen = false }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            compose.runOnIdle { showingDetail = false }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithText(updatesTitle).assertIsFocused()
    }

    @Test
    fun inactiveUnderlayDefersMailDraftActivationAndKeepsExitingCardMounted() {
        val draftId = "11111111-1111-4111-8111-111111111111"
        val reads = mutableListOf<String>()
        val service =
            object : MailDraftService {
                override suspend fun get(id: String): MailDraft {
                    reads += id
                    return mailDraft(subject = "Quarterly update")
                }

                override suspend fun getBatch(id: String): MailDraftBatch =
                    error("Unexpected batch read")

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
        val viewModels = ViewModelStore()
        try {
            val switches =
                WorkspaceFeatureSwitches({ emptySet() }).also { viewModels.put("switches", it) }
            val cards =
                ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            mailDrafts =
                                MailDraftModel(
                                    service,
                                    switches,
                                    { throw AssertionError(it) },
                                    scope,
                                ),
                        )
                    }
                    .also { viewModels.put("cards", it) }
            val mailModel = checkNotNull(cards.mailDrafts)
            val block =
                ConversationActionBlock.Mail(
                    originalUrl = "https://okou.ai/mail/drafts/$draftId",
                    review = MailReviewLink.Single(draftId),
                )
            renderUnderlay {
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    MailReviewCard(
                        block = block,
                        focusKey = "mail-$draftId",
                        links = null,
                        unavailable = {},
                    )
                }
            }

            drag()
            compose.runOnIdle { assertTrue("Underlay must not fetch mail draft", reads.isEmpty()) }
            compose.runOnIdle { input.backCancelled() }
            compose.runOnIdle { assertTrue(reads.isEmpty()) }

            drag()
            compose.runOnIdle { assertTrue(reads.isEmpty()) }
            compose.runOnIdle { input.backCompleted() }
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("Quarterly update")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.runOnIdle { assertEquals(listOf(draftId), reads) }

            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { showingDetail = true }
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(80)
                compose.waitForIdle()
                compose.runOnIdle {
                    assertNotNull(
                        "Exiting card should keep cached draft until disposed",
                        mailModel.state.value[draftId]?.draft,
                    )
                }

                compose.mainClock.advanceTimeBy(300)
                compose.waitForIdle()
                compose.runOnIdle { assertNull(mailModel.state.value[draftId]) }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        } finally {
            viewModels.clear()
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
            object : MailDraftService {
                override suspend fun get(id: String): MailDraft {
                    mailReads += id
                    return mailDraft(subject = "Quarterly update")
                }

                override suspend fun getBatch(id: String): MailDraftBatch =
                    error("Unexpected batch read")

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
        val historyService =
            object : ConversationHistoryService {
                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyArchive(url: String): List<HistoryEvent> =
                    error("No archive")

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    if (cursor.seqId >= 3L) return HistoryPage(emptyList(), cursor, false)
                    return HistoryPage(
                        listOf(
                            HistoryEvent.decode(
                                historyEventWire(
                                    promptId,
                                    1,
                                    threadId,
                                    type = "input.prompt",
                                    payload =
                                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Send the update"}]}}""",
                                ),
                            ),
                            HistoryEvent.decode(
                                historyEventWire(
                                    replyId,
                                    2,
                                    threadId,
                                    payload = """{"content":"/mail/drafts/$draftId"}""",
                                ),
                            ),
                            HistoryEvent.decode(
                                historyEventWire(
                                    completedId,
                                    3,
                                    threadId,
                                    type = "run.completed",
                                    payload = "null",
                                ),
                            ),
                        ),
                        HistoryCursor(completedId, 3),
                        false,
                    )
                }

                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    markReads.incrementAndGet()
                    return ReadState(CHAT_DATE)
                }

                override suspend fun suggestFollowup(
                    threadId: String,
                    userEventId: String,
                ): ConversationFollowup {
                    followups.incrementAndGet()
                    return ConversationFollowup("Follow up", ConversationFollowupKind.Talk)
                }
            }
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFolder(), Dispatchers.IO)
        val lease = storage.open(identity) { true }
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val viewModels = ViewModelStore()
        val history =
            ConversationHistoryModel(
                historyService,
                lease,
                scope,
                { true },
                { throw AssertionError(it) },
                {},
                Dispatchers.IO,
            )
        val chat =
            ConfirmedChat(
                id = CHAT_PERSONAL,
                title = "Personal chat",
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val list =
            mutableStateOf(
                ChatListUiState(
                    confirmedAt = 1L,
                    threads = listOf(chat),
                    threadsByRecency = listOf(chat),
                ),
            )
        val findTarget = ConversationFindTarget(replyId, null)
        val readVisit = mutableStateOf<ai.okou.android.chat.ConversationReadSession?>(null)
        try {
            val switches =
                WorkspaceFeatureSwitches({ emptySet() }).also { viewModels.put("switches", it) }
            val cards =
                ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            mailDrafts =
                                MailDraftModel(
                                    mailService,
                                    switches,
                                    { throw AssertionError(it) },
                                    scope,
                                ),
                        )
                    }
                    .also { viewModels.put("cards", it) }
            val mailModel = checkNotNull(cards.mailDrafts)
            compose.runOnUiThread { history.open(chat) }
            try {
                renderUnderlay {
                    CompositionLocalProvider(LocalConversationActionCards provides cards) {
                        ConversationRoute(
                            model = history,
                            threadId = CHAT_PERSONAL,
                            listState = list,
                            visible = LocalDestinationInteractive.current,
                            readVisit = readVisit,
                            findTarget = findTarget,
                            onFollowup = {},
                        )
                    }
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle { history.uiState.value.phase == HistoryPhase.Ready }
                }
                compose.runOnIdle {
                    readVisit.value =
                        history.beginVisit(CHAT_PERSONAL, history.uiState.value.generation)
                }

                drag()
                compose.runOnIdle {
                    assertTrue("Underlay must not fetch mail draft", mailReads.isEmpty())
                    assertEquals("Underlay must not confirm read", 0, markReads.get())
                    assertEquals("Underlay must not request follow-up", 0, followups.get())
                    assertFalse("Underlay must not consume find reveal", findTarget.positioned)
                    assertTrue("Underlay must keep find highlight", findTarget.highlighted)
                }

                compose.runOnIdle { input.backCancelled() }
                compose.waitForIdle()
                compose.runOnIdle {
                    assertTrue(mailReads.isEmpty())
                    assertEquals(0, markReads.get())
                    assertEquals(0, followups.get())
                    assertFalse(findTarget.positioned)
                    assertTrue(findTarget.highlighted)
                }

                drag()
                compose.runOnIdle { input.backCompleted() }
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasText("Quarterly update"))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        markReads.get() >= 1 && followups.get() >= 1 && findTarget.positioned
                    }
                }
                compose.runOnIdle { assertEquals(listOf(draftId), mailReads) }

                compose.mainClock.autoAdvance = false
                try {
                    compose.runOnIdle { showingDetail = true }
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                    compose.mainClock.advanceTimeBy(80)
                    compose.waitForIdle()
                    compose.runOnIdle {
                        assertNotNull(
                            "Exiting conversation should keep MailReviewCard mounted until dispose",
                            mailModel.state.value[draftId]?.draft,
                        )
                    }

                    compose.mainClock.advanceTimeBy(300)
                    compose.waitForIdle()
                    compose.runOnIdle { assertNull(mailModel.state.value[draftId]) }
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            } finally {
                compose.runOnIdle { readVisit.value?.let(history::endVisit) }
            }
        } finally {
            compose.runOnIdle {
                history.close()
                scope.cancel()
                lease.close()
                viewModels.clear()
            }
        }
    }

    @Test
    fun forYouTitleFocusRunsOncePerSelectionAcrossInteractiveCycles() {
        showingDetail = false
        val otherFocus = FocusRequester()
        val keyboardMode =
            object : InputModeManager {
                override val inputMode: InputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode): Boolean = true
            }
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val cache =
            ChatCacheStore(compose.activity.application, temporary.newFolder(), Dispatchers.IO)
        val journal = ComposerJournalStore(compose.activity, temporary.newFolder())
        val viewModels = ViewModelStore()
        val json = Json { ignoreUnknownKeys = true }
        val chatService =
            object : TestChatService() {
                override suspend fun chatSnapshot(): ChatSnapshot =
                    json.decodeFromString(
                        """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
                    )

                override suspend fun chatEvents(since: Long?): ChatEvents =
                    ChatEvents(emptyList(), false)

                override suspend fun indicators(): Indicators = Indicators(emptyMap(), emptyMap())

                override suspend fun draftThreadIds(): List<String> = emptyList()
            }
        val forYouService =
            object : ForYouService {
                override suspend fun unreadCount(): Long = 0L

                override suspend fun cards(): ForYouCards = ForYouCards(emptyList())

                override suspend fun markRead(id: String) = Unit

                override suspend fun source(id: String): ChatThreadMetadata? = null

                override suspend fun consume(id: String, request: ForYouConsumeRequest) = Unit

                override suspend fun feedback(id: String, request: ForYouFeedbackRequest) = Unit

                override suspend fun dismissEvent(id: String) = Unit

                override suspend fun enableAutomation(id: String) = Unit
            }
        val card =
            ForYouCard.Automation(
                id = "card-1",
                content =
                    AutomationContent(
                        automationId = "auto-1",
                        automationName = "Daily digest",
                        automationDescription = "Check morning updates",
                        consecutiveFailures = 2,
                        recoveryScheduled = false,
                    ),
            )
        val state = mutableStateOf(ForYouState(cards = listOf(card), selectedId = card.id))
        try {
            val chats =
                ViewModelProvider.create(
                        viewModels,
                        viewModelFactory {
                            initializer {
                                ChatListModel(
                                    chatService,
                                    cache,
                                    identity,
                                    { true },
                                    {},
                                    Dispatchers.IO,
                                )
                            }
                        },
                    )[ChatListModel::class]
            val composer =
                ViewModelProvider.create(
                        viewModels,
                        viewModelFactory {
                            initializer {
                                ChatComposerModel(
                                    TestChatComposerService(),
                                    journal,
                                    identity,
                                    { true },
                                    {},
                                    {},
                                )
                            }
                        },
                    )[ChatComposerModel::class]
            val forYou =
                ViewModelProvider.create(
                        viewModels,
                        viewModelFactory {
                            initializer {
                                ForYouModel(
                                    forYouService,
                                    chats,
                                    CompletableDeferred(composer),
                                    { true },
                                    {},
                                )
                            }
                        },
                    )[ForYouModel::class]
            compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                        OkouNavDisplay(
                            backStack = if (showingDetail) listOf(false, true) else listOf(false),
                            viewport = IntSize(360, 640),
                            modifier = Modifier.size(360.dp, 640.dp).testTag("viewport"),
                            onBack =
                                if (showingDetail) {
                                    { showingDetail = false }
                                } else null,
                            transition = { _, to ->
                                WorkspacePageTransition(
                                    if (to) WorkspacePageDirection.Push
                                    else WorkspacePageDirection.Pop,
                                )
                            },
                        ) { detail ->
                            if (detail) {
                                Box(Modifier.fillMaxSize().background(Color.Blue))
                            } else {
                                Column(Modifier.fillMaxSize()) {
                                    Box(
                                        Modifier.size(48.dp)
                                            .testTag("other_control")
                                            .focusRequester(otherFocus)
                                            .focusable(),
                                    )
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
                        }
                    }
                }
            }

            compose.waitForIdle()
            compose.onNodeWithTag("for_you_card_title").assertIsFocused()

            compose.runOnIdle { assertTrue(otherFocus.requestFocus()) }
            compose.onNodeWithTag("other_control").assertIsFocused()
            compose.onNodeWithTag("for_you_card_title").assertIsNotFocused()

            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { showingDetail = true }
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(80)
                compose.waitForIdle()

                compose.runOnIdle { showingDetail = false }
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(300)
                compose.waitForIdle()
            } finally {
                compose.mainClock.autoAdvance = true
            }

            compose.onNodeWithTag("for_you_card_title").assertIsNotFocused()
        } finally {
            viewModels.clear()
        }
    }

    @Test
    fun inactiveLayerDefersTriggerFindHighlightAndDraftAttachmentSideEffects() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        var triggerRestored by mutableStateOf(0)
        var highlightReveals = 0
        var imageFocusRestored by mutableStateOf(0)
        val findTarget = ConversationFindTarget("msg-1", null)
        val attachment =
            DraftChatAttachment(
                key = "att-1",
                filename = "photo.png",
                contentType = "image/png",
                staged = false,
                reference = ChatAttachmentReference("file-1", "photo.png", "image/png"),
            )
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val journal = ComposerJournalStore(compose.activity, temporary.newFolder())
        val viewModels = ViewModelStore()
        try {
            compose.activityRule.scenario.recreate()
            val composer =
                ViewModelProvider.create(
                        viewModels,
                        viewModelFactory {
                            initializer {
                                ChatComposerModel(
                                    TestChatComposerService(),
                                    journal,
                                    identity,
                                    { true },
                                    {},
                                    {},
                                )
                            }
                        },
                    )[ChatComposerModel::class]
            renderUnderlay {
                Column(Modifier.fillMaxSize()) {
                    ConversationTriggerSource(
                        messageId = "msg-1",
                        origin =
                            HistoryTriggerOrigin.Workflow(
                                name = "Morning brief",
                                workflowId = "wf-1",
                                kind = WorkflowTriggerKind.Scheduled,
                            ),
                        links =
                            ConversationLinkActions(
                                open = { _, _ -> },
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
                                    target = findTarget,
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

            drag()
            compose.runOnIdle {
                assertEquals(0, triggerRestored)
                assertEquals(0, highlightReveals)
                assertEquals(0, imageFocusRestored)
            }

            compose.runOnIdle { input.backCancelled() }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(0, triggerRestored)
                assertEquals(0, highlightReveals)
                assertEquals(0, imageFocusRestored)
            }

            drag()
            compose.runOnIdle { input.backCompleted() }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(1, triggerRestored)
                assertEquals(1, highlightReveals)
                assertEquals(1, imageFocusRestored)
            }
        } finally {
            viewModels.clear()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun imageViewerPageRestoresFailureAndUnavailableFocusAfterEntryFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            var interactive by mutableStateOf(true)
            var restorePending by mutableStateOf(false)
            var localFile by mutableStateOf<LocalFileState?>(null)
            var restored = 0
            val preview =
                ArtifactPreviewState(
                    id = "img-1",
                    item = ArtifactItem("img-1", "Photo", ArtifactKind.Image, null),
                    problem = ArtifactProblem.Temporary,
                )
            compose.setContent {
                MaterialTheme {
                    LiveTransitionContent(
                        updateTransition(true, label = "Image viewer layer"),
                        enterMillis = 0,
                        enterDelayMillis = 0,
                        exitMillis = 0,
                        modifier = Modifier.size(360.dp, 640.dp),
                        liveState = interactive,
                        enabled = false,
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            Button(
                                onClick = {},
                                modifier = Modifier.testTag("sibling"),
                            ) {
                                Text("Sibling")
                            }
                            ImageViewerPage(
                                source =
                                    localFile?.let { ViewerMediaSource.Local(it) }
                                        ?: ViewerMediaSource.Artifact(preview, model = null),
                                description = "Photo",
                                zoom = null,
                                viewer = null,
                                modifier = Modifier.size(360.dp, 400.dp),
                                animationScale = 0f,
                                pagingFocus =
                                    ViewerPagingFocus(
                                        actions =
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
                }
            }

            val unavailableLabel = compose.activity.getString(R.string.artifact_image_unavailable)
            val sibling = compose.onNodeWithTag("sibling")
            compose.onNodeWithContentDescription("Photo").assertIsFocused()

            sibling.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            sibling.assertIsFocused()
            compose.onNodeWithContentDescription("Photo").assertIsNotFocused()

            // Cancelling a transition must not re-run initial entry focus.
            compose.runOnIdle { interactive = false }
            compose.waitForIdle()
            compose.runOnIdle { interactive = true }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Photo").assertIsNotFocused()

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
            compose.onNodeWithContentDescription("Photo").assertIsFocused()

            // Becoming unavailable later moves focus once without re-stealing on later cycles.
            sibling.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            sibling.assertIsFocused()
            compose.runOnIdle { localFile = LocalFileState.Unavailable }
            compose.waitForIdle()
            compose.onNodeWithContentDescription(unavailableLabel).assertIsFocused()

            sibling.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            sibling.assertIsFocused()
            compose.runOnIdle { interactive = false }
            compose.waitForIdle()
            compose.runOnIdle { interactive = true }
            compose.waitForIdle()
            compose.onNodeWithContentDescription(unavailableLabel).assertIsNotFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun documentSequenceStillRestoresMissingSourceFocusAfterEntryFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val viewModels = ViewModelStore()
        try {
            compose.activityRule.scenario.recreate()
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries =
                            listOf(
                                ArtifactPreviewEntry(
                                    fixture.summary.id,
                                    fixture.summary.title,
                                    item =
                                        ArtifactItem(
                                            fixture.summary.id,
                                            fixture.summary.title,
                                            ArtifactKind.File,
                                            null,
                                        ),
                                ),
                                ArtifactPreviewEntry(
                                    fixture.checklist.id,
                                    fixture.checklist.title,
                                    item =
                                        ArtifactItem(
                                            fixture.checklist.id,
                                            fixture.checklist.title,
                                            ArtifactKind.File,
                                            null,
                                        ),
                                ),
                            ),
                        start = 0,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            showArtifactVisit(visit)
                        }
                }
                val page = ArtifactPageState(selectedId = fixture.summary.id)
                var interactive by mutableStateOf(true)
                compose.setContent {
                    OkouTheme(false) {
                        val saveLauncher =
                            rememberLauncherForActivityResult(
                                ActivityResultContracts.StartActivityForResult(),
                            ) {}
                        LiveTransitionContent(
                            updateTransition(true, label = "Document sequence layer"),
                            enterMillis = 0,
                            enterDelayMillis = 0,
                            exitMillis = 0,
                            modifier = Modifier.size(360.dp, 640.dp),
                            liveState = interactive,
                            enabled = false,
                        ) {
                            ArtifactPreviewSequence(
                                model = model,
                                visit = visit,
                                wide = false,
                                onBack = {},
                                backLabel = R.string.back,
                                page = page,
                                saveLauncher = saveLauncher,
                                threads = emptyList(),
                                onSource = {},
                            )
                        }
                    }
                }

                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    model.observePreview(fixture.summary.id).value?.info != null
                }
                compose.onNodeWithContentDescription(fixture.summary.title).assertIsFocused()

                // Clearing focus while inactive must not re-trigger entry focus on return.
                compose.runOnIdle { interactive = false }
                compose.waitForIdle()
                compose.runOnIdle { interactive = true }
                compose.waitForIdle()
                compose.onNodeWithContentDescription(fixture.summary.title).assertIsNotFocused()

                // Source return with a missing source still restores viewport focus and finishes.
                compose.runOnIdle {
                    interactive = false
                    page.restoreSourceArtifactId = fixture.summary.id
                }
                compose.waitForIdle()
                compose.runOnIdle { assertEquals(fixture.summary.id, page.restoreSourceArtifactId) }

                compose.runOnIdle { interactive = true }
                compose.waitForIdle()
                compose.onNodeWithContentDescription(fixture.summary.title).assertIsFocused()
                compose.runOnIdle { assertNull(page.restoreSourceArtifactId) }
            }
        } finally {
            viewModels.clear()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun inactiveUnderlayDefersMailBatchActivationAndKeepsExitingCardMounted() {
        val batchId = "33333333-3333-4333-8333-333333333333"
        val reads = mutableListOf<String>()
        val service =
            object : MailDraftService {
                override suspend fun get(id: String): MailDraft = error("Unexpected draft read")

                override suspend fun getBatch(id: String): MailDraftBatch {
                    reads += id
                    return MailDraftBatch(
                        title = "Launch batch",
                        drafts =
                            listOf(
                                MailDraftBatchDraftsItem(
                                    mailDraftId = "44444444-4444-4444-8444-444444444444",
                                    provider = MailDraftBatchDraftsItemProvider.GMAIL,
                                    status = MailDraftBatchDraftsItemStatus.DRAFT,
                                ),
                            ),
                    )
                }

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
        val viewModels = ViewModelStore()
        try {
            val enabled = setOf("mailBatchSend", "mailBounceStatus")
            val switches =
                WorkspaceFeatureSwitches({ enabled }).also { viewModels.put("switches", it) }
            val cards =
                ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            mailDrafts =
                                MailDraftModel(
                                    service,
                                    switches,
                                    { throw AssertionError(it) },
                                    scope,
                                ),
                        )
                    }
                    .also { viewModels.put("cards", it) }
            val mailModel = checkNotNull(cards.mailDrafts)
            // A previous visit confirmed batches. Bounce visibility requires a fresh check.
            mailModel.mountSwitches()
            mailModel.observeSwitches()
            val block =
                ConversationActionBlock.Mail(
                    originalUrl = "https://okou.ai/mail/batches/$batchId",
                    review = MailReviewLink.Batch(batchId),
                )
            renderUnderlay {
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    ObserveMailSwitches(mailModel)
                    MailReviewCard(
                        block = block,
                        focusKey = "mail-batch-$batchId",
                        links = null,
                        unavailable = {},
                    )
                }
            }
            compose.waitUntil(5_000) { mailModel.switches.value.batchEnabled == true }
            compose.runOnIdle {
                mailModel.stopObservingSwitches()
                mailModel.unmountSwitches()
            }

            drag()
            compose.runOnIdle {
                assertFalse(mailModel.switches.value.bounceEnabled)
                assertTrue("Underlay must not fetch mail batch", reads.isEmpty())
            }
            compose.runOnIdle { input.backCancelled() }
            compose.runOnIdle { assertTrue(reads.isEmpty()) }

            drag()
            compose.runOnIdle { assertTrue(reads.isEmpty()) }
            compose.runOnIdle { input.backCompleted() }
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("Launch batch")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.runOnIdle {
                assertTrue(mailModel.switches.value.bounceEnabled)
                assertEquals(listOf(batchId), reads)
            }

            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { showingDetail = true }
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(80)
                compose.waitForIdle()
                compose.runOnIdle {
                    assertTrue(mailModel.switches.value.bounceEnabled)
                    assertNotNull(
                        "Exiting batch card should keep cached batch until disposed",
                        mailModel.batches.value[batchId]?.batch,
                    )
                }

                compose.mainClock.advanceTimeBy(300)
                compose.waitForIdle()
                compose.runOnIdle {
                    assertNull(mailModel.batches.value[batchId])
                    assertFalse(mailModel.switches.value.bounceEnabled)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        } finally {
            viewModels.clear()
        }
    }

    @Test
    fun inactiveUnderlayDefersWorkflowCreateFallbackFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fallbackFocus = FocusRequester()
            val filterFocus = FocusRequester()
            var restoreCreateFocus by mutableStateOf(true)
            var restored = 0
            val keyboardMode =
                object : InputModeManager {
                    override val inputMode = InputMode.Keyboard

                    override fun requestInputMode(inputMode: InputMode) = true
                }
            renderUnderlay {
                CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                    Column(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.size(48.dp)
                                .focusRequester(fallbackFocus)
                                .focusable()
                                .testTag("workflow-fallback"),
                        )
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
            }

            drag()
            compose.runOnIdle { assertEquals(0, restored) }

            compose.runOnIdle { input.backCancelled() }
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(0, restored) }

            drag()
            compose.runOnIdle { input.backCompleted() }
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(1, restored) }
            compose.onNodeWithTag("workflow-fallback").assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun renderUnderlay(underlay: @androidx.compose.runtime.Composable () -> Unit) {
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme {
                OkouNavDisplay(
                    backStack = if (showingDetail) listOf(false, true) else listOf(false),
                    viewport = IntSize(360, 640),
                    modifier = Modifier.size(360.dp, 640.dp).testTag("viewport"),
                    onBack =
                        if (showingDetail) {
                            { showingDetail = false }
                        } else null,
                    transition = { _, to ->
                        WorkspacePageTransition(
                            if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                        )
                    },
                ) { detail ->
                    if (detail) {
                        Box(Modifier.fillMaxSize().background(Color.Blue).testTag("detail"))
                    } else {
                        underlay()
                    }
                }
            }
        }
    }

    private fun render() {
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            OkouNavDisplay(
                backStack = if (showingDetail) listOf(false, true) else listOf(false),
                viewport = IntSize(240, 240),
                modifier = Modifier.size(240.dp).testTag("viewport"),
                pauseOnDrag = true,
                onBack =
                    if (showingDetail) {
                        { showingDetail = false }
                    } else null,
                transition = { _, to ->
                    WorkspacePageTransition(
                        if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                    )
                },
            ) { detail ->
                val owner = LocalLifecycleOwner.current
                DisposableEffect(owner) {
                    owners[detail] = owner
                    onDispose { owners.remove(detail) }
                }
                if (detail) {
                    Box(Modifier.fillMaxSize().background(Color.Blue).testTag("detail"))
                } else {
                    LiveDestinationBackHandler { homeBacks++ }
                    Box(
                        Modifier.fillMaxSize().background(Color.Red),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(96.dp)
                                .testTag("home")
                                .focusRequester(homeFocus)
                                .clickable { clicks++ }
                                .focusable(),
                        )
                    }
                }
            }
        }
    }

    private fun drag() {
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backProgressed(
                NavigationEvent(progress = 0.72f, swipeEdge = NavigationEvent.EDGE_LEFT),
            )
        }
        compose.waitForIdle()
    }
}
