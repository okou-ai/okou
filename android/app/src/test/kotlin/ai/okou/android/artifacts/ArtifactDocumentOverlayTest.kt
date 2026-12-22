package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.InlineImageFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationLink
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.markContentReadStart
import ai.okou.android.own
import ai.okou.android.releaseLatches
import ai.okou.android.runWithManualClock
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.testPngBytes
import ai.okou.android.withViewModelStore
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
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

private val DEFAULT_OVERLAY_MARKDOWN =
    "~~~kotlin\n${(1..16).joinToString("\n") { "val item$it = $it" }}\n~~~"

private fun documentVisit(id: String, threadId: String? = null): ArtifactPreviewVisit =
    ArtifactPreviewVisit(
        threadId,
        listOf(ArtifactPreviewEntry(id, id, item = ArtifactItem(id, id, ArtifactKind.File, null))),
        0,
    )

private fun ArtifactCatalogModel.preview(id: String) = observePreview(id).value

private fun ArtifactCatalogModel.hasText(id: String): Boolean =
    preview(id)?.content is ArtifactContent.Text

private fun ArtifactCatalogModel.markdown(id: String) =
    (preview(id)?.content as? ArtifactContent.Text)?.markdown

private fun createOverlayCatalogModel(
    store: ViewModelStore,
    api: ChatListApiFixture,
    key: String = "catalog",
    sessionFailure: (Exception) -> Unit = {},
): ArtifactCatalogModel =
    store.own(key, ArtifactCatalogModel(api.service.artifacts, sessionFailure = sessionFailure))

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ArtifactDocumentOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun waitOnMain(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun testExportControls(
        onLinkCopyFeedback: (CopyFeedbackNotice) -> Unit = {},
    ): ArtifactExportControls =
        ArtifactExportControls(
            enabled = false,
            sharing = false,
            opening = false,
            snackbar = SnackbarHostState(),
            result = null,
            save = {},
            share = null,
            openWith = null,
            onLinkCopyFeedback = onLinkCopyFeedback,
            onBrowserLaunchFailure = {},
            leavePreview = {},
        )

    private fun withLoadedSummary(
        markdown: String? = DEFAULT_OVERLAY_MARKDOWN,
        configure: (ChatListApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
        block: ChatListApiFixture.(ArtifactCatalogModel, ArtifactApiFixture) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            if (markdown != null) {
                api.interceptCommandPath("/artifact-bytes/summary") {
                    MockResponse().setBody(markdown)
                }
            }
            configure(api, fixture)
            compose.withViewModelStore { store ->
                val model = compose.runOnUiThread {
                    createOverlayCatalogModel(store, api).apply {
                        setActive(true, showCatalog = false)
                        select(fixture.summary.id)
                    }
                }
                waitOnMain { model.markdown(fixture.summary.id) != null }
                api.block(model, fixture)
            }
        }
    }

    @Test
    fun overlayDocumentActionsStayTerminalAndReplaceSingleOverlayInPlace() {
        withLoadedSummary { model, fixture ->
            compose.runOnUiThread {
                val visit = documentVisit(fixture.checklist.id)
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        visit,
                    ),
                )
                model.previewStore.selectForVisit(visit, fixture.checklist.id, overlay = false)
            }
            waitOnMain { model.markdown(fixture.checklist.id) != null }
            // Root document preview stays alive in the shared model while the overlay is open.
            assertTrue(model.hasText(fixture.summary.id))
            val checklistDoc = checkNotNull(model.markdown(fixture.checklist.id))
            val firstOverlay = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit
            val feedback = mutableListOf<CopyFeedbackNotice>()
            var sourceOpened = false
            var captured: ArtifactDocumentActions? = null
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    captured =
                        rememberDocumentActions(
                            model = model,
                            id = fixture.checklist.id,
                            revision = checklistDoc.revision,
                            expanded = false,
                            export = testExportControls { feedback += it },
                            resolveSourceChat = { ArtifactSourceChat(it, "Chat 1") },
                            unavailableChatLabel = R.string.conversation_link_unavailable,
                            onSource = { sourceOpened = true },
                            active = true,
                            overlay = firstOverlay,
                        )
                }
            }
            compose.runOnIdle {
                val actions = checkNotNull(captured)
                assertNull(actions.media.openPreview)
                assertNull(actions.media.openInlineImage)
                assertNull(actions.media.openInlineVideo)
                assertFalse(actions.media.canOpenInlineMedia)
                assertNull(actions.code.open)

                // Chat links inside an overlay report unavailable without navigating or
                // mutating return state.
                actions.links.open(ConversationLink.Chat("chat-1", null), "link:chat")
                assertFalse(sourceOpened)
                assertEquals(
                    listOf(CopyFeedbackNotice(R.string.conversation_link_unavailable, true)),
                    feedback,
                )
                assertNull(model.previewStore.documentReturn)

                // Artifact links replace the root's single overlay in place without nesting.
                actions.media.open("/artifacts/seconddoc1.md", "link:second")
                val replaced = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit
                assertEquals(fixture.summary.id, replaced.openerArtifactId)
                assertEquals("link:checklist", replaced.openingFocus)
                assertEquals("/artifacts/seconddoc1.md", replaced.visit.initialLink)
                assertTrue(model.hasText(fixture.summary.id))

                // A second tap from the outgoing document must not replace its successor.
                actions.media.open("/artifacts/seconddoc1.md", "link:second")
                assertSame(replaced, model.previewStore.documentOverlay)
                assertEquals(
                    CopyFeedbackNotice(ArtifactsR.string.artifact_link_unavailable, true),
                    feedback.last(),
                )
            }
        }
    }

    @Test
    fun passiveMarkdownPreviewDisablesInlineImageActionsAndLinkNavigation() {
        withLoadedSummary(
            markdown = null,
            configure = { api, _ ->
                val images = InlineImageFixture(api).apply { install(earlier = false) }
                api.interceptCommandPath("/artifact-bytes/summary") {
                    MockResponse()
                        .setBody(
                            "![Launch measurement](/artifacts/${images.readyReference})\n\n" +
                                "[Checklist](/artifacts/checklist1.md)",
                        )
                }
            },
        ) { model, fixture ->
            val preview = checkNotNull(model.preview(fixture.summary.id))
            val markdown = checkNotNull(model.markdown(fixture.summary.id))
            var interactive by mutableStateOf(true)
            val anchorFocus = FocusRequester()
            lateinit var focusManager: FocusManager
            compose.setContent {
                OkouTheme(dark = false) {
                    focusManager = LocalFocusManager.current
                    Column {
                        Box(
                            Modifier.size(24.dp)
                                .testTag("passive_anchor")
                                .focusRequester(anchorFocus)
                                .focusable(),
                        )
                        CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                            val actions =
                                rememberDocumentActions(
                                    model = model,
                                    id = fixture.summary.id,
                                    revision = markdown.revision,
                                    expanded = false,
                                    export = testExportControls(),
                                    resolveSourceChat = { null },
                                    unavailableChatLabel = R.string.conversation_link_unavailable,
                                    onSource = null,
                                    active = interactive,
                                )
                            ArtifactPreview(
                                source = ViewerMediaSource.Artifact(preview, model = null),
                                position = rememberScrollState(),
                                wide = false,
                                sourceChat = null,
                                restoreSourceFocus = false,
                                onSourceFocusRestored = {},
                                onSource = {},
                                chrome = ViewerPageChrome(),
                                onBrowserLaunchFailure = null,
                                active = interactive,
                                documentActions = actions,
                            )
                        }
                    }
                }
            }
            val clickableImage = hasContentDescription("Launch measurement") and hasClickAction()
            waitOnMain {
                compose
                    .onAllNodes(clickableImage, useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .size == 1
            }
            compose.runOnIdle { assertTrue(anchorFocus.requestFocus()) }
            compose.onNodeWithTag("passive_anchor").assertIsFocused()
            compose.runOnIdle { focusManager.moveFocus(FocusDirection.Next) }
            compose.onNodeWithTag("passive_anchor").assertIsNotFocused()

            interactive = false
            compose.waitForIdle()
            compose.runOnIdle { assertTrue(anchorFocus.requestFocus()) }
            compose.onNodeWithTag("passive_anchor").assertIsFocused()
            compose.runOnIdle { focusManager.moveFocus(FocusDirection.Next) }
            compose.onNodeWithTag("passive_anchor").assertIsFocused()
            compose.onNode(clickableImage, useUnmergedTree = true).assertIsNotFocused()
            compose.onNode(clickableImage, useUnmergedTree = true).performClick()
            compose.onNodeWithText("Checklist").performFirstLinkClick()
            compose.waitForIdle()
            assertNull(model.previewStore.documentOverlay)
        }
    }

    @Test
    fun aShorterVisitStartsAtItsOwnPageAndTheOriginalResumesWhereItSettled() =
        withVisitFixture { f, model ->
            val first = f.checklist.toItem()
            val second = f.summary.toItem()
            val gallery = visit(first, second)
            val single = visit(first)
            fun show(v: ArtifactPreviewVisit?) {
                compose.runOnIdle { model.showArtifactVisit(v) }
                compose.waitForIdle()
            }
            setVisitContent {
                val holder = rememberArtifactPageHolder()
                val v = model.previewVisit
                if (v != null) {
                    holder.SaveableStateProvider("chat-artifact-link") {
                        ChatArtifactSequence(
                            model,
                            v,
                            wide = false,
                            onBack = { model.showArtifactVisit(null) },
                            actions = rememberArtifactPreviewActions(),
                        )
                    }
                }
            }
            show(gallery)
            advanceFrom(first)
            assertPage(second)

            show(null)
            show(single)
            assertPage(first)

            show(null)
            show(gallery)
            assertPage(second)
            show(null)
        }

    @Test
    fun leavingThePageCancelsItsPendingOverflowCopy() =
        withVisitFixture(
            setup = { f, r ->
                r["/api/artifacts/${f.checklist.id}/visibility"] = { privateVis(f.checklist.id) }
            },
        ) { f, model ->
            val first = f.checklist.toItem()
            val second = f.summary.toItem()
            val clipboard = PendingClipboard()
            val v = visit(first, second)
            compose.runOnUiThread { model.showArtifactVisit(v) }
            setVisitContent(clipboard) {
                ChatArtifactSequence(
                    model,
                    v,
                    wide = false,
                    onBack = {},
                    actions = rememberArtifactPreviewActions(),
                )
            }
            waitOnMain { model.observePreview(first.id).value?.linkSource != null }
            startOverflowCopy(clipboard)

            advanceFrom(first)
            assertPage(second)
            assertOverflowCopyCancelled(clipboard)
        }

    @Test
    fun standaloneNestedDocumentCancelsRootOverflowCopyAndRefreshesLinksOnReturn() {
        val reads = AtomicInteger()
        withVisitFixture(
            setup = { f, r ->
                r["/artifact-bytes/summary"] = {
                    MockResponse().setBody("[Checklist](/artifacts/checklist1.md)")
                }
                r["/api/artifacts/${f.summary.id}/visibility"] = {
                    reads.incrementAndGet()
                    privateVis(f.summary.id)
                }
            },
        ) { f, model ->
            val clipboard = PendingClipboard()
            setLinkPreview(model, f.summary.id, clipboard)
            waitOnMain { reads.get() == 1 && showsText("Checklist") }
            startOverflowCopy(clipboard)

            compose.onNodeWithText("Checklist").performFirstLinkClick()
            waitForText("Check the release notes")
            assertOverflowCopyCancelled(clipboard)

            compose.onNodeWithContentDescription("Back to artifact preview").performClick()
            waitOnMain { reads.get() == 2 && showsText("Checklist") }
        }
    }

    @Test
    fun fullCodeLayerRetiresToDocumentErrorWhenReplacementReadFailsTemporarily() =
        assertReplacementRetiresOverlay(
            body = DEFAULT_OVERLAY_MARKDOWN,
            open = { f, m -> openFullCode(m, f.summary.id) },
            assertGone = { compose.onNodeWithTag("conversation_full_code").assertDoesNotExist() },
        )

    @Test
    fun fullCodeLayerStaysReadableWhenUnchangedRefreshFailsTemporarily() {
        val fail = AtomicBoolean(false)
        withVisitFixture(
            setup = { f, r ->
                r["/artifact-bytes/summary"] = { MockResponse().setBody(DEFAULT_OVERLAY_MARKDOWN) }
                r["/api/artifacts/catalog/${f.summary.id}"] = {
                    if (fail.get()) httpStatusResponse(503, retryAfter = "0") else null
                }
            },
        ) { f, model ->
            openFullCode(model, f.summary.id)
            fail.set(true)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            waitOnMain(10_000) {
                model.observePreview(f.summary.id).value?.problem == ArtifactProblem.Temporary
            }
            assertTrue(model.previewStore.documentOverlay is ArtifactDocumentOverlay.FullCode)
            compose.onNodeWithTag("conversation_full_code").assertIsDisplayed()
            compose.onNodeWithText("val item16 = 16", substring = true).assertExists()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(UiR.string.conversation_code_copy),
                )
                .assertIsEnabled()
        }
    }

    @Test
    fun linkedOverlayRetiresToDocumentErrorWhenReplacementReadFailsTemporarily() =
        assertReplacementRetiresOverlay(
            body = "[Checklist](/artifacts/checklist1.md)",
            open = { f, m ->
                setLinkPreview(m, f.summary.id)
                waitForText("Checklist")
                compose.onNodeWithText("Checklist").performFirstLinkClick()
                waitForText("Check the release notes")
            },
            assertGone = { compose.onNodeWithText("Check the release notes").assertDoesNotExist() },
        )

    @Test
    fun documentLinkToPublishedFileOnConfiguredApiOriginOpensNestedPreview() {
        val path = "/artifacts/a1b2c3d4e5.notes.md"
        withVisitFixture(
            setup = { _, r ->
                val url = server.url(path)
                r["/artifact-bytes/summary"] = { MockResponse().setBody("[Published notes]($url)") }
                r[path] = {
                    MockResponse()
                        .setHeader("Content-Type", "text/markdown")
                        .setBody("Published file body")
                }
            },
        ) { f, model ->
            setLinkPreview(model, f.summary.id)
            waitForText("Published notes")
            compose.onNodeWithText("Published notes").performFirstLinkClick()
            waitForText("Published file body")
            compose
                .onNodeWithText(
                    compose.activity.getString(ArtifactsR.string.artifact_link_unavailable),
                )
                .assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
    fun rememberReadableFileStateResolvesOffMainThreadAcrossLifecycles() {
        val existing = temporary.newFile("ready.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val missing = File(temporary.root, "missing.png")
        val fileState = mutableStateOf<File?>(null)
        val interactive = mutableStateOf(false)
        val lifecycle = TestLifecycleOwner(Lifecycle.State.STARTED)
        var observed: LocalFileState? = LocalFileState.Unavailable
        setInteractiveContent(interactive = { interactive.value }, lifecycle = lifecycle) {
            observed = rememberReadableFileState(fileState.value)
        }
        compose.waitForIdle()
        assertNull(observed)

        // Neighbor pages and STARTED windows still resolve local readability off-main-thread.
        compose.runOnIdle { fileState.value = existing }
        compose.waitUntil(5_000) {
            compose.runOnIdle { observed == LocalFileState.Ready(existing) }
        }

        compose.runOnIdle {
            interactive.value = true
            lifecycle.currentState = Lifecycle.State.RESUMED
            fileState.value = missing
        }
        compose.waitUntil(5_000) { compose.runOnIdle { observed == LocalFileState.Unavailable } }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
    fun browserReturnFocusHandlesReturnResetKeyAndLaunchFailure() {
        val enabled = mutableStateOf(true)
        val hasBrowserUrl = mutableStateOf(true)
        val resetKey = mutableStateOf<String?>("slides-1")
        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
        lateinit var focus: BrowserReturnFocus
        setInteractiveContent(lifecycle = lifecycle) {
            focus =
                rememberBrowserReturnFocus(
                    enabled.value,
                    hasBrowserUrl.value,
                    resetKey = resetKey.value,
                )
        }

        val url = "https://slides.okou.app/deck".toHttpUrl()
        fun step(update: () -> Unit) {
            compose.runOnIdle(update)
            compose.waitForIdle()
        }
        fun launch(onFailure: (() -> Unit)? = null) = compose.runOnIdle {
            focus.launch(compose.activity, url, onLaunchFailure = onFailure)
        }

        launch()
        assertEquals(
            Intent.ACTION_VIEW,
            checkNotNull(shadowOf(compose.activity).nextStartedActivity).action,
        )
        assertTrue(focus.restorePending)
        assertFalse(focus.returned)

        // Transient null resetKey (e.g. while preview reloads) preserves pending browser return.
        step {
            lifecycle.currentState = Lifecycle.State.STARTED
            hasBrowserUrl.value = false
            resetKey.value = null
        }
        assertTrue(focus.restorePending)

        step { lifecycle.currentState = Lifecycle.State.RESUMED }
        assertTrue(focus.returned)
        assertFalse(focus.shouldRestore(hasAction = false))
        assertTrue(focus.shouldRestore(hasAction = true))

        // Consuming clears both flags.
        step {
            resetKey.value = "slides-1"
            hasBrowserUrl.value = true
            focus.consume()
        }
        assertFalse(focus.returned)
        assertFalse(focus.restorePending)

        // Switching to a different resetKey clears stale pending return.
        launch()
        assertTrue(focus.restorePending)
        step { resetKey.value = "slides-2" }
        assertFalse(focus.restorePending)
        assertFalse(focus.returned)

        // Disabling clears pending return.
        launch()
        assertTrue(focus.restorePending)
        step { enabled.value = false }
        assertFalse(focus.restorePending)

        // Launch failure clears restorePending and reports failure.
        step { enabled.value = true }
        var failures = 0
        val appShadow = shadowOf(compose.activity.application)
        appShadow.checkActivities(true)
        try {
            launch { failures++ }
            compose.waitForIdle()
            assertEquals(1, failures)
            assertFalse(focus.restorePending)
        } finally {
            appShadow.checkActivities(false)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
    fun standaloneAudioPreviewPreservesOpenedAndPositionAcrossReloadRestore() {
        val app = compose.activity.application as TestOkouApplication
        val previousFactory = app.mediaPlayerFactory
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val audioGate = CountDownLatch(1)
        try {
            ChatListApiFixture().use { api ->
                compose.withViewModelStore { store ->
                    releaseLatches(audioGate) {
                        val fixture =
                            ArtifactApiFixture(api, includeVideo = true).apply { install() }
                        val videoId = fixture.video.id
                        val audioUrl = api.server.url("/artifact-bytes/standalone.mp3").toString()
                        val gateDetail = AtomicBoolean(false)
                        val respond = api.commandResponse
                        api.commandResponse = { request ->
                            if (
                                request.requestUrl?.encodedPath == "/api/artifacts/catalog/$videoId"
                            ) {
                                if (gateDetail.get()) audioGate.await(10, TimeUnit.SECONDS)
                                val body =
                                    JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
                                body
                                    .getJSONObject("file")
                                    .put("url", audioUrl)
                                    .put("filename", "walkthrough.mp3")
                                    .put("contentType", "audio/mpeg")
                                jsonResponse(body.toString())
                            } else respond(request)
                        }
                        val failSession: (Exception) -> Unit = {
                            throw AssertionError("Unexpected session failure", it)
                        }
                        val firstModel = createOverlayCatalogModel(store, api, "first", failSession)
                        val restoredModel =
                            createOverlayCatalogModel(store, api, "restored", failSession)
                        firstModel.setActive(true, showCatalog = false)
                        firstModel.select(videoId)
                        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                        val page = ArtifactPageState()
                        var mounts = 0
                        val restoration = StateRestorationTester(compose)
                        restoration.setContent {
                            val model = remember {
                                if (mounts++ == 0) firstModel else restoredModel
                            }
                            OkouTheme(dark = false) {
                                CompositionLocalProvider(
                                    LocalDestinationInteractive provides true,
                                    LocalLifecycleOwner provides lifecycle,
                                ) {
                                    ArtifactSelectionPreview(
                                        model = model,
                                        page = page,
                                        selectedId = videoId,
                                        wide = false,
                                        saveLauncher = rememberArtifactSaveLauncher(model, page),
                                        onBack = {},
                                        backLabel = UiR.string.okou_back,
                                        openingMode = ArtifactPreviewMode.Standard,
                                        actions = rememberArtifactPreviewActions(),
                                    )
                                }
                            }
                        }
                        compose.waitUntilExactlyOneExists(
                            hasTestTag("artifact_audio_player"),
                            10_000,
                        )
                        compose.onNodeWithContentDescription("Play").performClick()
                        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
                        val initial = checkNotNull(compose.runOnIdle { players.current })
                        compose.runOnIdle {
                            initial.pause()
                            initial.seekTo(4_500L)
                        }
                        compose.waitForIdle()
                        assertEquals(4_500L, compose.runOnIdle { initial.currentPosition })
                        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
                        compose.waitForIdle()

                        gateDetail.set(true)
                        restoredModel.setActive(true, showCatalog = false)
                        restoredModel.select(videoId)
                        restoration.emulateSavedInstanceStateRestore()
                        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
                        compose.waitUntil(10_000) {
                            compose.runOnIdle {
                                restoredModel.observePreview(videoId).value?.let {
                                    it.content == null && it.readStartedAt != null
                                } == true
                            }
                        }
                        compose.onNodeWithTag("artifact_audio_player").assertDoesNotExist()
                        assertTrue(initial.released)

                        audioGate.countDown()
                        compose.waitUntilExactlyOneExists(
                            hasTestTag("artifact_audio_player"),
                            10_000,
                        )
                        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
                        assertEquals(4_500L, compose.runOnIdle { players.current?.currentPosition })
                    }
                }
            }
        } finally {
            app.mediaPlayerFactory = previousFactory
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
    fun hybridArtifactImageFallsBackToReadStartSkeletonWhenLocalFileIsUnavailable() {
        ChatListApiFixture().use { api ->
            compose.withViewModelStore { store ->
                val model =
                    createOverlayCatalogModel(store, api, "artifactCatalog") {
                        throw AssertionError("Unexpected session failure", it)
                    }
                val clock = TestTimeSource()
                val elapsedStart = markContentReadStart(clock)
                clock += ContentReadFeedbackDelayMillis.milliseconds
                val freshStart = markContentReadStart(clock)
                val missing = File(temporary.root, "missing-photo.png")
                val preview =
                    mutableStateOf(ArtifactPreviewState("photo-1", null, readStartedAt = null))
                setInteractiveContent {
                    Surface(Modifier.size(320.dp, 300.dp)) {
                        ImageViewerPage(
                            ViewerMediaSource.Artifact(preview.value, model, missing),
                            "Photo",
                            rememberZoomState(),
                            null,
                            Modifier,
                            0f,
                        )
                    }
                }
                val skeleton = compose.onNodeWithTag("artifact_image_loading_skeleton")
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodesWithTag("artifact_image_loading_skeleton")
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                skeleton.assertDoesNotExist()

                compose.runWithManualClock {
                    fun updateReadStart(readStartedAt: TimeMark) {
                        compose.runOnIdle {
                            Snapshot.withMutableSnapshot {
                                preview.value =
                                    ArtifactPreviewState(
                                        "photo-1",
                                        null,
                                        readStartedAt = readStartedAt,
                                    )
                            }
                        }
                        compose.mainClock.advanceTimeByFrame()
                    }
                    updateReadStart(elapsedStart)
                    skeleton.assertIsDisplayed()

                    updateReadStart(freshStart)
                    skeleton.assertDoesNotExist()
                    compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                    skeleton.assertIsDisplayed()
                }
            }
        }
    }

    private fun setInteractiveContent(
        interactive: () -> Boolean = { true },
        lifecycle: TestLifecycleOwner? = null,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            OkouTheme(dark = false) {
                val providers = buildList {
                    add(LocalDestinationInteractive provides interactive())
                    if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
                }
                CompositionLocalProvider(*providers.toTypedArray(), content = content)
            }
        }
    }

    private fun assertReplacementRetiresOverlay(
        body: String,
        open: (ArtifactApiFixture, ArtifactCatalogModel) -> Unit,
        assertGone: () -> Unit,
    ) {
        val fail = AtomicBoolean(false)
        withVisitFixture(
            setup = { f, r ->
                val v2 = server.url("/artifact-bytes/summary-v2")
                val s = f.summary
                val json =
                    """{"id":"${s.id}","title":"${s.title}","kind":"file","createdAt":"${s.date}","updatedAt":"${s.date}","thumbnail":null,"sourceChatThreadId":"$CHAT_PERSONAL","file":{"id":"${s.id}","filename":"launch.md","contentType":"text/markdown","size":40,"url":"$v2","previewImageUrl":null}}"""
                r["/api/artifacts/catalog/${s.id}"] = {
                    if (fail.get()) jsonResponse(json) else null
                }
                r["/artifact-bytes/summary"] = { MockResponse().setBody(body) }
                r["/artifact-bytes/summary-v2"] = { httpStatusResponse(503, retryAfter = "0") }
            },
        ) { f, model ->
            open(f, model)
            fail.set(true)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            val unavail = compose.activity.getString(MediaR.string.artifact_preview_unavailable)
            waitOnMain(10_000) { model.previewStore.documentOverlay == null && showsText(unavail) }
            assertNull(model.previewStore.documentReturn)
            assertGone()
            compose.onNodeWithText(unavail).assertIsDisplayed()
        }
    }

    private fun withVisitFixture(
        setup:
            ChatListApiFixture.(
                ArtifactApiFixture,
                MutableMap<String, () -> MockResponse?>,
            ) -> Unit =
            { _, _ ->
            },
        block: (ArtifactApiFixture, ArtifactCatalogModel) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val routes = LinkedHashMap<String, () -> MockResponse?>()
            api.setup(fixture, routes)
            if (routes.isNotEmpty()) {
                val previous = api.commandResponse
                api.commandResponse = { req ->
                    routes[req.requestUrl?.encodedPath]?.invoke() ?: previous(req)
                }
            }
            compose.withViewModelStore { store ->
                val model = compose.runOnUiThread { createOverlayCatalogModel(store, api) }
                block(fixture, model)
            }
        }
    }

    private fun ArtifactApiFixture.Item.toItem() = ArtifactItem(id, title, ArtifactKind.File, null)

    private fun visit(vararg items: ArtifactItem) =
        ArtifactPreviewVisit(CHAT_PERSONAL, items.map(ArtifactItem::previewEntry), 0)

    private fun privateVis(id: String) =
        jsonResponse(
            """{"artifactId":"$id","kind":"file","visibility":"private","ownerUrl":"https://app.okou.ai/artifacts/ownerlink1","shareUrl":null,"shortUrl":null,"organization":{"id":"org","name":"Launch team"}}""",
        )

    private fun setVisitContent(clipboard: Clipboard? = null, content: @Composable () -> Unit) {
        compose.setContent {
            OkouTheme(dark = false) {
                if (clipboard != null)
                    CompositionLocalProvider(LocalClipboard provides clipboard, content = content)
                else content()
            }
        }
    }

    private fun setLinkPreview(
        model: ArtifactCatalogModel,
        link: String,
        clipboard: Clipboard? = null,
    ) =
        setVisitContent(clipboard) {
            ChatArtifactLinkPreview(
                model,
                link,
                wide = false,
                onClose = {},
                actions = rememberArtifactPreviewActions(),
            )
        }

    private fun showsText(text: String) =
        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun startOverflowCopy(clipboard: PendingClipboard) {
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntil(5_000) { showsText("Copy link") }
        compose.onNodeWithText("Copy link").performClick()
        compose.waitUntil(5_000) { clipboard.started.isCompleted }
    }

    private fun assertOverflowCopyCancelled(clipboard: PendingClipboard) {
        compose.waitUntil(5_000) { clipboard.cancelled.isCompleted }
        compose.onNodeWithText("Couldn’t copy link.").assertDoesNotExist()
    }

    private fun openFullCode(model: ArtifactCatalogModel, summaryId: String) {
        setLinkPreview(model, summaryId)
        waitForText("View full code")
        compose.onNodeWithText("View full code").performScrollTo().performClick()
        waitOnMain {
            compose
                .onAllNodes(hasTestTag("conversation_full_code"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    private fun waitForText(text: String) = waitOnMain { showsText(text) }

    private fun advanceFrom(item: ArtifactItem) {
        val paging =
            hasContentDescription(item.title) and
                SemanticsMatcher("has a paging action") {
                    it.config.getOrNull(SemanticsActions.CustomActions)?.size == 1
                }
        val next =
            compose
                .onNode(paging)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single()
        compose.runOnIdle { assertTrue(next.action()) }
    }

    private fun assertPage(item: ArtifactItem) =
        compose
            .onNode(hasTestTag("artifact_preview_title") and hasText(item.title))
            .assertIsDisplayed()

    private class PendingClipboard : Clipboard {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()

        override suspend fun getClipEntry(): ClipEntry? = null

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArtifactDocumentOverlayStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private suspend fun TestScope.awaitCondition(
        timeoutMillis: Long = 5_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (true) {
            runCurrent()
            if (condition()) return
            assertTrue("Condition not met within ${timeoutMillis}ms", System.nanoTime() < deadline)
            withContext(Dispatchers.Default) { delay(10) }
        }
    }

    private fun ArtifactCatalogModel.openAndSelectOverlay(
        openerId: String,
        targetId: String,
        openingFocus: String = "link:checklist",
        threadId: String? = null,
        sourceChatId: String? = threadId,
        overlay: Boolean = true,
        item: ArtifactItem? = null,
    ): ArtifactPreviewVisit {
        val visit =
            if (item != null) {
                ArtifactPreviewVisit(
                    threadId,
                    listOf(ArtifactPreviewEntry(targetId, item.title, item = item)),
                    0,
                )
            } else {
                documentVisit(targetId, threadId = threadId)
            }
        assertTrue(previewStore.openDocumentVisit(openerId, openingFocus, visit))
        previewStore.selectForVisit(
            visit,
            targetId,
            item = item,
            sourceChatId = sourceChatId,
            overlay = overlay,
        )
        return visit
    }

    private fun TestScope.resumeWithUnavailable(
        model: ArtifactCatalogModel,
        unavailable: MutableStateFlow<Set<String>>,
        ids: Set<String> = emptySet(),
    ) {
        unavailable.value = ids
        runCurrent()
        model.pause()
        model.resume()
        runCurrent()
    }

    private fun TestScope.reactivateWithoutCatalog(model: ArtifactCatalogModel) {
        model.setActive(false)
        model.setActive(true, showCatalog = false)
        runCurrent()
    }

    private suspend fun TestScope.awaitMissingPreview(model: ArtifactCatalogModel, id: String) {
        awaitCondition {
            val preview = model.preview(id)
            preview?.problem == ArtifactProblem.Missing && preview.content == null
        }
    }

    private suspend fun TestScope.openChecklistOverlay(
        model: ArtifactCatalogModel,
        fixture: ArtifactApiFixture,
        threadId: String? = null,
        overlay: Boolean = true,
        awaitLoaded: Boolean = true,
    ) {
        val _ =
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = threadId,
                overlay = overlay,
            )
        if (awaitLoaded) awaitCondition { model.markdown(fixture.checklist.id) != null }
    }

    private fun withLoadedSummary(
        markdown: String? = DEFAULT_OVERLAY_MARKDOWN,
        unavailable: MutableStateFlow<Set<String>>? = null,
        sourceChatId: String? = null,
        query: ArtifactQuery? = null,
        selectId: (ArtifactApiFixture) -> String = { it.summary.id },
        configure: (ChatListApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
        block:
            suspend TestScope.(
                ChatListApiFixture,
                ArtifactCatalogModel,
                ArtifactApiFixture,
            ) -> Unit,
    ) =
        withArtifactCatalogFixture(
            unavailableThreads = unavailable ?: emptyFlow(),
            query = query,
            onSessionFailure = {},
            configure = { api, fixture ->
                if (markdown != null) {
                    api.interceptCommandPath("/artifact-bytes/summary") {
                        MockResponse().setBody(markdown)
                    }
                }
                configure(api, fixture)
            },
        ) { api, fixture, model ->
            val targetId = selectId(fixture)
            if (sourceChatId != null) {
                model.select(targetId, sourceChatId = sourceChatId)
            } else {
                model.select(targetId)
            }
            awaitCondition { model.markdown(targetId) != null }
            block(api, model, fixture)
        }

    @Test
    fun replaceOverlayKeepsOriginalOpenerAndClosingRestoresFocus() =
        withLoadedSummary { _, model, fixture ->
            assertTrue(
                model.previewStore.openDocumentVisit(
                    fixture.summary.id,
                    "link:checklist",
                    documentVisit(fixture.checklist.id),
                ),
            )
            val first = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit
            assertEquals(fixture.summary.id, first.openerArtifactId)
            assertEquals("link:checklist", first.openingFocus)
            assertEquals(fixture.checklist.id, first.visit.initialLink)

            assertTrue(
                model.previewStore.replaceDocumentOverlayVisit(
                    first,
                    documentVisit(fixture.site.id),
                    initiallyExpanded = true,
                ),
            )
            val second = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit
            assertEquals(fixture.summary.id, second.openerArtifactId)
            assertEquals("link:checklist", second.openingFocus)
            assertEquals(fixture.site.id, second.visit.initialLink)
            assertTrue(second.initiallyExpanded)
            // Stale overlay handle cannot replace the current overlay.
            assertFalse(
                model.previewStore.replaceDocumentOverlayVisit(
                    first,
                    documentVisit(fixture.slides.id),
                ),
            )

            model.previewStore.closeDocumentOverlay(first)
            assertNotNull(model.previewStore.documentOverlay)
            model.previewStore.closeDocumentOverlay(second)
            assertNull(model.previewStore.documentOverlay)
            assertEquals(fixture.summary.id, model.previewStore.documentReturn?.artifactId)
            assertEquals("link:checklist", model.previewStore.documentReturn?.openingFocus)
        }

    @Test
    fun reconcileClearsOverlayAndReturnOnRevisionChangeButKeepsSameRevision() =
        withLoadedSummary { _, model, fixture ->
            val doc = checkNotNull(model.markdown(fixture.summary.id))
            val target = ConversationCodeTarget(fixture.summary.id, 0, "0")
            assertTrue(model.previewStore.openDocumentFullCode(fixture.summary.id, target, 42))
            assertTrue(model.previewStore.documentOverlay is ArtifactDocumentOverlay.FullCode)

            model.previewStore.reconcileDocumentState(
                artifactId = fixture.summary.id,
                markdownRevision = doc.revision,
                hasContent = true,
                unavailable = false,
            )
            assertNotNull(model.previewStore.documentOverlay)

            model.previewStore.closeDocumentOverlay()
            assertNull(model.previewStore.documentOverlay)
            val codeReturn = model.previewStore.documentReturn
            assertNotNull(codeReturn?.codeReturn)
            assertEquals(42, codeReturn?.codeReturn?.previewOffsetPx)

            model.previewStore.reconcileDocumentState(
                artifactId = fixture.summary.id,
                markdownRevision = doc.revision,
                hasContent = true,
                unavailable = false,
            )
            assertEquals(codeReturn, model.previewStore.documentReturn)

            model.previewStore.reconcileDocumentState(
                artifactId = fixture.summary.id,
                markdownRevision = "other-revision".encodeUtf8(),
                hasContent = true,
                unavailable = false,
            )
            assertNull(model.previewStore.documentReturn)
        }

    @Test
    fun selectingSameRootKeepsOverlayAndSelectingAnotherRootClearsOverlayAndReturn() =
        withLoadedSummary { _, model, fixture ->
            assertTrue(
                model.previewStore.openDocumentVisit(
                    fixture.summary.id,
                    "link:checklist",
                    documentVisit(fixture.checklist.id),
                ),
            )
            // Selecting the same root keeps the overlay intact.
            model.select(fixture.summary.id)
            assertNotNull(model.previewStore.documentOverlay)

            // Selecting another root clears both overlay and document return.
            model.select(fixture.checklist.id)
            assertNull(model.previewStore.documentOverlay)
            assertNull(model.previewStore.documentReturn)
        }

    @Test
    fun unavailableChatClearsOverlayAndReturnAndFailsClosedInsideOverlayModel() {
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withLoadedSummary(
            unavailable = unavailable,
            sourceChatId = CHAT_PERSONAL,
        ) { _, model, fixture ->
            val target = ConversationCodeTarget(fixture.summary.id, 0, "0")
            assertTrue(model.previewStore.openDocumentFullCode(fixture.summary.id, target, 12))
            assertNotNull(model.previewStore.documentOverlay)
            unavailable.value = setOf(CHAT_PERSONAL)
            awaitCondition {
                model.previewStore.documentOverlay == null &&
                    model.preview(fixture.summary.id)?.problem == ArtifactProblem.Missing
            }
            assertNull(model.previewStore.documentReturn)

            resumeWithUnavailable(model, unavailable)
            awaitCondition { model.markdown(fixture.summary.id) != null }
            assertTrue(
                model.previewStore.openDocumentVisit(
                    fixture.summary.id,
                    "link:checklist",
                    documentVisit(fixture.checklist.id),
                ),
            )
            model.previewStore.closeDocumentOverlay()
            assertNotNull(model.previewStore.documentReturn)
            unavailable.value = setOf(CHAT_PERSONAL)
            awaitCondition { model.previewStore.documentReturn == null }

            // Shared-model overlay tracks unavailable threads immediately and recovers cleanly.
            resumeWithUnavailable(model, unavailable, setOf(CHAT_IN_PROJECT))
            awaitCondition { model.markdown(fixture.summary.id) != null }
            openChecklistOverlay(
                model,
                fixture,
                threadId = CHAT_IN_PROJECT,
                overlay = false,
                awaitLoaded = false,
            )
            awaitMissingPreview(model, fixture.checklist.id)

            resumeWithUnavailable(model, unavailable)
            awaitCondition { model.hasText(fixture.checklist.id) }

            unavailable.value = setOf(CHAT_IN_PROJECT)
            awaitMissingPreview(model, fixture.checklist.id)
            assertTrue(model.hasText(fixture.summary.id))
        }
    }

    @Test
    fun documentOverlayPreservesActiveUploadedVisualPreviewsWhenAnotherChatIsUnavailable() {
        val unavailable = MutableStateFlow(setOf(CHAT_IN_PROJECT))
        withLoadedSummary(
            markdown = "# Summary",
            unavailable = unavailable,
            sourceChatId = CHAT_PERSONAL,
        ) { api, model, fixture ->
            val png = testPngBytes()
            val attachment =
                ChatAttachmentReference(
                    id = "uploaded-active-chat-img",
                    filename = "photo.png",
                    contentType = "image/png",
                    size = png.size.toLong(),
                )
            val staged = temporary.newFile("overlay-upload.png")
            staged.writeBytes(png)
            api.service.artifacts.cacheUploadedVisual(attachment, staged)
            assertNotNull(
                api.service.artifacts.uploadedPreviewMemoryKey(attachment.attachmentPreviewId()),
            )

            openChecklistOverlay(
                model,
                fixture,
                threadId = CHAT_IN_PROJECT,
                overlay = false,
                awaitLoaded = false,
            )
            awaitMissingPreview(model, fixture.checklist.id)
            assertNotNull(
                api.service.artifacts.uploadedPreviewMemoryKey(attachment.attachmentPreviewId()),
            )
            assertTrue(model.hasText(fixture.summary.id))
            unavailable.value = setOf(CHAT_IN_PROJECT, CHAT_PERSONAL)
            awaitCondition {
                api.service.artifacts.uploadedPreviewMemoryKey(attachment.attachmentPreviewId()) ==
                    null
            }
        }
    }

    @Test
    fun closingOverlayClearsOverlaySaveResultWithoutDisturbingRootPreview() =
        withLoadedSummary { _, model, fixture ->
            openChecklistOverlay(model, fixture, overlay = false)
            model.save(fixture.checklist.id) { ByteArrayOutputStream() }
            awaitCondition {
                model.saveResult.value == (fixture.checklist.id to ArtifactSaveResult.Saved)
            }
            model.previewStore.closeDocumentOverlay()
            assertNull(model.previewStore.documentOverlay)
            assertNull(model.saveResult.value)
            assertTrue(model.hasText(fixture.summary.id))

            // Closing an overlay that viewed the same ID as the root keeps the root preview intact.
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.summary.id,
                openingFocus = "link:self",
                overlay = false,
            )
            model.previewStore.closeDocumentOverlay()
            assertNull(model.previewStore.documentOverlay)
            assertTrue(model.hasText(fixture.summary.id))
        }

    @Test
    fun staleOverlaySelectForVisitDoesNotOverwriteRootOrReplacementOverlay() =
        withLoadedSummary { _, model, fixture ->
            val firstVisit = model.openAndSelectOverlay(fixture.summary.id, fixture.checklist.id)
            val secondVisit = documentVisit(fixture.site.id)
            val first = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit
            assertTrue(model.previewStore.replaceDocumentOverlayVisit(first, secondVisit))
            val second = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit

            // A stale overlay visit must never fall back to root select() and close the active
            // replacement overlay or replace the root preview.
            model.previewStore.selectForVisit(firstVisit, fixture.checklist.id, overlay = true)
            assertEquals(second, model.previewStore.documentOverlay)
            assertTrue(model.hasText(fixture.summary.id))

            model.previewStore.closeDocumentOverlay(second)
            assertNull(model.previewStore.documentOverlay)
            model.previewStore.selectForVisit(secondVisit, fixture.site.id, overlay = true)
            assertNull(model.previewStore.documentOverlay)
            assertEquals(fixture.summary.id, model.previewStore.documentReturn?.artifactId)
            assertTrue(model.hasText(fixture.summary.id))
            // Only the selected root document can open another overlay.
            assertTrue(
                model.previewStore.openDocumentVisit(
                    fixture.summary.id,
                    "link:checklist",
                    firstVisit,
                ),
            )
        }

    @Test
    fun closingRevokedOverlayClearsOverlayRevocationSoReopeningCanRecover() {
        val denyChecklist = AtomicBoolean(true)
        withLoadedSummary(
            markdown = "# Summary",
            configure = { api, fixture ->
                api.interceptCommandPath("/api/artifacts/catalog/${fixture.checklist.id}") {
                    if (denyChecklist.get()) httpStatusResponse(403) else null
                }
            },
        ) { _, model, fixture ->
            openChecklistOverlay(model, fixture, awaitLoaded = false)
            awaitCondition {
                model.preview(fixture.checklist.id)?.problem == ArtifactProblem.Denied
            }

            model.previewStore.closeDocumentOverlay()
            assertNull(model.previewStore.documentOverlay)
            assertNull(model.preview(fixture.checklist.id)?.problem)

            denyChecklist.set(false)
            openChecklistOverlay(model, fixture)
            assertNull(model.preview(fixture.checklist.id)?.problem)
            assertTrue(model.hasText(fixture.summary.id))
        }
    }

    @Test
    fun invalidatingDocumentEvictsCachedDocumentScopedOverlayPreviews() {
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withLoadedSummary(
            markdown = "# Summary",
            unavailable = unavailable,
            sourceChatId = CHAT_PERSONAL,
        ) { _, model, fixture ->
            // Closed document-scoped overlay preview cached in shared `previews` must be evicted
            // when the parent document's chat becomes unavailable.
            val docScope = artifactDocumentImageScope(fixture.summary.id)
            openChecklistOverlay(model, fixture, threadId = docScope)
            model.previewStore.closeDocumentOverlay()
            assertNull(model.previewStore.documentOverlay)
            assertTrue(model.hasText(fixture.checklist.id))

            unavailable.value = setOf(CHAT_PERSONAL)
            awaitCondition {
                model.preview(fixture.summary.id)?.problem == ArtifactProblem.Missing &&
                    model.preview(fixture.checklist.id) == null
            }

            // Open document-scoped overlay must also evict its cached preview on parent eviction.
            resumeWithUnavailable(model, unavailable)
            awaitCondition { model.markdown(fixture.summary.id) != null }
            openChecklistOverlay(model, fixture, threadId = docScope)
            unavailable.value = setOf(CHAT_PERSONAL)
            awaitCondition {
                model.previewStore.documentOverlay == null &&
                    model.preview(fixture.summary.id)?.problem == ArtifactProblem.Missing &&
                    model.preview(fixture.checklist.id) == null
            }
        }
    }

    @Test
    fun documentRevisionChangeAndDirectRevocationEvictCachedDocumentScopedOverlayPreviews() {
        val summaryMarkdown = AtomicReference("# Summary v1")
        val denySummary = AtomicBoolean(false)
        withLoadedSummary(
            markdown = null,
            configure = { api, fixture ->
                api.interceptCommandPath("/artifact-bytes/summary") {
                    MockResponse().setBody(summaryMarkdown.get())
                }
                api.interceptCommandPath("/api/artifacts/catalog/${fixture.summary.id}") {
                    if (denySummary.get()) httpStatusResponse(403) else null
                }
            },
        ) { _, model, fixture ->
            val v1Revision = checkNotNull(model.markdown(fixture.summary.id)).revision
            val docScope = artifactDocumentImageScope(fixture.summary.id)

            // Cache a document-scoped overlay preview, close it, then change the parent revision.
            openChecklistOverlay(model, fixture, threadId = docScope)
            model.previewStore.closeDocumentOverlay()
            assertTrue(model.hasText(fixture.checklist.id))

            summaryMarkdown.set("# Summary v2")
            reactivateWithoutCatalog(model)
            awaitCondition {
                val nextRevision = model.markdown(fixture.summary.id)?.revision
                nextRevision != null &&
                    nextRevision != v1Revision &&
                    model.preview(fixture.checklist.id) == null
            }

            // Reopen a document-scoped overlay, then revoke the parent document directly (403).
            openChecklistOverlay(model, fixture, threadId = docScope)

            denySummary.set(true)
            reactivateWithoutCatalog(model)
            awaitCondition {
                model.previewStore.documentOverlay == null &&
                    model.preview(fixture.summary.id)?.problem == ArtifactProblem.Denied &&
                    model.preview(fixture.checklist.id) == null
            }
        }
    }

    @Test
    fun sameIdOverlayDoesNotOverwriteRootSourceChatForFailClosedEviction() {
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withLoadedSummary(
            markdown = null,
            unavailable = unavailable,
            sourceChatId = CHAT_PERSONAL,
            selectId = { it.checklist.id },
        ) { _, model, fixture ->
            val selfOverlayVisit =
                model.openAndSelectOverlay(
                    fixture.checklist.id,
                    fixture.checklist.id,
                    openingFocus = "link:self",
                    threadId = artifactDocumentImageScope(fixture.checklist.id),
                )
            // Re-selecting with a different overlay scope must also preserve root ownership.
            model.previewStore.selectForVisit(
                selfOverlayVisit,
                fixture.checklist.id,
                sourceChatId = CHAT_IN_PROJECT,
                overlay = true,
            )
            model.previewStore.closeDocumentOverlay()
            assertNull(model.previewStore.documentOverlay)

            unavailable.value = setOf(CHAT_PERSONAL)
            awaitMissingPreview(model, fixture.checklist.id)
        }
    }

    @Test
    fun replacingDocumentResourceWhileOverlayOpenEvictsDocumentScopedCache() {
        val summaryMarkdown = AtomicReference("# Summary v1")
        val replaceResource = AtomicBoolean(false)
        val replacedFileId = AtomicBoolean(false)
        withLoadedSummary(
            markdown = null,
            configure = { api, fixture ->
                val previous = api.commandResponse
                api.interceptCommandPath("/artifact-bytes/summary") {
                    MockResponse().setBody(summaryMarkdown.get())
                }
                api.interceptCommandPath("/api/artifacts/catalog/${fixture.summary.id}") {
                    val response = previous(it)
                    if (replaceResource.get() && response != null) {
                        val original = checkNotNull(response.getBody()).readUtf8()
                        val updated =
                            original.replace(
                                "\"file\":{\"id\":\"${fixture.summary.id}\"",
                                "\"file\":{\"id\":\"10000000-1000-4000-8000-000000000099\"",
                            )
                        replacedFileId.set(updated != original)
                        response.setBody(updated)
                    } else response
                }
            },
        ) { _, model, fixture ->
            val v1Revision = checkNotNull(model.markdown(fixture.summary.id)).revision
            openChecklistOverlay(
                model,
                fixture,
                threadId = artifactDocumentImageScope(fixture.summary.id),
            )

            // Replace the opener's underlying resource while its document-scoped overlay is open.
            replaceResource.set(true)
            summaryMarkdown.set("# Summary v2")
            reactivateWithoutCatalog(model)
            awaitCondition {
                val nextRevision = model.markdown(fixture.summary.id)?.revision
                nextRevision != null &&
                    nextRevision != v1Revision &&
                    model.previewStore.documentOverlay == null &&
                    model.preview(fixture.checklist.id) == null
            }
            assertTrue(replacedFileId.get())
        }
    }

    @Test
    fun selectingOverlayInUnavailableChatEvictsPreviouslyCachedPreview() {
        val unavailable = MutableStateFlow(setOf(CHAT_IN_PROJECT))
        withLoadedSummary(
            markdown = "# Summary",
            unavailable = unavailable,
            sourceChatId = CHAT_PERSONAL,
        ) { _, model, fixture ->
            // Cache checklist in shared `previews` via a healthy chat while CHAT_IN_PROJECT is
            // already unavailable, then close the overlay.
            openChecklistOverlay(model, fixture, threadId = CHAT_PERSONAL)
            model.previewStore.closeDocumentOverlay()
            assertTrue(model.hasText(fixture.checklist.id))

            // Re-selecting checklist inside an unavailable chat must fail closed instead of
            // returning the stale cached preview.
            openChecklistOverlay(model, fixture, threadId = CHAT_IN_PROJECT, awaitLoaded = false)
            awaitMissingPreview(model, fixture.checklist.id)
            assertTrue(model.hasText(fixture.summary.id))

            resumeWithUnavailable(model, unavailable)
            awaitCondition { model.hasText(fixture.checklist.id) }
        }
    }

    @Test
    fun selectingOverlayImageAsRootDoesNotReuseCancelledOverlayPinOrScope() {
        val gateRootDetail = AtomicBoolean(false)
        val releaseRootDetail = CountDownLatch(1)
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withLoadedSummary(
            markdown = null,
            unavailable = unavailable,
            sourceChatId = CHAT_PERSONAL,
            query = ArtifactQuery(chatThreadId = CHAT_PERSONAL),
            configure = { api, fixture ->
                api.interceptCommandPath("/api/artifacts/catalog/${fixture.image.id}") {
                    if (gateRootDetail.get()) {
                        check(releaseRootDetail.await(10, TimeUnit.SECONDS))
                    }
                    null
                }
            },
        ) { _, model, fixture ->
            fun originalImage() =
                model.preview(fixture.image.id)?.content as? ArtifactContent.OriginalImage
            val imageItem =
                ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null)
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.image.id,
                openingFocus = "img:avatar",
                threadId = CHAT_IN_PROJECT,
                item = imageItem,
            )
            awaitCondition { originalImage() != null }
            val overlayContent = checkNotNull(originalImage())

            releaseLatches(releaseRootDetail) {
                gateRootDetail.set(true)
                model.select(fixture.image.id)
                runCurrent()

                assertNull(model.previewStore.documentOverlay)
                assertNull(originalImage())
                awaitCondition { overlayContent.source.pin()?.also { it.close() } == null }
            }
            awaitCondition { originalImage()?.let { it.source !== overlayContent.source } == true }
            val rootContent = checkNotNull(originalImage())
            assertNotSame(overlayContent.source, rootContent.source)

            // Evicting the former overlay chat must not evict root's CHAT_PERSONAL preview.
            unavailable.value = setOf(CHAT_IN_PROJECT)
            awaitCondition {
                model
                    .observeCatalog(ArtifactQuery(chatThreadId = CHAT_IN_PROJECT))
                    .value
                    .failedRead == ArtifactCatalogFailure.ChatUnavailable
            }
            assertSame(rootContent, model.preview(fixture.image.id)?.content)
        }
    }
}
