package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.InlineImageFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationLink
import android.os.Looper
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class ArtifactDocumentOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun documentVisit(id: String, threadId: String? = null): ArtifactPreviewVisit =
        ArtifactPreviewVisit(
            threadId,
            listOf(
                ArtifactPreviewEntry(id, id, item = ArtifactItem(id, id, ArtifactKind.File, null)),
            ),
            0,
        )

    private fun withLoadedSummary(
        markdown: String = "~~~kotlin\n${(1..16).joinToString("\n") { "val item$it = $it" }}\n~~~",
        block: (ArtifactCatalogModel, ArtifactApiFixture) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse().setBody(markdown)
                } else previous(request)
            }
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }
            block(model, fixture)
        }
    }

    @Test
    fun replaceOverlayKeepsOriginalOpenerAndClosingRestoresFocus() {
        withLoadedSummary { model, fixture ->
            compose.runOnUiThread {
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
        }
    }

    @Test
    fun reconcileClearsOverlayAndReturnOnRevisionChangeButKeepsSameRevision() {
        withLoadedSummary { model, fixture ->
            compose.runOnUiThread {
                val doc =
                    checkNotNull(
                        (model.observePreview(fixture.summary.id).value?.content
                                as? ArtifactContent.Text)
                            ?.markdown,
                    )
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
                assertNotNull(codeReturn?.codeVisit)
                assertEquals(42, codeReturn?.codeVisit?.previewOffsetPx)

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
        }
    }

    @Test
    fun selectingSameRootKeepsOverlayAndSelectingAnotherRootClearsOverlayAndReturn() {
        withLoadedSummary { model, fixture ->
            compose.runOnUiThread {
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
        }
    }

    @Test
    fun overlayDocumentActionsStayTerminalAndReplaceSingleOverlayInPlace() {
        withLoadedSummary { model, fixture ->
            val checklistVisit = documentVisit(fixture.checklist.id)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        checklistVisit,
                    ),
                )
                model.previewStore.selectForVisit(checklistVisit, fixture.checklist.id)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.checklist.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }
            // Root document preview stays alive in the shared model while the overlay is open.
            assertTrue(
                model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
            )
            val checklistDoc =
                checkNotNull(
                    (model.observePreview(fixture.checklist.id).value?.content
                            as? ArtifactContent.Text)
                        ?.markdown,
                )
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
                            export =
                                ArtifactExportControls(
                                    enabled = false,
                                    sharing = false,
                                    snackbar = SnackbarHostState(),
                                    result = null,
                                    save = {},
                                    share = null,
                                    onLinkCopyFeedback = { feedback += it },
                                    onBrowserLaunchFailure = {},
                                    leavePreview = {},
                                ),
                            threads =
                                listOf(
                                    ConfirmedChat(
                                        id = "chat-1",
                                        title = "Chat 1",
                                        sortAt = "2026-01-01T00:00:00Z",
                                        createdAt = "2026-01-01T00:00:00Z",
                                        updatedAt = "2026-01-01T00:00:00Z",
                                        pinnedAt = null,
                                        archived = false,
                                        renamedAt = null,
                                    ),
                                ),
                            onSource = { sourceOpened = true },
                            active = true,
                            allowDocumentOverlay = false,
                            onReplaceDocumentVisit = { nextVisit, expanded ->
                                model.previewStore.replaceDocumentOverlayVisit(
                                    firstOverlay,
                                    nextVisit,
                                    expanded,
                                )
                            },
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
                assertTrue(
                    model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
                )
            }
        }
    }

    @Test
    fun passiveMarkdownPreviewDisablesInlineImageActionsAndLinkNavigation() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val images = InlineImageFixture(api).apply { install(earlier = false) }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse()
                        .setBody(
                            "![Launch measurement](/artifacts/${images.readyReference})\n\n" +
                                "[Checklist](/artifacts/checklist1.md)",
                        )
                } else previous(request)
            }
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }
            val preview = checkNotNull(model.observePreview(fixture.summary.id).value)
            val markdown = checkNotNull((preview.content as? ArtifactContent.Text)?.markdown)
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
                                    export =
                                        ArtifactExportControls(
                                            enabled = false,
                                            sharing = false,
                                            snackbar = SnackbarHostState(),
                                            result = null,
                                            save = {},
                                            share = null,
                                            onLinkCopyFeedback = {},
                                            onBrowserLaunchFailure = {},
                                            leavePreview = {},
                                        ),
                                    threads = emptyList(),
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
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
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
    fun unavailableChatClearsOverlayAndReturnAndFailsClosedInsideOverlayModel() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse()
                        .setBody(
                            "~~~kotlin\n${(1..16).joinToString("\n") { "val item$it = $it" }}\n~~~",
                        )
                } else previous(request)
            }
            val unavailable = MutableStateFlow<Set<String>>(emptySet())
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(
                                api.service.artifacts,
                                unavailableThreads = unavailable,
                                sessionFailure = {},
                            )
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id, sourceChatId = CHAT_PERSONAL)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }

            val target = ConversationCodeTarget(fixture.summary.id, 0, "0")
            compose.runOnUiThread {
                assertTrue(model.previewStore.openDocumentFullCode(fixture.summary.id, target, 12))
                assertNotNull(model.previewStore.documentOverlay)
                unavailable.value = setOf(CHAT_PERSONAL)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.previewStore.documentOverlay == null &&
                    model.observePreview(fixture.summary.id).value?.problem ==
                        ArtifactProblem.Missing
            }
            assertNull(model.previewStore.documentReturn)

            compose.runOnUiThread {
                unavailable.value = emptySet()
                shadowOf(Looper.getMainLooper()).idle()
                model.pause()
                model.resume()
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }
            compose.runOnUiThread {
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
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.previewStore.documentReturn == null
            }

            // Shared-model overlay tracks unavailable threads immediately and recovers cleanly.
            compose.runOnUiThread {
                unavailable.value = setOf(CHAT_IN_PROJECT)
                shadowOf(Looper.getMainLooper()).idle()
                model.pause()
                model.resume()
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }
            val overlayVisit = documentVisit(fixture.checklist.id, threadId = CHAT_IN_PROJECT)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        overlayVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    overlayVisit,
                    fixture.checklist.id,
                    sourceChatId = CHAT_IN_PROJECT,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.problem == ArtifactProblem.Missing
            }
            assertNull(model.observePreview(fixture.checklist.id).value?.content)

            compose.runOnUiThread {
                unavailable.value = emptySet()
                shadowOf(Looper.getMainLooper()).idle()
                model.pause()
                model.resume()
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }

            compose.runOnUiThread { unavailable.value = setOf(CHAT_IN_PROJECT) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val preview = model.observePreview(fixture.checklist.id).value
                preview?.problem == ArtifactProblem.Missing && preview.content == null
            }
            val rootPreview = model.observePreview(fixture.summary.id).value
            assertTrue(rootPreview?.content is ArtifactContent.Text)
        }
    }

    @Test
    fun documentOverlayPreservesActiveUploadedVisualPreviewsWhenAnotherChatIsUnavailable() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse().setBody("# Summary")
                } else previous(request)
            }
            val unavailable = MutableStateFlow(setOf(CHAT_IN_PROJECT))
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(
                                api.service.artifacts,
                                unavailableThreads = unavailable,
                                sessionFailure = {},
                            )
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id, sourceChatId = CHAT_PERSONAL)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }

            val png =
                Base64.decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                    Base64.DEFAULT,
                )
            val attachment =
                ChatAttachmentReference(
                    id = "uploaded-active-chat-img",
                    filename = "photo.png",
                    contentType = "image/png",
                    size = png.size.toLong(),
                )
            val staged = File.createTempFile("overlay-upload-", ".png", compose.activity.cacheDir)
            try {
                staged.writeBytes(png)
                runBlocking { api.service.artifacts.cacheUploadedVisual(attachment, staged) }
                assertNotNull(
                    api.service.artifacts.uploadedPreviewMemoryKey(
                        attachment.attachmentPreviewId(),
                    ),
                )

                val overlayVisit = documentVisit(fixture.checklist.id, threadId = CHAT_IN_PROJECT)
                compose.runOnUiThread {
                    assertTrue(
                        model.previewStore.openDocumentVisit(
                            fixture.summary.id,
                            "link:checklist",
                            overlayVisit,
                        ),
                    )
                    model.previewStore.selectForVisit(
                        overlayVisit,
                        fixture.checklist.id,
                        sourceChatId = CHAT_IN_PROJECT,
                    )
                }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    model.observePreview(fixture.checklist.id).value?.problem ==
                        ArtifactProblem.Missing
                }
                assertNotNull(
                    api.service.artifacts.uploadedPreviewMemoryKey(
                        attachment.attachmentPreviewId(),
                    ),
                )
                assertTrue(
                    model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
                )
                compose.runOnUiThread {
                    unavailable.value = setOf(CHAT_IN_PROJECT, CHAT_PERSONAL)
                }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    api.service.artifacts.uploadedPreviewMemoryKey(
                        attachment.attachmentPreviewId(),
                    ) == null
                }
            } finally {
                staged.delete()
            }
        }
    }

    @Test
    fun closingOverlayClearsOverlaySaveResultWithoutDisturbingRootPreview() {
        withLoadedSummary { model, fixture ->
            val checklistVisit = documentVisit(fixture.checklist.id)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        checklistVisit,
                    ),
                )
                model.previewStore.selectForVisit(checklistVisit, fixture.checklist.id)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }
            compose.runOnUiThread {
                model.save(fixture.checklist.id) { ByteArrayOutputStream() }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.saveResult.value == (fixture.checklist.id to ArtifactSaveResult.Saved)
            }
            compose.runOnUiThread { model.previewStore.closeDocumentOverlay() }
            assertNull(model.previewStore.documentOverlay)
            assertNull(model.saveResult.value)
            assertTrue(
                model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
            )

            // Closing an overlay that viewed the same ID as the root keeps the root preview intact.
            val sameIdVisit = documentVisit(fixture.summary.id)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:self",
                        sameIdVisit,
                    ),
                )
                model.previewStore.selectForVisit(sameIdVisit, fixture.summary.id)
                model.previewStore.closeDocumentOverlay()
            }
            assertNull(model.previewStore.documentOverlay)
            assertTrue(
                model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
            )
        }
    }

    @Test
    fun staleOverlaySelectForVisitDoesNotOverwriteRootOrReplacementOverlay() {
        withLoadedSummary { model, fixture ->
            val firstVisit = documentVisit(fixture.checklist.id)
            val secondVisit = documentVisit(fixture.site.id)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        firstVisit,
                    ),
                )
                model.previewStore.selectForVisit(firstVisit, fixture.checklist.id, overlay = true)
                val first = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit
                assertTrue(model.previewStore.replaceDocumentOverlayVisit(first, secondVisit))
                val second = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit

                // A stale overlay visit must never fall back to root select() and close the active
                // replacement overlay or replace the root preview.
                model.previewStore.selectForVisit(firstVisit, fixture.checklist.id, overlay = true)
                assertEquals(second, model.previewStore.documentOverlay)
                assertTrue(
                    model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
                )

                model.previewStore.closeDocumentOverlay(second)
                assertNull(model.previewStore.documentOverlay)
                model.previewStore.selectForVisit(secondVisit, fixture.site.id, overlay = true)
                assertNull(model.previewStore.documentOverlay)
                assertEquals(fixture.summary.id, model.previewStore.documentReturn?.artifactId)
                assertTrue(
                    model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
                )
                // Only the selected root document can open another overlay.
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        firstVisit,
                    ),
                )
            }
        }
    }

    @Test
    fun closingRevokedOverlayClearsOverlayRevocationSoReopeningCanRecover() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val denyChecklist = AtomicBoolean(true)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/summary" -> MockResponse().setBody("# Summary")
                    "/api/artifacts/catalog/${fixture.checklist.id}" ->
                        if (denyChecklist.get()) MockResponse().setResponseCode(403)
                        else previous(request)
                    else -> previous(request)
                }
            }
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }

            val firstVisit = documentVisit(fixture.checklist.id)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        firstVisit,
                    ),
                )
                model.previewStore.selectForVisit(firstVisit, fixture.checklist.id, overlay = true)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.problem ==
                    ArtifactProblem.Denied
            }

            compose.runOnUiThread { model.previewStore.closeDocumentOverlay() }
            assertNull(model.previewStore.documentOverlay)
            assertNull(model.observePreview(fixture.checklist.id).value?.problem)

            denyChecklist.set(false)
            val reopenedVisit = documentVisit(fixture.checklist.id)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        reopenedVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    reopenedVisit,
                    fixture.checklist.id,
                    overlay = true,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }
            assertNull(model.observePreview(fixture.checklist.id).value?.problem)
            assertTrue(
                model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
            )
        }
    }

    @Test
    fun invalidatingDocumentEvictsCachedDocumentScopedOverlayPreviews() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse().setBody("# Summary")
                } else previous(request)
            }
            val unavailable = MutableStateFlow<Set<String>>(emptySet())
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(
                                api.service.artifacts,
                                unavailableThreads = unavailable,
                                sessionFailure = {},
                            )
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id, sourceChatId = CHAT_PERSONAL)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }

            // Closed document-scoped overlay preview cached in shared `previews` must be evicted
            // when the parent document's chat becomes unavailable.
            val scopedVisit =
                documentVisit(
                    fixture.checklist.id,
                    threadId = artifactDocumentImageScope(fixture.summary.id),
                )
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        scopedVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    scopedVisit,
                    fixture.checklist.id,
                    sourceChatId = scopedVisit.threadId,
                    overlay = true,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }
            compose.runOnUiThread { model.previewStore.closeDocumentOverlay() }
            assertNull(model.previewStore.documentOverlay)
            assertTrue(
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text,
            )

            compose.runOnUiThread { unavailable.value = setOf(CHAT_PERSONAL) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.summary.id).value?.problem ==
                    ArtifactProblem.Missing &&
                    model.observePreview(fixture.checklist.id).value == null
            }

            // Open document-scoped overlay must also evict its cached preview on parent eviction.
            compose.runOnUiThread {
                unavailable.value = emptySet()
                shadowOf(Looper.getMainLooper()).idle()
                model.pause()
                model.resume()
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }
            val openScopedVisit =
                documentVisit(
                    fixture.checklist.id,
                    threadId = artifactDocumentImageScope(fixture.summary.id),
                )
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        openScopedVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    openScopedVisit,
                    fixture.checklist.id,
                    sourceChatId = openScopedVisit.threadId,
                    overlay = true,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }
            compose.runOnUiThread { unavailable.value = setOf(CHAT_PERSONAL) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.previewStore.documentOverlay == null &&
                    model.observePreview(fixture.summary.id).value?.problem ==
                        ArtifactProblem.Missing &&
                    model.observePreview(fixture.checklist.id).value == null
            }
        }
    }

    @Test
    fun documentRevisionChangeAndDirectRevocationEvictCachedDocumentScopedOverlayPreviews() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val summaryMarkdown = AtomicReference("# Summary v1")
            val denySummary = AtomicBoolean(false)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/summary" -> MockResponse().setBody(summaryMarkdown.get())
                    "/api/artifacts/catalog/${fixture.summary.id}" ->
                        if (denySummary.get()) MockResponse().setResponseCode(403)
                        else previous(request)
                    else -> previous(request)
                }
            }
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }
            val v1Revision =
                checkNotNull(
                        (model.observePreview(fixture.summary.id).value?.content
                                as? ArtifactContent.Text)
                            ?.markdown,
                    )
                    .revision

            // Cache a document-scoped overlay preview, close it, then change the parent revision.
            val firstScopedVisit =
                documentVisit(
                    fixture.checklist.id,
                    threadId = artifactDocumentImageScope(fixture.summary.id),
                )
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        firstScopedVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    firstScopedVisit,
                    fixture.checklist.id,
                    sourceChatId = firstScopedVisit.threadId,
                    overlay = true,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }
            compose.runOnUiThread { model.previewStore.closeDocumentOverlay() }
            assertTrue(
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text,
            )

            summaryMarkdown.set("# Summary v2")
            compose.runOnUiThread {
                model.setActive(false)
                model.setActive(true, showCatalog = false)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val nextRevision =
                    (model.observePreview(fixture.summary.id).value?.content
                            as? ArtifactContent.Text)
                        ?.markdown
                        ?.revision
                nextRevision != null &&
                    nextRevision != v1Revision &&
                    model.observePreview(fixture.checklist.id).value == null
            }

            // Reopen a document-scoped overlay, then revoke the parent document directly (403).
            val secondScopedVisit =
                documentVisit(
                    fixture.checklist.id,
                    threadId = artifactDocumentImageScope(fixture.summary.id),
                )
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        secondScopedVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    secondScopedVisit,
                    fixture.checklist.id,
                    sourceChatId = secondScopedVisit.threadId,
                    overlay = true,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }

            denySummary.set(true)
            compose.runOnUiThread {
                model.setActive(false)
                model.setActive(true, showCatalog = false)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.previewStore.documentOverlay == null &&
                    model.observePreview(fixture.summary.id).value?.problem ==
                        ArtifactProblem.Denied &&
                    model.observePreview(fixture.checklist.id).value == null
            }
        }
    }

    @Test
    fun sameIdOverlayDoesNotOverwriteRootSourceChatForFailClosedEviction() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val unavailable = MutableStateFlow<Set<String>>(emptySet())
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(
                                api.service.artifacts,
                                unavailableThreads = unavailable,
                                sessionFailure = {},
                            )
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.checklist.id, sourceChatId = CHAT_PERSONAL)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.checklist.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }

            val selfOverlayVisit =
                documentVisit(
                    fixture.checklist.id,
                    threadId = artifactDocumentImageScope(fixture.checklist.id),
                )
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.checklist.id,
                        "link:self",
                        selfOverlayVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    selfOverlayVisit,
                    fixture.checklist.id,
                    sourceChatId = selfOverlayVisit.threadId,
                    overlay = true,
                )
                // Re-selecting with a different overlay scope must also preserve root ownership.
                model.previewStore.selectForVisit(
                    selfOverlayVisit,
                    fixture.checklist.id,
                    sourceChatId = CHAT_IN_PROJECT,
                    overlay = true,
                )
                model.previewStore.closeDocumentOverlay()
            }
            assertNull(model.previewStore.documentOverlay)

            compose.runOnUiThread { unavailable.value = setOf(CHAT_PERSONAL) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val preview = model.observePreview(fixture.checklist.id).value
                preview?.problem == ArtifactProblem.Missing && preview.content == null
            }
        }
    }

    @Test
    fun replacingDocumentResourceWhileOverlayOpenEvictsDocumentScopedCache() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val summaryMarkdown = AtomicReference("# Summary v1")
            val replaceResource = AtomicBoolean(false)
            val replacedFileId = AtomicBoolean(false)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/summary" -> MockResponse().setBody(summaryMarkdown.get())
                    "/api/artifacts/catalog/${fixture.summary.id}" -> {
                        val response = previous(request)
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
                    else -> previous(request)
                }
            }
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }
            val v1Revision =
                checkNotNull(
                        (model.observePreview(fixture.summary.id).value?.content
                                as? ArtifactContent.Text)
                            ?.markdown,
                    )
                    .revision

            val scopedVisit =
                documentVisit(
                    fixture.checklist.id,
                    threadId = artifactDocumentImageScope(fixture.summary.id),
                )
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        scopedVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    scopedVisit,
                    fixture.checklist.id,
                    sourceChatId = scopedVisit.threadId,
                    overlay = true,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }

            // Replace the opener's underlying resource while its document-scoped overlay is open.
            replaceResource.set(true)
            summaryMarkdown.set("# Summary v2")
            compose.runOnUiThread {
                model.setActive(false)
                model.setActive(true, showCatalog = false)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val nextRevision =
                    (model.observePreview(fixture.summary.id).value?.content
                            as? ArtifactContent.Text)
                        ?.markdown
                        ?.revision
                nextRevision != null &&
                    nextRevision != v1Revision &&
                    model.previewStore.documentOverlay == null &&
                    model.observePreview(fixture.checklist.id).value == null
            }
            assertTrue(replacedFileId.get())
        }
    }

    @Test
    fun selectingOverlayInUnavailableChatEvictsPreviouslyCachedPreview() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse().setBody("# Summary")
                } else previous(request)
            }
            val unavailable = MutableStateFlow(setOf(CHAT_IN_PROJECT))
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(
                                api.service.artifacts,
                                unavailableThreads = unavailable,
                                sessionFailure = {},
                            )
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id, sourceChatId = CHAT_PERSONAL)
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown != null
            }

            // Cache checklist in shared `previews` via a healthy chat while CHAT_IN_PROJECT is
            // already unavailable, then close the overlay.
            val healthyVisit = documentVisit(fixture.checklist.id, threadId = CHAT_PERSONAL)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        healthyVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    healthyVisit,
                    fixture.checklist.id,
                    sourceChatId = CHAT_PERSONAL,
                    overlay = true,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }
            compose.runOnUiThread { model.previewStore.closeDocumentOverlay() }
            assertTrue(
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text,
            )

            // Re-selecting checklist inside an unavailable chat must fail closed instead of
            // returning the stale cached preview.
            val blockedVisit = documentVisit(fixture.checklist.id, threadId = CHAT_IN_PROJECT)
            compose.runOnUiThread {
                assertTrue(
                    model.previewStore.openDocumentVisit(
                        fixture.summary.id,
                        "link:checklist",
                        blockedVisit,
                    ),
                )
                model.previewStore.selectForVisit(
                    blockedVisit,
                    fixture.checklist.id,
                    sourceChatId = CHAT_IN_PROJECT,
                    overlay = true,
                )
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val preview = model.observePreview(fixture.checklist.id).value
                preview?.problem == ArtifactProblem.Missing && preview.content == null
            }
            assertTrue(
                model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text,
            )

            compose.runOnUiThread {
                unavailable.value = emptySet()
                shadowOf(Looper.getMainLooper()).idle()
                model.pause()
                model.resume()
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }
        }
    }

    @Test
    fun selectingOverlayImageAsRootDoesNotReuseCancelledOverlayPinOrScope() {
        val gateRootDetail = AtomicBoolean(false)
        val releaseRootDetail = CountDownLatch(1)
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/artifacts/catalog/${fixture.image.id}" && gateRootDetail.get()
                    ) {
                        check(releaseRootDetail.await(10, TimeUnit.SECONDS))
                    }
                    previous(request)
                }
                val unavailable = MutableStateFlow<Set<String>>(emptySet())
                val model = compose.runOnUiThread {
                    ViewModelProvider(
                        compose.activity,
                        viewModelFactory {
                            initializer {
                                ArtifactCatalogModel(
                                    api.service.artifacts,
                                    unavailableThreads = unavailable,
                                    sessionFailure = {},
                                )
                            }
                        },
                    )[ArtifactCatalogModel::class.java]
                }
                compose.runOnUiThread {
                    model.setActive(true, ArtifactQuery(chatThreadId = CHAT_PERSONAL))
                    model.select(fixture.summary.id, sourceChatId = CHAT_PERSONAL)
                }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    (model.observePreview(fixture.summary.id).value?.content
                            as? ArtifactContent.Text)
                        ?.markdown != null
                }

                val imageItem =
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null)
                val overlayVisit =
                    ArtifactPreviewVisit(
                        threadId = CHAT_IN_PROJECT,
                        entries =
                            listOf(
                                ArtifactPreviewEntry(
                                    fixture.image.id,
                                    fixture.image.title,
                                    item = imageItem,
                                ),
                            ),
                        start = 0,
                    )
                compose.runOnUiThread {
                    assertTrue(
                        model.previewStore.openDocumentVisit(
                            fixture.summary.id,
                            "img:avatar",
                            overlayVisit,
                        ),
                    )
                    model.previewStore.selectForVisit(
                        overlayVisit,
                        fixture.image.id,
                        item = imageItem,
                        sourceChatId = CHAT_IN_PROJECT,
                        overlay = true,
                    )
                }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    model.observePreview(fixture.image.id).value?.content is
                        ArtifactContent.OriginalImage
                }
                val overlayContent =
                    checkNotNull(
                        model.observePreview(fixture.image.id).value?.content
                            as? ArtifactContent.OriginalImage,
                    )

                gateRootDetail.set(true)
                compose.runOnUiThread { model.select(fixture.image.id) }
                compose.waitForIdle()
                shadowOf(Looper.getMainLooper()).idle()

                assertNull(model.previewStore.documentOverlay)
                assertFalse(
                    model.observePreview(fixture.image.id).value?.content
                        is ArtifactContent.OriginalImage,
                )
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    overlayContent.source.pin()?.also { it.close() } == null
                }

                releaseRootDetail.countDown()
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val content =
                        model.observePreview(fixture.image.id).value?.content
                            as? ArtifactContent.OriginalImage
                    content != null && content.source !== overlayContent.source
                }
                val rootContent =
                    checkNotNull(
                        model.observePreview(fixture.image.id).value?.content
                            as? ArtifactContent.OriginalImage,
                    )
                assertNotSame(overlayContent.source, rootContent.source)

                // Evicting the former overlay chat must not evict root's CHAT_PERSONAL preview.
                compose.runOnUiThread { unavailable.value = setOf(CHAT_IN_PROJECT) }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    model
                        .observeCatalog(ArtifactQuery(chatThreadId = CHAT_IN_PROJECT))
                        .value
                        .failedRead == ArtifactCatalogFailure.ChatUnavailable
                }
                assertSame(rootContent, model.observePreview(fixture.image.id).value?.content)
            }
        } finally {
            releaseRootDetail.countDown()
        }
    }
}
