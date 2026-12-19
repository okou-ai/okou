package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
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
import ai.okou.android.chat.AppMailAttachmentHost
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatReadPhase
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
import ai.okou.android.chat.MailDraftBatch
import ai.okou.android.chat.MailDraftBatchSendResponse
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
import ai.okou.android.connectors.CustomConnectorAuthMode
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
import androidx.compose.runtime.Composable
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
import androidx.lifecycle.ViewModel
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
        var mounted = false
        var mountCount = 0
        var backCalls = 0
        var dismissCalls = 0
        val input = DirectNavigationEventInput()
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        fun assertBackIgnored() {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backCompleted()
            assertEquals(0, backCalls)
            assertEquals(0, dismissCalls)
        }
        val lifecycle = mountScoped {
            SettingsModal({ dismissCalls++ }, fullScreen = true, onBack = { backCalls++ }) {
                DisposableEffect(Unit) {
                    mountCount++
                    mounted = true
                    onDispose { mounted = false }
                }
                Text("Modal body")
            }
        }
        lifecycle.onIdleThenResume {
            assertFalse(mounted)
            assertEquals(0, mountCount)
            assertBackIgnored()
        }
        lifecycle.onIdle {
            assertTrue(mounted)
            assertEquals(1, mountCount)
        }
        compose.onNodeWithText("Modal body").assertIsDisplayed()
        lifecycle.pauseAndWait()
        compose.runOnIdle {
            assertTrue(mounted)
            assertEquals(1, mountCount)
            assertBackIgnored()
        }
    }

    @Test
    fun loadNextArtifactPageDefersWhileStartedAndLoadsOnResume() {
        val page = ArtifactPage(emptyList(), "next")
        var requests by mutableIntStateOf(0)
        val lifecycle =
            mountScoped(ScopedTheme.None) {
                val position = rememberLazyListState()
                LoadNextArtifactPage(position, page) { requests++ }
                LazyColumn(Modifier.height(60.dp), state = position) {
                    item(key = "empty") { Text("Empty", Modifier.height(60.dp)) }
                }
            }
        lifecycle.onIdleThenResume { assertEquals(0, requests) }
        awaitCondition { requests == 1 }
    }

    @Test
    fun artifactVisibilityAndChatArtifactSequenceDeferWhileStartedAndResumeOnEntry() {
        ChatListApiFixture().use { api ->
            val artifactFixture = ArtifactApiFixture(api).apply { install() }
            val entry =
                ArtifactPreviewEntry("/artifacts/artifacts2.md", artifactFixture.summary.title)
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, listOf(entry), 0)
            withViewModel(
                "artifact model",
                { ArtifactCatalogModel(api.service.artifacts, sessionFailure = {}) },
            ) { model ->
                val lifecycle = mountScoped {
                    ArtifactVisibilityLifecycle(model)
                    ChatArtifactSequence(model, visit, wide = false, onBack = {})
                }
                lifecycle.onIdleThenResume {
                    assertFalse(model.active)
                    assertEquals(0, artifactFixture.requestedReferences.size)
                }
                awaitCondition { model.active && artifactFixture.requestedReferences.isNotEmpty() }
                lifecycle.pauseAndWait()
                compose.runOnIdle { assertFalse(model.active) }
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
                    pager,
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
        fun assertActivePage(active: Int) = compose.runOnIdle {
            val passive = 1 - active
            assertEquals(Lifecycle.State.RESUMED, lifecycles[active])
            assertEquals(true, interactives[active])
            assertEquals(Lifecycle.State.STARTED, lifecycles[passive])
            assertEquals(false, interactives[passive])
        }
        compose.waitForIdle()
        assertActivePage(0)
        compose.runOnIdle { runBlocking { pager.scrollToPage(1) } }
        compose.waitForIdle()
        assertActivePage(1)
    }

    @Test
    fun conversationInlineImageDefersNetworkFetchWhileStarted() = withApiScope { api, scope ->
        val inlineFixture = InlineImageFixture(api).apply { install() }
        val images = InlineArtifactImages(api.service.artifacts, scope) { throw it }
        val request =
            InlineImageRequest(CHAT_PERSONAL, "/artifacts/${inlineFixture.readyReference}", 240)
        val lifecycle = mountScoped(ScopedTheme.None) { images.visibleImageState(request) }
        lifecycle.onIdleThenResume {
            assertEquals(0, inlineFixture.references.size)
            assertEquals(0, inlineFixture.thumbnails.size)
        }
        awaitCondition { inlineFixture.references.isNotEmpty() }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationCodeCardDefersMermaidRenderingWhileStarted() {
        val renderer = ConversationMermaidRenderer(compose.activity)
        val source = ConversationCodeSource("mermaid", "graph TD\nA --> B", closed = true)
        val resizes = AtomicInteger()
        val actions =
            ConversationCodeActions({ _, _ -> }, null, {}, {}, renderer) {
                resizes.incrementAndGet()
            }
        val lifecycle = mountScoped {
            ConversationCodeCard(source, ConversationCodeBody(actions, "msg-1", 0, {}), path = "0")
        }
        lifecycle.onIdleThenResume { assertEquals(0, resizes.get()) }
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
                override suspend fun sendControl(request: SendRequest) =
                    AcceptedInput(CHAT_PERSONAL, CHAT_DATE)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyArchive(url: String) = emptyList<HistoryEvent>()

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    historyRowReads.incrementAndGet()
                    val rows = if (cursor.seqId < 1L) listOf(runningPrompt) else emptyList()
                    return HistoryPage(rows, HistoryCursor(runningPrompt.id, 1L), false)
                }

                override suspend fun threadDetail(threadId: String) =
                    ThreadDetail(null).also { detailReads.incrementAndGet() }

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)
            }
        val identity = testIdentity()
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFolder(), Dispatchers.IO)
        val lease = storage.open(identity) { true }
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val store = ViewModelStore()
        var mounted by mutableStateOf(false)
        try {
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
            val controls = compose.runOnUiThread {
                RunControlsModel(
                        service,
                        RunControlOwners(),
                        identity,
                        history,
                        { true },
                        { throw AssertionError(it) },
                        Dispatchers.IO,
                    )
                    .also { store.put("controls", it) }
            }
            val lifecycle = ScopedLifecycle()
            compose.setContent {
                if (mounted) {
                    ScopedEntryLifecycleOwner(lifecycle.maxState) {
                        ConversationRunControlVerification(controls, history, CHAT_PERSONAL)
                    }
                }
            }
            fun historyReady() =
                history.uiState.value.let {
                    it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
                }
            compose.runOnUiThread { history.open(thread) }
            awaitCondition(::historyReady)
            val rowsBeforeStop = historyRowReads.get()
            val detailsBeforeStop = detailReads.get()
            compose.runOnUiThread { controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN)) }
            awaitCondition {
                controls.uiState.value.phases.values.any { it == RunControlPhase.Accepted } &&
                    historyRowReads.get() > rowsBeforeStop &&
                    detailReads.get() > detailsBeforeStop &&
                    historyReady()
            }
            val rowsBeforeMount = historyRowReads.get()
            compose.runOnIdle { mounted = true }
            lifecycle.onIdleThenResume {
                assertEquals(rowsBeforeMount, historyRowReads.get())
                assertEquals(
                    listOf(RunControlPhase.Accepted),
                    controls.uiState.value.phases.values.toList(),
                )
            }
            awaitCondition { historyRowReads.get() > rowsBeforeMount }
        } finally {
            try {
                try {
                    compose.runOnIdle {
                        mounted = false
                        store.clear()
                    }
                } finally {
                    scope.cancel()
                }
            } finally {
                lease.close()
            }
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
        withMailCards(
            onGet = { draft.also { draftReads.incrementAndGet() } },
            onPart = { _, _ -> png.also { partReads.incrementAndGet() } },
        ) { cards, model ->
            val lifecycle = mountScoped {
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    Column {
                        MailReviewCard(
                            review = MailReviewLink.Single(draftId),
                            model = model,
                            canOpen = false,
                            onOpen = {},
                            focusKey = "mail-card",
                            restoreFocusKey = null,
                            onFocusRestored = {},
                            unavailable = {},
                        )
                        MailDraftBody(model, draftId, draft) {}
                    }
                }
            }
            lifecycle.onIdleThenResume {
                assertEquals(0, draftReads.get())
                assertEquals(0, partReads.get())
            }
            awaitCondition { draftReads.get() == 1 && partReads.get() == 1 }
            compose.waitUntilAtLeastOneExists(hasContentDescription("Inline chart"), 5_000)
            val chart = compose.onNodeWithContentDescription("Inline chart").assertIsDisplayed()
            lifecycle.pauseAndWait()
            chart.assertIsDisplayed()
            assertEquals(1, partReads.get())
            lifecycle.resumeAndWait()
            chart.assertIsDisplayed()
            assertEquals(1, partReads.get())
        }
    }

    @Test
    fun mailPartPreviewDefersDownloadWhileStartedAndRetainsFileAcrossPause() {
        val draftId = "10000000-0000-4000-8000-000000000011"
        val attachment = MailDraftAttachment("notes.txt", "text/plain", 12L, partId = "att-1")
        val downloads = AtomicInteger()
        var downloadedFile: File? = null
        withMailCards(
            onDownloadPart = { _, _, file ->
                downloads.incrementAndGet()
                file.writeText("Release note")
                downloadedFile = file
            },
        ) { _, model ->
            val lifecycle = mountScoped {
                MailPartPreview(model, draftId, attachment, AppMailAttachmentHost, close = {})
            }
            lifecycle.onIdleThenResume {
                assertEquals(0, downloads.get())
                assertNull(downloadedFile)
            }
            awaitCondition { downloads.get() == 1 }
            val readyFile = checkNotNull(downloadedFile)
            assertTrue(readyFile.isFile)
            lifecycle.pauseAndWait()
            assertTrue(readyFile.isFile)
            lifecycle.resumeAndWait()
            assertEquals(1, downloads.get())
            assertTrue(readyFile.isFile)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun connectorIconAndWorkspaceLogoDisableNetworkWhileStartedAndFetchOnResume() {
        val png = tinyPngBytes()
        withHttpsServer({
            MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png))
        }) { transport, paths ->
            var iconUrl by mutableStateOf(transport.server.url("/icon.png"))
            var logoUrl by mutableStateOf(transport.server.url("/logo.png").toString())
            val lifecycle = mountScoped {
                Column {
                    ConnectorMark(ConnectorBrandIcon(iconUrl, false, 1f), 24.dp)
                    WorkspaceLogo("ws-started", "Alpha", logoUrl, 32.dp)
                }
            }
            lifecycle.onIdle { assertEquals(0, paths.size) }
            compose.onNodeWithText("A", useUnmergedTree = true).assertDoesNotExist()
            lifecycle.resume()
            awaitCondition { "/icon.png" in paths && "/logo.png" in paths }
            lifecycle.pauseAndWait()
            lifecycle.resumeAndWait()
            compose.runOnIdle {
                assertEquals(1, paths.count { it == "/icon.png" })
                assertEquals(1, paths.count { it == "/logo.png" })
                lifecycle.maxState = Lifecycle.State.STARTED
                iconUrl = transport.server.url("/icon-next.png")
                logoUrl = transport.server.url("/logo-next.png").toString()
            }
            lifecycle.onIdleThenResume {
                assertFalse("/icon-next.png" in paths)
                assertFalse("/logo-next.png" in paths)
            }
            awaitCondition { "/icon-next.png" in paths && "/logo-next.png" in paths }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workspaceLogoKeepsFailureFallbackAcrossPause() {
        withHttpsServer({ MockResponse().setResponseCode(500) }) { transport, paths ->
            val logoUrl = transport.server.url("/broken-logo.png").toString()
            val lifecycle = mountScoped { WorkspaceLogo("ws-failed", "Alpha", logoUrl, 32.dp) }
            val fallback = compose.onNodeWithText("A", useUnmergedTree = true)
            lifecycle.onIdle { assertEquals(0, paths.size) }
            fallback.assertDoesNotExist()
            lifecycle.resume()
            awaitCondition { "/broken-logo.png" in paths }
            compose.waitUntil(5_000) {
                compose
                    .onAllNodes(hasText("A"), useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            fallback.assertIsDisplayed()
            lifecycle.pauseAndWait()
            fallback.assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, paths.count { it == "/broken-logo.png" }) }
        }
    }

    @Test
    fun workspaceChooserDefersRefreshWhileStartedAndRunsOnceOnResume() {
        val workspaces = listOf(WorkspaceMembership("org-a", "Workspace A", "org:member"))
        var opens = 0
        val lifecycle = mountScoped {
            WorkspaceChooser(
                "org-a",
                workspaces,
                null,
                canSwitch = true,
                {},
                {},
                onOpen = { opens++ },
            )
        }
        lifecycle.onIdleThenResume { assertEquals(0, opens) }
        lifecycle.onIdle {
            assertEquals(1, opens)
            lifecycle.maxState = Lifecycle.State.STARTED
        }
        compose.waitForIdle()
        lifecycle.resumeAndWait()
        compose.runOnIdle { assertEquals(1, opens) }
    }

    @Test
    fun presentationViewerPageDefersWebViewMountWhileStartedAndRetainsAcrossPause() {
        val item = ArtifactItem("slides-started", "Quarterly deck", ArtifactKind.Presentation, null)
        val preview =
            ArtifactPreviewState(
                item.id,
                item,
                content =
                    ArtifactContent.HostedPresentation(
                        "https://slides.okou.app/started-deck".toHttpUrl(),
                        2,
                    ),
            )
        val lifecycle = mountScoped {
            PresentationViewerPage(preview, item.title, Modifier.fillMaxSize(), active = true)
        }
        fun mountedWebView(): WebView? = compose.runOnIdle {
            compose.activity.window.decorView.allViews.filterIsInstance<WebView>().singleOrNull()
        }
        compose.waitForIdle()
        assertNull(mountedWebView())
        lifecycle.resume()
        compose.waitUntil(5_000) { mountedWebView() != null }
        val mounted = checkNotNull(mountedWebView())
        lifecycle.pauseAndWait()
        assertSame(mounted, mountedWebView())
    }

    @Test
    fun directConnectorDetailDefersModelClaimWhileStartedAndKeepsOpenAcrossPause() {
        ConnectorApiFixture().use { fixture ->
            withViewModel(
                "connector model",
                { ConnectorModel(fixture.service, { true }) { throw it }.apply { pause() } },
            ) { model ->
                val lifecycle = mountScoped {
                    DirectConnectorDetailScreen(
                        model,
                        slug = "github",
                        ownsVisibility = true,
                        close = {},
                    )
                }
                lifecycle.onIdleThenResume {
                    assertFalse(model.isForeground)
                    assertNull(model.uiState.value.slug)
                    assertEquals(0, fixture.overviewRequests.get())
                }
                awaitCondition {
                    model.isForeground &&
                        model.uiState.value.slug == "github" &&
                        fixture.overviewRequests.get() >= 1
                }
                val afterOpen = fixture.overviewRequests.get()
                lifecycle.pauseAndWait()
                lifecycle.onIdleThenResume {
                    assertFalse(model.isForeground)
                    assertEquals("github", model.uiState.value.slug)
                }
                awaitCondition { model.isForeground && fixture.overviewRequests.get() > afterOpen }
            }
        }
    }

    @Test
    fun personalInstructionsDefersOpenWhileStartedAndRetainsPanelAcrossPause() {
        InstructionsApiFixture().use { fixture ->
            val store = PersonalInstructionsDraftStore(compose.activity, temporary.newFolder())
            withViewModel(
                "instructions model",
                {
                    PersonalInstructionsModel(
                        fixture.service,
                        store,
                        fixture.identity,
                        { true },
                        { throw it },
                    )
                },
            ) { model ->
                val lifecycle = mountScoped { PersonalInstructionsSettings(model, dismiss = {}) }
                lifecycle.onIdleThenResume { assertEquals(0, fixture.requests.size) }
                awaitCondition {
                    model.uiState.value.phase == InstructionsPhase.Ready &&
                        fixture.requests.size == 1
                }
                lifecycle.pauseAndWait()
                lifecycle.onIdleThenResume { assertEquals(1, fixture.requests.size) }
                awaitCondition { fixture.requests.size >= 2 }
            }
        }
    }

    @Test
    fun confirmationDialogAndWorkspaceMenuDeferWhileStartedAndStopBackWhenPaused() {
        var showMenu by mutableStateOf(true)
        var showDialog by mutableStateOf(true)
        var dialogMountCount = 0
        fun popupWindows() =
            WindowInspector.getGlobalWindowViews().filter {
                (it.layoutParams as? WindowManager.LayoutParams)?.type ==
                    WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
            }
        val lifecycle =
            mountScoped(ScopedTheme.Okou) {
                WorkspaceMenu(showMenu, listOf(WorkspaceMenuItem("Reset action") {}), close = {})
                if (showDialog) {
                    OkouConfirmationDialog(
                        "Delete item?",
                        "Delete",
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
        val action = compose.onNodeWithText("Reset action")
        val popup = compose.onNodeWithTag("workspace_popup")
        val dialog = compose.onNodeWithText("Delete item?")
        compose.waitForIdle()
        listOf(action, popup, dialog).forEach { it.assertDoesNotExist() }
        lifecycle.onIdleThenResume {
            assertTrue(popupWindows().isEmpty())
            assertEquals(0, dialogMountCount)
        }
        compose.waitForIdle()
        listOf(action, popup, dialog).forEach { it.assertIsDisplayed() }
        compose.runOnIdle {
            assertEquals(1, popupWindows().size)
            assertEquals(1, dialogMountCount)
            showDialog = false
        }
        compose.waitForIdle()
        lifecycle.pauseAndWait()
        action.assertDoesNotExist()
        popup.assertDoesNotExist()
        lifecycle.onIdleThenResume {
            assertTrue(popupWindows().isEmpty())
            showMenu = false
            showDialog = true
        }
        compose.waitForIdle()
        dialog.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(2, dialogMountCount)
            lifecycle.maxState = Lifecycle.State.STARTED
        }
        compose.waitForIdle()
        dialog.assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, dialogMountCount) }
    }

    @Test
    fun settingsPagesDeferOwnershipWhileStartedAndClaimOnResume() = withApiScope { api, scope ->
        val fixture = SettingsApiFixture(api)
        val toolsReads = AtomicInteger()
        val toolsService =
            object : BuiltInToolsService {
                override suspend fun catalog() =
                    emptyList<DataToolFamily>().also { toolsReads.incrementAndGet() }

                override suspend fun disabledTools() =
                    emptySet<String>().also { toolsReads.incrementAndGet() }

                override suspend fun setEnabled(id: String, enabled: Boolean) = enabled

                override suspend fun imageModel(): String? =
                    null.also { toolsReads.incrementAndGet() }

                override suspend fun selectImageModel(id: String) = id

                override suspend fun paidImageModelsAvailable() =
                    true.also { toolsReads.incrementAndGet() }
            }
        val builtInTools =
            BuiltInToolsSettings(
                scope,
                toolsService,
                testIdentity(),
                null,
                { true },
                { throw it },
                notice = {},
            )
        val featureSwitches =
            FeatureSwitchSettings(scope, api.service, { true }, { throw it }, {}, {})
        val modelUsage = ModelUsageSettings(scope, api.service, { true }, { throw it }, {})
        val toolsSnackbar = SnackbarHostState()
        val lifecycle =
            mountScoped(ScopedTheme.Okou) {
                Box(Modifier.size(400.dp, 800.dp)) {
                    Column {
                        BuiltInToolsPage(
                            "My Space",
                            builtInTools,
                            toolsSnackbar,
                            onFeedbackInOverlay = {},
                        )
                        FeatureSwitchPage(
                            featureSwitches,
                            actionsEnabled = true,
                            viewportHeight = 200.dp,
                        )
                        ModelUsagePage("My Space", modelUsage, timezone = "Asia/Tokyo")
                    }
                }
            }
        lifecycle.onIdleThenResume {
            assertEquals(0, toolsReads.get())
            assertEquals(0, fixture.labReads.get())
            assertTrue(fixture.modelUsageReads.isEmpty())
            assertNull(modelUsage.state.value.timezone)
        }
        awaitCondition {
            builtInTools.state.value.let {
                it.catalog.value != null &&
                    it.disabled != null &&
                    it.paidImageModelsAvailable != null
            } &&
                featureSwitches.state.value.catalog.value != null &&
                modelUsage.state.value.let { it.data.value != null && it.timezone == "Asia/Tokyo" }
        }
        val afterFirstTools = toolsReads.get()
        val afterFirstFeature = fixture.labReads.get()
        val afterFirstUsage = fixture.modelUsageReads.size
        lifecycle.pauseAndWait()
        lifecycle.resume()
        awaitCondition {
            toolsReads.get() > afterFirstTools &&
                fixture.labReads.get() > afterFirstFeature &&
                fixture.modelUsageReads.size > afterFirstUsage
        }
    }

    @Test
    fun customConnectorAuthorizationSheetDefersBrowserLaunchWhileStarted() {
        withHttpsServer({ request ->
            if (
                request.requestUrl?.encodedPath == "/api/custom-connectors/custom-1/oauth2/start" &&
                    request.method == "POST"
            ) {
                jsonResponse(
                    """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-1"}""",
                )
            } else MockResponse().setResponseCode(404)
        }) { transport, _ ->
            ApiTransport(transport.server.url("/"), { "connector-test" }, version = "0.1.0").use {
                apiTransport ->
                withMainScope { scope ->
                    val authorization =
                        CustomConnectorAuthorization(
                            ConnectorService(apiTransport) {},
                            scope,
                            onSessionFailure = { throw it },
                        )
                    val connector =
                        CustomConnectorDefinition(
                            "custom-1",
                            "_crm",
                            "CRM",
                            null,
                            CustomConnectorAuthMode.OAuth,
                            emptyList(),
                            false,
                            null,
                        )
                    try {
                        val lifecycle =
                            mountScoped(ScopedTheme.Okou) {
                                val current by authorization.state.collectAsStateWithLifecycle()
                                current?.let {
                                    CustomConnectorAuthorizationSheet(
                                        authorization,
                                        it,
                                        cancel = {},
                                    )
                                }
                            }
                        compose.runOnIdle {
                            authorization.open(connector, account = null, connectionId = null)
                            authorization.startOAuth()
                        }
                        awaitCondition {
                            authorization.state.value?.step is
                                CustomConnectorAuthorizationStep.Browser
                        }
                        lifecycle.onIdleThenResume {
                            assertEquals(false, authorization.state.value?.browserOpened)
                            assertNull(authorization.state.value?.problem)
                            assertNull(shadowOf(compose.activity).peekNextStartedActivity())
                        }
                        awaitCondition {
                            val state = authorization.state.value
                            state != null &&
                                (state.browserOpened ||
                                    state.problem == ConnectorProblem.BrowserUnavailable)
                        }
                    } finally {
                        compose.runOnUiThread { authorization.clear() }
                    }
                }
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
        val lifecycle =
            mountScoped(ScopedTheme.Okou) {
                WorkspaceFeedbackHost(
                    rememberPaneReadFeedback(announcements, emptyList()),
                    Modifier,
                    manageTimeout = false,
                )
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
        val copied = compose.onNodeWithText("Copied")
        lifecycle.onIdle {
            assertTrue(announcements.contains(42L))
            assertTrue(committed.isEmpty())
            assertNotNull(resultReceipt)
        }
        copied.assertDoesNotExist()
        lifecycle.resumeAndWait()
        compose.runOnIdle {
            assertFalse(announcements.contains(42L))
            assertEquals(listOf("alpha"), committed)
        }
        copied.assertIsDisplayed()
        lifecycle.pauseAndWait()
        compose.mainClock.advanceTimeBy(6_000)
        copied.assertIsDisplayed()
        lifecycle.resumeAndWait()
        compose.mainClock.advanceTimeBy(5_500)
        copied.assertDoesNotExist()
        compose.runOnIdle { assertNull(resultReceipt) }
    }

    @Test
    fun pushDiagnosticsAndReturnFocusDeferWhileStarted() {
        val app = compose.activity.application as OkouApplication
        val checking =
            compose.activity.getString(SettingsR.string.settings_push_diagnostics_checking)
        val returnFocus =
            DirectoryReturnFocus().apply { returningFrom("row-1", InputMode.Keyboard) }
        val renameTarget = WorkspaceRenameTarget.Chat("chat-1", fromConversation = false)
        val renameFocus = FocusRequester()
        var renameFinished: WorkspaceRenameTarget? = null
        val focusedChoice = mutableStateOf<String?>(null)
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        val lifecycle =
            mountScoped(ScopedTheme.Okou) {
                Column(
                    Modifier.observeReturnFocus(returnFocus)
                        .focusRequester(renameFocus)
                        .focusable(),
                ) {
                    RestoreRenameOriginFocus(renameTarget, renameFocus) { renameFinished = it }
                    SettingsChoiceFocus(
                        focusedChoice,
                        "choice-1",
                        isAvailable = { it == "choice-1" },
                        inputMode = keyboard,
                    ) {
                        Box(it("choice-1").size(16.dp).focusable())
                    }
                    PushDiagnosticsSettings(app.pushDiagnostics, foregroundRevision = 0)
                }
            }
        fun checkingCount() = compose.onAllNodesWithText(checking).fetchSemanticsNodes().size
        lifecycle.onIdleThenResume {
            assertEquals(3, checkingCount())
            assertEquals("row-1", returnFocus.pending?.rowKey)
            assertNull(renameFinished)
            assertNull(focusedChoice.value)
        }
        awaitCondition { checkingCount() == 0 }
        compose.runOnIdle {
            assertNull(returnFocus.pending)
            assertEquals(renameTarget, renameFinished)
            assertEquals("choice-1", focusedChoice.value)
        }
    }

    private enum class ScopedTheme {
        None,
        Material,
        Okou,
    }

    private inner class ScopedLifecycle {
        var maxState by mutableStateOf(Lifecycle.State.STARTED)

        fun resume() = compose.runOnIdle { maxState = Lifecycle.State.RESUMED }

        fun resumeAndWait() {
            resume()
            compose.waitForIdle()
        }

        fun pauseAndWait() {
            compose.runOnIdle { maxState = Lifecycle.State.STARTED }
            compose.waitForIdle()
        }

        fun onIdle(block: () -> Unit) {
            compose.waitForIdle()
            compose.runOnIdle(block)
        }

        fun onIdleThenResume(block: () -> Unit) = onIdle {
            block()
            maxState = Lifecycle.State.RESUMED
        }
    }

    private fun mountScoped(
        theme: ScopedTheme = ScopedTheme.Material,
        content: @Composable () -> Unit,
    ): ScopedLifecycle =
        ScopedLifecycle().also { lifecycle ->
            compose.setContent {
                val body: @Composable () -> Unit = {
                    ScopedEntryLifecycleOwner(lifecycle.maxState, content = content)
                }
                when (theme) {
                    ScopedTheme.None -> body()
                    ScopedTheme.Material -> MaterialTheme(content = body)
                    ScopedTheme.Okou -> OkouTheme(content = body)
                }
            }
        }

    private fun <M : ViewModel> withViewModel(label: String, create: () -> M, block: (M) -> Unit) {
        val model = compose.runOnUiThread(create)
        val modelJob = model.viewModelScope.coroutineContext.job
        try {
            block(model)
        } finally {
            try {
                compose.activityRule.scenario.close()
            } finally {
                compose.runOnUiThread { model.viewModelScope.cancel() }
                compose.waitUntil("$label cancellation to complete", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    modelJob.isCompleted
                }
            }
        }
    }

    private inline fun withMainScope(block: (CoroutineScope) -> Unit) {
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    private fun withApiScope(block: (ChatListApiFixture, CoroutineScope) -> Unit) =
        ChatListApiFixture().use { api -> withMainScope { block(api, it) } }

    private fun withHttpsServer(
        onRequest: (RecordedRequest) -> MockResponse,
        block: (FixtureHttpsServer, CopyOnWriteArrayList<String>) -> Unit,
    ) {
        val paths = CopyOnWriteArrayList<String>()
        FixtureHttpsServer().use { transport ->
            transport.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        paths += request.path.orEmpty()
                        return onRequest(request)
                    }
                }
            transport.server.start()
            block(transport, paths)
        }
    }

    private fun testIdentity() =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")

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

    private fun withMailCards(
        onGet: suspend (String) -> MailDraft = { testMailDraft() },
        onPart: suspend (String, String) -> ByteArray = { _, _ -> tinyPngBytes() },
        onDownloadPart: suspend (String, String, File) -> Unit = { _, _, file ->
            file.writeText("ok")
        },
        block: (ConversationActionCards, MailDraftModel) -> Unit,
    ) {
        val service =
            object : MailDraftService {
                override suspend fun get(id: String) = onGet(id)

                override suspend fun getBatch(id: String): MailDraftBatch = error("Unused in test")

                override fun reviewBatch(id: String) = error("Unused in test")

                override suspend fun send(id: String): MailDraft = error("Unused in test")

                override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse =
                    error("Unused in test")

                override suspend fun delete(id: String) = Unit

                override suspend fun part(id: String, partId: String, maxBytes: Long) =
                    onPart(id, partId)

                override suspend fun downloadPart(
                    id: String,
                    partId: String,
                    file: File,
                    maxBytes: Long,
                ) = onDownloadPart(id, partId, file)
            }
        val store = ViewModelStore()
        try {
            val cards = compose.runOnUiThread {
                val switches =
                    WorkspaceFeatureSwitches({ emptySet() }).also { store.put("switches", it) }
                ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            mailDrafts = MailDraftModel(service, switches, { throw it }, scope),
                        )
                    }
                    .also { store.put("cards", it) }
            }
            block(cards, checkNotNull(cards.mailDrafts))
        } finally {
            compose.runOnIdle { store.clear() }
        }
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
