package ai.okou.android

import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreview
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.ImageViewerSurface
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerSuggestionPopup
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationActionBlock
import ai.okou.android.chat.ConversationDateTimeActions
import ai.okou.android.chat.LocalMailDrafts
import ai.okou.android.chat.MailDraft
import ai.okou.android.chat.MailDraftModel
import ai.okou.android.chat.MailDraftService
import ai.okou.android.chat.MailReviewCard
import ai.okou.android.chat.MailReviewLink
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.WorkspaceSearchDirectory
import ai.okou.android.chat.WorkspaceSearchDirectoryEntries
import ai.okou.android.chat.WorkspaceSearchResults
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.mailDraft
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.SearchResultAnchor
import ai.okou.android.updates.AppUpdateSettings
import ai.okou.android.updates.UpdateUiState
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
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
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                Box(Modifier.size(240.dp).background(Color.White).testTag("viewport")) {
                    LivePageHost(
                        showingDetail,
                        IntSize(240, 240),
                        Modifier.fillMaxSize(),
                        predictiveBack =
                            if (showingDetail) {
                                LivePredictiveBackSpec(false) { showingDetail = false }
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
                    preview = preview,
                    position = rememberScrollState(),
                    wide = false,
                    source = source,
                    restoreSourceFocus = previewRestored == 0,
                    onSourceFocusRestored = { previewRestored++ },
                    onSource = {},
                    saveResult = null,
                    sharing = false,
                    shareSnackbar = null,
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
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            scope = rememberCoroutineScope()
            MaterialTheme {
                LivePageHost(
                    showingDetail,
                    IntSize(360, 640),
                    Modifier.size(360.dp, 640.dp).testTag("viewport"),
                    predictiveBack =
                        if (showingDetail) {
                            LivePredictiveBackSpec(false) { showingDetail = false }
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
                compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
                compose.setContent {
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalSoftwareKeyboardController provides keyboard,
                        ) {
                            LivePageHost(
                                showingDetail,
                                IntSize(360, 640),
                                Modifier.size(360.dp, 640.dp).testTag("viewport"),
                                predictiveBack =
                                    if (showingDetail) {
                                        LivePredictiveBackSpec(false) { showingDetail = false }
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
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                    LivePageHost(
                        showingDetail,
                        IntSize(360, 640),
                        Modifier.size(360.dp, 640.dp).testTag("viewport"),
                        predictiveBack =
                            if (showingDetail) {
                                LivePredictiveBackSpec(false) { showingDetail = false }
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
            val mailModel =
                MailDraftModel(service, { false }, { throw AssertionError(it) }).also {
                    viewModels.put("mail", it)
                }
            val block =
                ConversationActionBlock.Mail(
                    originalUrl = "https://okou.ai/mail/drafts/$draftId",
                    review = MailReviewLink.Single(draftId),
                )
            renderUnderlay {
                CompositionLocalProvider(LocalMailDrafts provides mailModel) {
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

    private fun renderUnderlay(underlay: @androidx.compose.runtime.Composable () -> Unit) {
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme {
                LivePageHost(
                    showingDetail,
                    IntSize(360, 640),
                    Modifier.size(360.dp, 640.dp).testTag("viewport"),
                    predictiveBack =
                        if (showingDetail) {
                            LivePredictiveBackSpec(false) { showingDetail = false }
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
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            LivePageHost(
                showingDetail,
                IntSize(240, 240),
                Modifier.size(240.dp).testTag("viewport"),
                predictiveBack =
                    if (showingDetail) {
                        LivePredictiveBackSpec(false) { showingDetail = false }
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
