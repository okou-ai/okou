package ai.okou.android

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.CustomConnectorAuthMode
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactVisibilityLifecycle
import ai.okou.android.artifacts.ChatArtifactSequence
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.LoadNextArtifactPage
import ai.okou.android.artifacts.PresentationViewerPage
import ai.okou.android.auth.WorkspaceChooser
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceLogo
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConversationActionBlock
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationCodeBody
import ai.okou.android.chat.ConversationCodeCard
import ai.okou.android.chat.ConversationCodeSource
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.ConversationRunControlVerification
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.MailDraft
import ai.okou.android.chat.MailDraftAttachment
import ai.okou.android.chat.MailDraftBody
import ai.okou.android.chat.MailDraftImage
import ai.okou.android.chat.MailDraftModel
import ai.okou.android.chat.MailDraftProvider
import ai.okou.android.chat.MailDraftService
import ai.okou.android.chat.MailDraftStatus
import ai.okou.android.chat.MailPartPreview
import ai.okou.android.chat.MailReviewCard
import ai.okou.android.chat.MailReviewLink
import ai.okou.android.chat.RestoreRenameOriginFocus
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.RunControlPhase
import ai.okou.android.chat.RunControlService
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.visibleImageState
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorProblem
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.CustomConnectorAuthorization
import ai.okou.android.connectors.CustomConnectorAuthorizationSheet
import ai.okou.android.connectors.CustomConnectorAuthorizationStep
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.connectors.DirectConnectorDetailScreen
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.instructions.InstructionsPhase
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.instructions.PersonalInstructionsModel
import ai.okou.android.instructions.PersonalInstructionsSettings
import ai.okou.android.settings.BuiltInToolsPage
import ai.okou.android.settings.BuiltInToolsService
import ai.okou.android.settings.BuiltInToolsSettings
import ai.okou.android.settings.DataToolFamily
import ai.okou.android.settings.FeatureSwitchPage
import ai.okou.android.settings.FeatureSwitchSettings
import ai.okou.android.settings.ModelUsagePage
import ai.okou.android.settings.ModelUsageSettings
import ai.okou.android.settings.PushDiagnosticsSettings
import android.graphics.Bitmap
import android.os.Looper
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class StartedLifecycleSideEffectsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun settingsModalDoesNotMountWhileStartedAndStaysMountedAcrossPause() {
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        var mounted = false
        var mountCount = 0
        var backCalls = 0
        var dismissCalls = 0
        val input = DirectNavigationEventInput()
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme {
                ScopedEntryLifecycleOwner(maxState) {
                    SettingsModal(
                        onDismiss = { dismissCalls++ },
                        fullScreen = true,
                        onBack = { backCalls++ },
                    ) {
                        DisposableEffect(Unit) {
                            mountCount++
                            mounted = true
                            onDispose { mounted = false }
                        }
                        Text("Modal body")
                    }
                }
            }
        }

        compose.runOnIdle {
            assertFalse(mounted)
            assertEquals(0, mountCount)
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backCompleted()
            assertEquals(0, backCalls)
            assertEquals(0, dismissCalls)
            maxState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(mounted)
            assertEquals(1, mountCount)
        }
        compose.onNodeWithText("Modal body").assertIsDisplayed()

        compose.runOnIdle { maxState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(mounted)
            assertEquals(1, mountCount)
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backCompleted()
            assertEquals(0, backCalls)
            assertEquals(0, dismissCalls)
        }
    }

    @Test
    fun loadNextArtifactPageDefersWhileStartedAndLoadsOnResume() {
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        val page = ArtifactPage(emptyList(), "next")
        var requests by mutableIntStateOf(0)
        compose.setContent {
            ScopedEntryLifecycleOwner(maxState) {
                val position = rememberLazyListState()
                LoadNextArtifactPage(position, page) { requests++ }
                LazyColumn(Modifier.height(60.dp), state = position) {
                    item(key = "empty") { Text("Empty", Modifier.height(60.dp)) }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(0, requests)
            maxState = Lifecycle.State.RESUMED
        }
        awaitCondition { requests == 1 }
    }

    @Test
    fun artifactVisibilityAndChatArtifactSequenceDeferWhileStartedAndResumeOnEntry() {
        ChatListApiFixture().use { api ->
            val artifactFixture = ArtifactApiFixture(api)
            artifactFixture.install()
            val model = compose.runOnUiThread {
                ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            val visit =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                source = "/artifacts/artifacts2.md",
                                description = artifactFixture.summary.title,
                            ),
                        ),
                    start = 0,
                )
            var maxState by mutableStateOf(Lifecycle.State.STARTED)
            try {
                compose.setContent {
                    MaterialTheme {
                        ScopedEntryLifecycleOwner(maxState) {
                            ArtifactVisibilityLifecycle(model)
                            ChatArtifactSequence(model, visit, wide = false, onBack = {})
                        }
                    }
                }

                compose.waitForIdle()
                compose.runOnIdle {
                    assertFalse(model.active)
                    assertEquals(0, artifactFixture.requestedReferences.size)
                    maxState = Lifecycle.State.RESUMED
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.active && artifactFixture.requestedReferences.isNotEmpty()
                    }
                }

                compose.runOnIdle { maxState = Lifecycle.State.STARTED }
                compose.waitForIdle()
                compose.runOnIdle { assertFalse(model.active) }
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    compose.runOnUiThread { model.viewModelScope.cancel() }
                    compose.waitUntil("artifact model cancellation to complete", 5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }

    @Test
    fun imageViewerGroupScopesPassiveNeighborPageToStartedLifecycle() {
        val pager = PagerState(currentPage = 0) { 2 }
        val lifecycles = mutableMapOf<Int, Lifecycle.State>()
        val interactives = mutableMapOf<Int, Boolean>()
        compose.setContent {
            MaterialTheme {
                ImageViewerGroup(
                    pager = pager,
                    wide = false,
                    activeUnavailable = true,
                    keepNeighbors = true,
                    toolbar = { _, _ -> },
                ) { index, _, _, _, modifier, _ ->
                    lifecycles[index] =
                        LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
                    interactives[index] = LocalDestinationInteractive.current
                    Box(modifier) { Text("Page $index") }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(Lifecycle.State.RESUMED, lifecycles[0])
            assertEquals(true, interactives[0])
            assertEquals(Lifecycle.State.STARTED, lifecycles[1])
            assertEquals(false, interactives[1])
        }

        compose.runOnIdle { runBlocking { pager.scrollToPage(1) } }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(Lifecycle.State.STARTED, lifecycles[0])
            assertEquals(false, interactives[0])
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
            assertEquals(true, interactives[1])
        }
    }

    @Test
    fun conversationInlineImageDefersNetworkFetchWhileStarted() {
        ChatListApiFixture().use { api ->
            val inlineFixture = InlineImageFixture(api)
            inlineFixture.install()
            val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
            val images = InlineArtifactImages(api.service.artifacts, scope) { throw it }
            val request =
                InlineImageRequest(
                    CHAT_PERSONAL,
                    "/artifacts/${inlineFixture.readyReference}",
                    240,
                )
            var maxState by mutableStateOf(Lifecycle.State.STARTED)
            try {
                compose.setContent {
                    ScopedEntryLifecycleOwner(maxState) { images.visibleImageState(request) }
                }

                compose.waitForIdle()
                compose.runOnIdle {
                    assertEquals(0, inlineFixture.references.size)
                    assertEquals(0, inlineFixture.thumbnails.size)
                    maxState = Lifecycle.State.RESUMED
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle { inlineFixture.references.isNotEmpty() }
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationCodeCardDefersMermaidRenderingWhileStarted() {
        val renderer = ConversationMermaidRenderer(compose.activity)
        val source = ConversationCodeSource("mermaid", "graph TD\nA --> B", closed = true)
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        val resizes = AtomicInteger()
        compose.setContent {
            MaterialTheme {
                ScopedEntryLifecycleOwner(maxState) {
                    ConversationCodeCard(
                        source = source,
                        body =
                            ConversationCodeBody(
                                reader =
                                    ConversationCodeActions(
                                        open = { _, _ -> },
                                        returning = null,
                                        restored = {},
                                        feedback = {},
                                        mermaid = renderer,
                                        beforeDiagramResize = { resizes.incrementAndGet() },
                                    ),
                                messageId = "msg-1",
                                index = 0,
                                restoreReply = {},
                            ),
                        path = "0",
                    )
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(0, resizes.get())
            maxState = Lifecycle.State.RESUMED
        }
        awaitCondition { resizes.get() == 1 }
    }

    @Test
    fun conversationRunControlVerificationDefersChecksWhileStarted() {
        val historyRowReads = AtomicInteger()
        val detailReads = AtomicInteger()
        val runningPrompt =
            HistoryEvent.decode(
                historyEventWire(
                    "10000000-0000-4000-8000-000000000021",
                    1L,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Keep running"}]}}""",
                    run = HISTORY_RUN,
                ),
            )
        val thread =
            Json.decodeFromString<ChatArchive>(
                    """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
                )
                .chatThreads
                .single()
        val service =
            object : RunControlService {
                override suspend fun sendControl(request: SendRequest): AcceptedInput =
                    AcceptedInput(threadId = CHAT_PERSONAL, createdAt = CHAT_DATE)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyArchive(url: String): List<HistoryEvent> = emptyList()

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    historyRowReads.incrementAndGet()
                    val rows = if (cursor.seqId < 1L) listOf(runningPrompt) else emptyList()
                    return HistoryPage(rows, HistoryCursor(runningPrompt.id, 1L), false)
                }

                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    detailReads.incrementAndGet()
                    return ThreadDetail(null)
                }

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState = ReadState(CHAT_DATE)
            }
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFolder(), Dispatchers.IO)
        val lease = storage.open(identity) { true }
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
        val owners = RunControlOwners()
        val store = ViewModelStore()
        val controls = compose.runOnUiThread {
            RunControlsModel(
                    service,
                    owners,
                    identity,
                    history,
                    { true },
                    { throw AssertionError(it) },
                    Dispatchers.IO,
                )
                .also { store.put("controls", it) }
        }
        var mounted by mutableStateOf(false)
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        try {
            compose.setContent {
                if (mounted) {
                    ScopedEntryLifecycleOwner(maxState) {
                        ConversationRunControlVerification(controls, history, CHAT_PERSONAL)
                    }
                }
            }
            compose.runOnUiThread { history.open(thread) }
            awaitCondition {
                val state = history.uiState.value
                state.phase == HistoryPhase.Ready && state.detailPhase == ChatReadPhase.Ready
            }
            val rowsBeforeStop = historyRowReads.get()
            val detailsBeforeStop = detailReads.get()
            compose.runOnUiThread { controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN)) }
            awaitCondition {
                controls.uiState.value.phases.values.any { it == RunControlPhase.Accepted } &&
                    historyRowReads.get() > rowsBeforeStop &&
                    detailReads.get() > detailsBeforeStop &&
                    history.uiState.value.phase == HistoryPhase.Ready &&
                    history.uiState.value.detailPhase == ChatReadPhase.Ready
            }
            val rowsBeforeMount = historyRowReads.get()
            compose.runOnIdle { mounted = true }

            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(rowsBeforeMount, historyRowReads.get())
                assertEquals(
                    listOf(RunControlPhase.Accepted),
                    controls.uiState.value.phases.values.toList(),
                )
                maxState = Lifecycle.State.RESUMED
            }
            awaitCondition { historyRowReads.get() > rowsBeforeMount }
        } finally {
            compose.runOnIdle {
                mounted = false
                store.clear()
            }
            scope.cancel()
            lease.close()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun mailReviewCardAndInlineImageDeferWhileStartedAndKeepCacheAcrossPause() {
        val png = tinyPngBytes()
        val draftId = "10000000-0000-4000-8000-000000000010"
        val draft =
            testMailDraft(
                bodyHtml = """<p>Hello</p><img src="cid:chart1" alt="Inline chart"/>""",
                inlineImages = listOf(MailDraftImage("chart1", "part-1", "Inline chart")),
            )
        val draftReads = AtomicInteger()
        val partReads = AtomicInteger()
        val store = ViewModelStore()
        val cards = compose.runOnUiThread {
            testMailCards(
                store = store,
                onGet = {
                    draftReads.incrementAndGet()
                    draft
                },
                onPart = { _, _ ->
                    partReads.incrementAndGet()
                    png
                },
            )
        }
        val model = checkNotNull(cards.mailDrafts)
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        try {
            compose.setContent {
                MaterialTheme {
                    ScopedEntryLifecycleOwner(maxState) {
                        CompositionLocalProvider(LocalConversationActionCards provides cards) {
                            Column {
                                MailReviewCard(
                                    block =
                                        ConversationActionBlock.Mail(
                                            "https://app.okou.ai/mail/drafts/$draftId",
                                            MailReviewLink.Single(draftId),
                                        ),
                                    focusKey = "mail-card",
                                    links = null,
                                    unavailable = {},
                                )
                                MailDraftBody(model, draftId, draft) {}
                            }
                        }
                    }
                }
            }

            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(0, draftReads.get())
                assertEquals(0, partReads.get())
                maxState = Lifecycle.State.RESUMED
            }
            awaitCondition { draftReads.get() == 1 && partReads.get() == 1 }
            compose.waitUntilAtLeastOneExists(hasContentDescription("Inline chart"), 5_000)
            compose.onNodeWithContentDescription("Inline chart").assertIsDisplayed()

            compose.runOnIdle { maxState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Inline chart").assertIsDisplayed()
            assertEquals(1, partReads.get())

            compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Inline chart").assertIsDisplayed()
            assertEquals(1, partReads.get())
        } finally {
            compose.runOnIdle { store.clear() }
        }
    }

    @Test
    fun mailPartPreviewDefersDownloadWhileStartedAndRetainsFileAcrossPause() {
        val draftId = "10000000-0000-4000-8000-000000000011"
        val attachment = MailDraftAttachment("notes.txt", "text/plain", 12L, partId = "att-1")
        val downloads = AtomicInteger()
        var downloadedFile: File? = null
        val store = ViewModelStore()
        val model = compose.runOnUiThread {
            checkNotNull(
                testMailCards(
                        store = store,
                        onDownloadPart = { _, _, file ->
                            downloads.incrementAndGet()
                            file.writeText("Release note")
                            downloadedFile = file
                        },
                    )
                    .mailDrafts,
            )
        }
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        try {
            compose.setContent {
                MaterialTheme {
                    ScopedEntryLifecycleOwner(maxState) {
                        MailPartPreview(model, draftId, attachment, close = {})
                    }
                }
            }

            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(0, downloads.get())
                assertNull(downloadedFile)
                maxState = Lifecycle.State.RESUMED
            }
            awaitCondition { downloads.get() == 1 }
            val readyFile = checkNotNull(downloadedFile)
            assertTrue(readyFile.isFile)

            compose.runOnIdle { maxState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            assertTrue(readyFile.isFile)
            compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
            compose.waitForIdle()
            assertEquals(1, downloads.get())
            assertTrue(readyFile.isFile)
        } finally {
            compose.runOnIdle { store.clear() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun connectorIconAndWorkspaceLogoDisableNetworkWhileStartedAndFetchOnResume() {
        val png = tinyPngBytes()
        val paths = CopyOnWriteArrayList<String>()
        FixtureHttpsServer().use { transport ->
            transport.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        paths += request.path.orEmpty()
                        return MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(png))
                    }
                }
            transport.server.start()
            var iconUrl by mutableStateOf(transport.server.url("/icon.png"))
            var logoUrl by mutableStateOf(transport.server.url("/logo.png").toString())
            var maxState by mutableStateOf(Lifecycle.State.STARTED)
            compose.setContent {
                MaterialTheme {
                    ScopedEntryLifecycleOwner(maxState) {
                        Column {
                            ConnectorMark(ConnectorBrandIcon(iconUrl, false, 1f), 24.dp)
                            WorkspaceLogo("ws-started", "Alpha", logoUrl, 32.dp)
                        }
                    }
                }
            }

            compose.waitForIdle()
            compose.runOnIdle { assertEquals(0, paths.size) }
            compose.onNodeWithText("A", useUnmergedTree = true).assertDoesNotExist()

            compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
            awaitCondition { "/icon.png" in paths && "/logo.png" in paths }

            compose.runOnIdle { maxState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(1, paths.count { it == "/icon.png" })
                assertEquals(1, paths.count { it == "/logo.png" })
                maxState = Lifecycle.State.STARTED
                iconUrl = transport.server.url("/icon-next.png")
                logoUrl = transport.server.url("/logo-next.png").toString()
            }
            compose.waitForIdle()
            compose.runOnIdle {
                assertFalse("/icon-next.png" in paths)
                assertFalse("/logo-next.png" in paths)
                maxState = Lifecycle.State.RESUMED
            }
            awaitCondition { "/icon-next.png" in paths && "/logo-next.png" in paths }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workspaceLogoKeepsFailureFallbackAcrossPause() {
        val paths = CopyOnWriteArrayList<String>()
        FixtureHttpsServer().use { transport ->
            transport.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        paths += request.path.orEmpty()
                        return MockResponse().setResponseCode(500)
                    }
                }
            transport.server.start()
            val logoUrl = transport.server.url("/broken-logo.png").toString()
            var maxState by mutableStateOf(Lifecycle.State.STARTED)
            compose.setContent {
                MaterialTheme {
                    ScopedEntryLifecycleOwner(maxState) {
                        WorkspaceLogo("ws-failed", "Alpha", logoUrl, 32.dp)
                    }
                }
            }

            compose.waitForIdle()
            compose.runOnIdle { assertEquals(0, paths.size) }
            compose.onNodeWithText("A", useUnmergedTree = true).assertDoesNotExist()

            compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
            awaitCondition { "/broken-logo.png" in paths }
            compose.waitUntil(5_000) {
                compose
                    .onAllNodes(hasText("A"), useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("A", useUnmergedTree = true).assertIsDisplayed()

            compose.runOnIdle { maxState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            compose.onNodeWithText("A", useUnmergedTree = true).assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, paths.count { it == "/broken-logo.png" }) }
        }
    }

    @Test
    fun workspaceChooserDefersRefreshWhileStartedAndRunsOnceOnResume() {
        val workspaces = listOf(WorkspaceMembership("org-a", "Workspace A", "org:member"))
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        var opens = 0
        compose.setContent {
            MaterialTheme {
                ScopedEntryLifecycleOwner(maxState) {
                    WorkspaceChooser(
                        currentId = "org-a",
                        memberships = workspaces,
                        workspaceSwitch = null,
                        canSwitch = true,
                        chooseWorkspace = {},
                        dismiss = {},
                        onOpen = { opens++ },
                    )
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(0, opens)
            maxState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(1, opens)
            maxState = Lifecycle.State.STARTED
        }
        compose.waitForIdle()
        compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1, opens) }
    }

    @Test
    fun presentationViewerPageDefersWebViewMountWhileStartedAndRetainsAcrossPause() {
        val item = ArtifactItem("slides-started", "Quarterly deck", ArtifactKind.Presentation, null)
        val siteUrl = "https://slides.okou.app/started-deck".toHttpUrl()
        val preview =
            ArtifactPreviewState(
                item.id,
                item,
                content = ArtifactContent.HostedPresentation(siteUrl, remainingRetries = 2),
            )
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        compose.setContent {
            MaterialTheme {
                ScopedEntryLifecycleOwner(maxState) {
                    PresentationViewerPage(
                        preview = preview,
                        description = item.title,
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        fun mountedWebView(): WebView? = compose.runOnIdle {
            compose.activity.window.decorView.allViews.filterIsInstance<WebView>().singleOrNull()
        }

        compose.waitForIdle()
        assertNull(mountedWebView())

        compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
        compose.waitUntil(5_000) { mountedWebView() != null }
        val mounted = checkNotNull(mountedWebView())

        compose.runOnIdle { maxState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        assertSame(mounted, mountedWebView())
    }

    @Test
    fun directConnectorDetailDefersModelClaimWhileStartedAndKeepsOpenAcrossPause() {
        ConnectorApiFixture().use { fixture ->
            val model = compose.runOnUiThread {
                ConnectorModel(fixture.service, { true }) { throw it }.apply { pause() }
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            var maxState by mutableStateOf(Lifecycle.State.STARTED)
            try {
                compose.setContent {
                    MaterialTheme {
                        ScopedEntryLifecycleOwner(maxState) {
                            DirectConnectorDetailScreen(
                                model = model,
                                slug = "github",
                                ownsVisibility = true,
                                close = {},
                            )
                        }
                    }
                }

                compose.waitForIdle()
                compose.runOnIdle {
                    assertFalse(model.isForeground)
                    assertNull(model.uiState.value.slug)
                    assertEquals(0, fixture.overviewRequests.get())
                    maxState = Lifecycle.State.RESUMED
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.isForeground &&
                            model.uiState.value.slug == "github" &&
                            fixture.overviewRequests.get() >= 1
                    }
                }
                val afterOpen = fixture.overviewRequests.get()

                compose.runOnIdle { maxState = Lifecycle.State.STARTED }
                compose.waitForIdle()
                compose.runOnIdle {
                    assertFalse(model.isForeground)
                    assertEquals("github", model.uiState.value.slug)
                    maxState = Lifecycle.State.RESUMED
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.isForeground && fixture.overviewRequests.get() > afterOpen
                    }
                }
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    compose.runOnUiThread { model.viewModelScope.cancel() }
                    compose.waitUntil("connector model cancellation to complete", 5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }

    @Test
    fun personalInstructionsDefersOpenWhileStartedAndRetainsPanelAcrossPause() {
        InstructionsApiFixture().use { fixture ->
            val store = PersonalInstructionsDraftStore(compose.activity, temporary.newFolder())
            val model = compose.runOnUiThread {
                PersonalInstructionsModel(
                    fixture.service,
                    store,
                    fixture.identity,
                    { true },
                    { throw it },
                )
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            var maxState by mutableStateOf(Lifecycle.State.STARTED)
            try {
                compose.setContent {
                    MaterialTheme {
                        ScopedEntryLifecycleOwner(maxState) {
                            PersonalInstructionsSettings(model = model, dismiss = {})
                        }
                    }
                }

                compose.waitForIdle()
                compose.runOnIdle {
                    assertEquals(0, fixture.requests.size)
                    maxState = Lifecycle.State.RESUMED
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.uiState.value.phase == InstructionsPhase.Ready &&
                            fixture.requests.size == 1
                    }
                }

                compose.runOnIdle { maxState = Lifecycle.State.STARTED }
                compose.waitForIdle()
                compose.runOnIdle {
                    assertEquals(1, fixture.requests.size)
                    maxState = Lifecycle.State.RESUMED
                }
                awaitCondition { fixture.requests.size >= 2 }
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    compose.runOnUiThread { model.viewModelScope.cancel() }
                    compose.waitUntil("instructions model cancellation to complete", 5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }

    @Test
    fun confirmationDialogAndWorkspaceMenuDeferWhileStartedAndStopBackWhenPaused() {
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        var showMenu by mutableStateOf(true)
        var showDialog by mutableStateOf(true)
        var dialogMountCount = 0
        fun popupWindows() =
            WindowInspector.getGlobalWindowViews().filter {
                (it.layoutParams as? WindowManager.LayoutParams)?.type ==
                    WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
            }
        compose.setContent {
            OkouTheme {
                ScopedEntryLifecycleOwner(maxState) {
                    WorkspaceMenu(
                        expanded = showMenu,
                        items = listOf(WorkspaceMenuItem("Reset action") {}),
                        close = {},
                    )
                    if (showDialog) {
                        OkouConfirmationDialog(
                            title = "Delete item?",
                            confirm = "Delete",
                            onDismiss = {},
                            onConfirm = {},
                        ) {
                            DisposableEffect(Unit) {
                                dialogMountCount++
                                onDispose {}
                            }
                            Text("Confirm body")
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.onNodeWithText("Reset action").assertDoesNotExist()
        compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
        compose.onNodeWithText("Delete item?").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(popupWindows().isEmpty())
            assertEquals(0, dialogMountCount)
            maxState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        compose.onNodeWithText("Reset action").assertIsDisplayed()
        compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
        compose.onNodeWithText("Delete item?").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, popupWindows().size)
            assertEquals(1, dialogMountCount)
            showDialog = false
        }
        compose.waitForIdle()
        compose.runOnIdle { maxState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        compose.onNodeWithText("Reset action").assertDoesNotExist()
        compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(popupWindows().isEmpty())
            showMenu = false
            showDialog = true
            maxState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        compose.onNodeWithText("Delete item?").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(2, dialogMountCount)
            maxState = Lifecycle.State.STARTED
        }
        compose.waitForIdle()
        compose.onNodeWithText("Delete item?").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, dialogMountCount) }
    }

    @Test
    fun settingsPagesDeferOwnershipWhileStartedAndClaimOnResume() {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val toolsReads = AtomicInteger()
            val toolsService =
                object : BuiltInToolsService {
                    override suspend fun catalog(): List<DataToolFamily> {
                        toolsReads.incrementAndGet()
                        return emptyList()
                    }

                    override suspend fun disabledTools(): Set<String> {
                        toolsReads.incrementAndGet()
                        return emptySet()
                    }

                    override suspend fun setEnabled(id: String, enabled: Boolean): Boolean = enabled

                    override suspend fun imageModel(): String? {
                        toolsReads.incrementAndGet()
                        return null
                    }

                    override suspend fun selectImageModel(id: String): String? = id

                    override suspend fun paidImageModelsAvailable(): Boolean {
                        toolsReads.incrementAndGet()
                        return true
                    }
                }
            val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
            val identity =
                WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
            val builtInTools =
                BuiltInToolsSettings(
                    scope = scope,
                    service = toolsService,
                    identity = identity,
                    cache = null,
                    authorized = { true },
                    onSessionFailure = { throw it },
                    notice = {},
                )
            val featureSwitches =
                FeatureSwitchSettings(
                    scope = scope,
                    service = api.service,
                    authorized = { true },
                    onSessionFailure = { throw it },
                    notice = {},
                    onEffective = {},
                )
            val modelUsage =
                ModelUsageSettings(
                    scope = scope,
                    service = api.service,
                    authorized = { true },
                    onSessionFailure = { throw it },
                    onSwitchDisabled = {},
                )
            val toolsSnackbar = SnackbarHostState()
            var maxState by mutableStateOf(Lifecycle.State.STARTED)
            try {
                compose.setContent {
                    OkouTheme {
                        ScopedEntryLifecycleOwner(maxState) {
                            Box(Modifier.size(400.dp, 800.dp)) {
                                Column {
                                    BuiltInToolsPage(
                                        workspace = "My Space",
                                        model = builtInTools,
                                        snackbar = toolsSnackbar,
                                        onFeedbackInOverlay = {},
                                    )
                                    FeatureSwitchPage(
                                        model = featureSwitches,
                                        actionsEnabled = true,
                                        viewportHeight = 200.dp,
                                    )
                                    ModelUsagePage(
                                        workspaceName = "My Space",
                                        model = modelUsage,
                                        timezone = "Asia/Tokyo",
                                    )
                                }
                            }
                        }
                    }
                }

                compose.waitForIdle()
                compose.runOnIdle {
                    assertEquals(0, toolsReads.get())
                    assertEquals(0, fixture.labReads.get())
                    assertTrue(fixture.modelUsageReads.isEmpty())
                    assertNull(modelUsage.state.value.timezone)
                    maxState = Lifecycle.State.RESUMED
                }
                awaitCondition {
                    builtInTools.state.value.catalog.value != null &&
                        builtInTools.state.value.disabled != null &&
                        builtInTools.state.value.paidImageModelsAvailable != null &&
                        featureSwitches.state.value.catalog.value != null &&
                        modelUsage.state.value.data.value != null &&
                        modelUsage.state.value.timezone == "Asia/Tokyo"
                }
                val afterFirstTools = toolsReads.get()
                val afterFirstFeature = fixture.labReads.get()
                val afterFirstUsage = fixture.modelUsageReads.size

                compose.runOnIdle { maxState = Lifecycle.State.STARTED }
                compose.waitForIdle()
                compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
                awaitCondition {
                    toolsReads.get() > afterFirstTools &&
                        fixture.labReads.get() > afterFirstFeature &&
                        fixture.modelUsageReads.size > afterFirstUsage
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun customConnectorAuthorizationSheetDefersBrowserLaunchWhileStarted() {
        FixtureHttpsServer().use { transport ->
            transport.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (
                            request.requestUrl?.encodedPath ==
                                "/api/custom-connectors/custom-1/oauth2/start" &&
                                request.method == "POST"
                        ) {
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-1"}""",
                                )
                        } else {
                            MockResponse().setResponseCode(404)
                        }
                }
            transport.server.start()
            val api = ApiClient(transport.server.url("/"), { "connector-test" }, version = "0.1.0")
            val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
            val authorization =
                CustomConnectorAuthorization(
                    ConnectorService(api),
                    scope,
                    onSessionFailure = { throw it },
                )
            val connector =
                CustomConnectorDefinition(
                    id = "custom-1",
                    slug = "_crm",
                    displayName = "CRM",
                    iconDataUrl = null,
                    authMode = CustomConnectorAuthMode.OAUTH,
                    fields = emptyList(),
                    integrationManaged = false,
                    managedStatus = null,
                )
            var maxState by mutableStateOf(Lifecycle.State.STARTED)
            try {
                compose.setContent {
                    OkouTheme {
                        ScopedEntryLifecycleOwner(maxState) {
                            val current by authorization.state.collectAsStateWithLifecycle()
                            current?.let { state ->
                                CustomConnectorAuthorizationSheet(
                                    authorization = authorization,
                                    state = state,
                                    cancel = {},
                                )
                            }
                        }
                    }
                }
                compose.runOnIdle {
                    authorization.open(connector, account = null, connectionId = null)
                    authorization.startOAuth()
                }
                awaitCondition {
                    authorization.state.value?.step is CustomConnectorAuthorizationStep.Browser
                }

                compose.waitForIdle()
                compose.runOnIdle {
                    assertEquals(false, authorization.state.value?.browserOpened)
                    assertNull(authorization.state.value?.problem)
                    assertNull(shadowOf(compose.activity).peekNextStartedActivity())
                    maxState = Lifecycle.State.RESUMED
                }
                awaitCondition {
                    val state = authorization.state.value
                    state != null &&
                        (state.browserOpened ||
                            state.problem == ConnectorProblem.BrowserUnavailable)
                }
            } finally {
                compose.runOnUiThread { authorization.clear() }
                scope.cancel()
            }
        }
    }

    @Test
    fun paneFeedbackAndCommittedSearchInputDeferWhileStarted() {
        val announcements = PaneReadAnnouncements().apply { dismiss(42L) }
        val snackbar = SnackbarHostState()
        val input = TextFieldState("alpha")
        val committed = mutableListOf<String>()
        var resultReceipt by mutableStateOf<FeedbackReceipt<String>?>(FeedbackReceipt("Copied"))
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        compose.setContent {
            OkouTheme {
                ScopedEntryLifecycleOwner(maxState) {
                    val readSnackbar =
                        rememberPaneReadFeedback(
                            announcements = announcements,
                            notices = emptyList(),
                        )
                    WorkspaceFeedbackHost(readSnackbar, Modifier, manageTimeout = false)
                    PaneFeedback(
                        errors = emptyList(),
                        result = {
                            resultReceipt?.let { receipt ->
                                PaneFeedbackResult(snackbar, receipt, receipt.value) {
                                    resultReceipt = null
                                }
                            }
                        },
                    )
                    WorkspaceFeedbackHost(snackbar, Modifier)
                    ObserveCommittedSearchInput(input) { committed += it }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(announcements.contains(42L))
            assertTrue(committed.isEmpty())
            assertNotNull(resultReceipt)
        }
        compose.onNodeWithText("Copied").assertDoesNotExist()

        compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        compose.runOnIdle {
            assertFalse(announcements.contains(42L))
            assertEquals(listOf("alpha"), committed)
        }
        compose.onNodeWithText("Copied").assertIsDisplayed()

        compose.runOnIdle { maxState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(6_000)
        compose.onNodeWithText("Copied").assertIsDisplayed()

        compose.runOnIdle { maxState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(5_500)
        compose.onNodeWithText("Copied").assertDoesNotExist()
        compose.runOnIdle { assertNull(resultReceipt) }
    }

    @Test
    fun pushDiagnosticsAndReturnFocusDeferWhileStarted() {
        val app = compose.activity.application as OkouApplication
        val checking =
            compose.activity.getString(SettingsR.string.settings_push_diagnostics_checking)
        val returnFocus = DirectoryReturnFocus()
        returnFocus.returningFrom("row-1", InputMode.Keyboard)
        val renameTarget = WorkspaceRenameTarget.Chat("chat-1", fromConversation = false)
        val renameFocus = FocusRequester()
        var renameFinished: WorkspaceRenameTarget? = null
        val focusedChoice = mutableStateOf<String?>(null)
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        compose.setContent {
            OkouTheme {
                ScopedEntryLifecycleOwner(maxState) {
                    Column(
                        Modifier.observeReturnFocus(returnFocus)
                            .focusRequester(renameFocus)
                            .focusable(),
                    ) {
                        RestoreRenameOriginFocus(renameTarget, renameFocus) { renameFinished = it }
                        SettingsChoiceFocus(
                            focusedChoice,
                            initialKey = "choice-1",
                            isAvailable = { it == "choice-1" },
                            inputMode = keyboard,
                        ) { modifierFor ->
                            Box(modifierFor("choice-1").size(16.dp).focusable())
                        }
                        PushDiagnosticsSettings(app.pushDiagnostics, foregroundRevision = 0)
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(3, compose.onAllNodesWithText(checking).fetchSemanticsNodes().size)
            assertEquals("row-1", returnFocus.pending?.rowKey)
            assertNull(renameFinished)
            assertNull(focusedChoice.value)
            maxState = Lifecycle.State.RESUMED
        }
        awaitCondition { compose.onAllNodesWithText(checking).fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle {
            assertNull(returnFocus.pending)
            assertEquals(renameTarget, renameFinished)
            assertEquals("choice-1", focusedChoice.value)
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                shadowOf(Looper.getMainLooper()).idle()
                condition()
            }
        }
    }

    private fun testMailDraft(
        bodyHtml: String? = null,
        inlineImages: List<MailDraftImage>? = null,
    ) =
        MailDraft(
            from = "sender@okou.ai",
            to = listOf("reader@okou.ai"),
            cc = emptyList(),
            bcc = emptyList(),
            subject = "Release update",
            body = "Hello",
            bodyHtml = bodyHtml,
            inlineImages = inlineImages,
            status = MailDraftStatus.DRAFT,
            detailAvailable = true,
            attachments = emptyList(),
            gmailMessageId = "msg-1",
            provider = MailDraftProvider.GMAIL,
        )

    private fun testMailCards(
        store: ViewModelStore,
        onGet: suspend (String) -> MailDraft = { testMailDraft() },
        onPart: suspend (String, String) -> ByteArray = { _, _ -> tinyPngBytes() },
        onDownloadPart: suspend (String, String, File) -> Unit = { _, _, file ->
            file.writeText("ok")
        },
    ): ConversationActionCards {
        val service =
            object : MailDraftService {
                override suspend fun get(id: String): MailDraft = onGet(id)

                override suspend fun getBatch(id: String): MailDraftBatch = error("Unused in test")

                override suspend fun send(id: String): MailDraft = error("Unused in test")

                override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse =
                    error("Unused in test")

                override suspend fun delete(id: String) = Unit

                override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray =
                    onPart(id, partId)

                override suspend fun downloadPart(
                    id: String,
                    partId: String,
                    file: File,
                    maxBytes: Long,
                ) = onDownloadPart(id, partId, file)
            }
        val switches = WorkspaceFeatureSwitches({ emptySet() }).also { store.put("switches", it) }
        return ConversationActionCards.forTesting { scope ->
                ConversationActionCardStores(
                    mailDrafts = MailDraftModel(service, switches, { throw it }, scope),
                )
            }
            .also { store.put("cards", it) }
    }

    private fun tinyPngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }
}
