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

    private fun createModel(
        api: ChatListApiFixture,
        unavailable: MutableStateFlow<Set<String>>? = null,
    ): ArtifactCatalogModel = compose.runOnUiThread {
        ViewModelProvider(
            compose.activity,
            viewModelFactory {
                initializer {
                    if (unavailable != null) {
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailable,
                            sessionFailure = {},
                        )
                    } else {
                        ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                    }
                }
            },
        )[ArtifactCatalogModel::class.java]
    }

    private fun waitOnMain(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun ArtifactCatalogModel.preview(id: String) = observePreview(id).value

    private fun ArtifactCatalogModel.hasText(id: String): Boolean =
        preview(id)?.content is ArtifactContent.Text

    private fun ArtifactCatalogModel.markdown(id: String) =
        (preview(id)?.content as? ArtifactContent.Text)?.markdown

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
        compose.runOnUiThread {
            assertTrue(previewStore.openDocumentVisit(openerId, openingFocus, visit))
            previewStore.selectForVisit(
                visit,
                targetId,
                item = item,
                sourceChatId = sourceChatId,
                overlay = overlay,
            )
        }
        return visit
    }

    private fun ArtifactCatalogModel.resumeWithUnavailable(
        unavailable: MutableStateFlow<Set<String>>,
        ids: Set<String> = emptySet(),
    ) {
        compose.runOnUiThread {
            unavailable.value = ids
            shadowOf(Looper.getMainLooper()).idle()
            pause()
            resume()
        }
    }

    private fun ArtifactCatalogModel.reactivateWithoutCatalog() {
        compose.runOnUiThread {
            setActive(false)
            setActive(true, showCatalog = false)
        }
    }

    private fun ArtifactCatalogModel.closeOverlay() {
        compose.runOnUiThread { previewStore.closeDocumentOverlay() }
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
        markdown: String? = "~~~kotlin\n${(1..16).joinToString("\n") { "val item$it = $it" }}\n~~~",
        unavailable: MutableStateFlow<Set<String>>? = null,
        sourceChatId: String? = null,
        query: ArtifactQuery? = null,
        selectId: (ArtifactApiFixture) -> String = { it.summary.id },
        configure: (ChatListApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
        block: ChatListApiFixture.(ArtifactCatalogModel, ArtifactApiFixture) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            if (markdown != null) {
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                        MockResponse().setBody(markdown)
                    } else previous(request)
                }
            }
            configure(api, fixture)
            val targetId = selectId(fixture)
            val model = createModel(api, unavailable)
            compose.runOnUiThread {
                if (query != null) {
                    model.setActive(true, query)
                } else {
                    model.setActive(true, showCatalog = false)
                }
                if (sourceChatId != null) {
                    model.select(targetId, sourceChatId = sourceChatId)
                } else {
                    model.select(targetId)
                }
            }
            waitOnMain { model.markdown(targetId) != null }
            api.block(model, fixture)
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
            model.openAndSelectOverlay(fixture.summary.id, fixture.checklist.id, overlay = false)
            waitOnMain { model.markdown(fixture.checklist.id) != null }
            // Root document preview stays alive in the shared model while the overlay is open.
            assertTrue(model.hasText(fixture.summary.id))
            val checklistDoc = checkNotNull(model.markdown(fixture.checklist.id))
            val firstOverlay = model.previewStore.documentOverlay as ArtifactDocumentOverlay.Visit
            val feedback = mutableListOf<CopyFeedbackNotice>()
            var sourceOpened = false
            var captured: ChatArtifactDocumentActions? = null
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    captured =
                        rememberDocumentActions(
                            model = model,
                            id = fixture.checklist.id,
                            revision = checklistDoc.revision,
                            expanded = false,
                            export = testExportControls { feedback += it },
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
                assertTrue(model.hasText(fixture.summary.id))
            }
        }
    }

    @Test
    fun passiveMarkdownPreviewDisablesInlineImageActionsAndLinkNavigation() {
        withLoadedSummary(
            markdown = null,
            configure = { api, _ ->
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
    fun unavailableChatClearsOverlayAndReturnAndFailsClosedInsideOverlayModel() {
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withLoadedSummary(
            unavailable = unavailable,
            sourceChatId = CHAT_PERSONAL,
        ) { model, fixture ->
            val target = ConversationCodeTarget(fixture.summary.id, 0, "0")
            compose.runOnUiThread {
                assertTrue(model.previewStore.openDocumentFullCode(fixture.summary.id, target, 12))
                assertNotNull(model.previewStore.documentOverlay)
                unavailable.value = setOf(CHAT_PERSONAL)
            }
            waitOnMain {
                model.previewStore.documentOverlay == null &&
                    model.preview(fixture.summary.id)?.problem == ArtifactProblem.Missing
            }
            assertNull(model.previewStore.documentReturn)

            model.resumeWithUnavailable(unavailable)
            waitOnMain { model.markdown(fixture.summary.id) != null }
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
            waitOnMain { model.previewStore.documentReturn == null }

            // Shared-model overlay tracks unavailable threads immediately and recovers cleanly.
            model.resumeWithUnavailable(unavailable, setOf(CHAT_IN_PROJECT))
            waitOnMain { model.markdown(fixture.summary.id) != null }
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = CHAT_IN_PROJECT,
                overlay = false,
            )
            waitOnMain { model.preview(fixture.checklist.id)?.problem == ArtifactProblem.Missing }
            assertNull(model.preview(fixture.checklist.id)?.content)

            model.resumeWithUnavailable(unavailable)
            waitOnMain { model.hasText(fixture.checklist.id) }

            compose.runOnUiThread { unavailable.value = setOf(CHAT_IN_PROJECT) }
            waitOnMain {
                val preview = model.preview(fixture.checklist.id)
                preview?.problem == ArtifactProblem.Missing && preview.content == null
            }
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
        ) { model, fixture ->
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
                runBlocking { service.artifacts.cacheUploadedVisual(attachment, staged) }
                assertNotNull(
                    service.artifacts.uploadedPreviewMemoryKey(attachment.attachmentPreviewId()),
                )

                model.openAndSelectOverlay(
                    fixture.summary.id,
                    fixture.checklist.id,
                    threadId = CHAT_IN_PROJECT,
                    overlay = false,
                )
                waitOnMain {
                    model.preview(fixture.checklist.id)?.problem == ArtifactProblem.Missing
                }
                assertNotNull(
                    service.artifacts.uploadedPreviewMemoryKey(attachment.attachmentPreviewId()),
                )
                assertTrue(model.hasText(fixture.summary.id))
                compose.runOnUiThread {
                    unavailable.value = setOf(CHAT_IN_PROJECT, CHAT_PERSONAL)
                }
                waitOnMain {
                    service.artifacts.uploadedPreviewMemoryKey(attachment.attachmentPreviewId()) ==
                        null
                }
            } finally {
                staged.delete()
            }
        }
    }

    @Test
    fun closingOverlayClearsOverlaySaveResultWithoutDisturbingRootPreview() {
        withLoadedSummary { model, fixture ->
            model.openAndSelectOverlay(fixture.summary.id, fixture.checklist.id, overlay = false)
            waitOnMain { model.hasText(fixture.checklist.id) }
            compose.runOnUiThread { model.save(fixture.checklist.id) { ByteArrayOutputStream() } }
            waitOnMain {
                model.saveResult.value == (fixture.checklist.id to ArtifactSaveResult.Saved)
            }
            model.closeOverlay()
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
            model.closeOverlay()
            assertNull(model.previewStore.documentOverlay)
            assertTrue(model.hasText(fixture.summary.id))
        }
    }

    @Test
    fun staleOverlaySelectForVisitDoesNotOverwriteRootOrReplacementOverlay() {
        withLoadedSummary { model, fixture ->
            val firstVisit = model.openAndSelectOverlay(fixture.summary.id, fixture.checklist.id)
            val secondVisit = documentVisit(fixture.site.id)
            compose.runOnUiThread {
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
        }
    }

    @Test
    fun closingRevokedOverlayClearsOverlayRevocationSoReopeningCanRecover() {
        val denyChecklist = AtomicBoolean(true)
        withLoadedSummary(
            markdown = "# Summary",
            configure = { api, fixture ->
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/artifacts/catalog/${fixture.checklist.id}" && denyChecklist.get()
                    ) {
                        MockResponse().setResponseCode(403)
                    } else previous(request)
                }
            },
        ) { model, fixture ->
            model.openAndSelectOverlay(fixture.summary.id, fixture.checklist.id)
            waitOnMain { model.preview(fixture.checklist.id)?.problem == ArtifactProblem.Denied }

            model.closeOverlay()
            assertNull(model.previewStore.documentOverlay)
            assertNull(model.preview(fixture.checklist.id)?.problem)

            denyChecklist.set(false)
            model.openAndSelectOverlay(fixture.summary.id, fixture.checklist.id)
            waitOnMain { model.hasText(fixture.checklist.id) }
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
        ) { model, fixture ->
            // Closed document-scoped overlay preview cached in shared `previews` must be evicted
            // when the parent document's chat becomes unavailable.
            val docScope = artifactDocumentImageScope(fixture.summary.id)
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = docScope,
            )
            waitOnMain { model.hasText(fixture.checklist.id) }
            model.closeOverlay()
            assertNull(model.previewStore.documentOverlay)
            assertTrue(model.hasText(fixture.checklist.id))

            compose.runOnUiThread { unavailable.value = setOf(CHAT_PERSONAL) }
            waitOnMain {
                model.preview(fixture.summary.id)?.problem == ArtifactProblem.Missing &&
                    model.preview(fixture.checklist.id) == null
            }

            // Open document-scoped overlay must also evict its cached preview on parent eviction.
            model.resumeWithUnavailable(unavailable)
            waitOnMain { model.markdown(fixture.summary.id) != null }
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = docScope,
            )
            waitOnMain { model.hasText(fixture.checklist.id) }
            compose.runOnUiThread { unavailable.value = setOf(CHAT_PERSONAL) }
            waitOnMain {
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
            },
        ) { model, fixture ->
            val v1Revision = checkNotNull(model.markdown(fixture.summary.id)).revision
            val docScope = artifactDocumentImageScope(fixture.summary.id)

            // Cache a document-scoped overlay preview, close it, then change the parent revision.
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = docScope,
            )
            waitOnMain { model.hasText(fixture.checklist.id) }
            model.closeOverlay()
            assertTrue(model.hasText(fixture.checklist.id))

            summaryMarkdown.set("# Summary v2")
            model.reactivateWithoutCatalog()
            waitOnMain {
                val nextRevision = model.markdown(fixture.summary.id)?.revision
                nextRevision != null &&
                    nextRevision != v1Revision &&
                    model.preview(fixture.checklist.id) == null
            }

            // Reopen a document-scoped overlay, then revoke the parent document directly (403).
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = docScope,
            )
            waitOnMain { model.hasText(fixture.checklist.id) }

            denySummary.set(true)
            model.reactivateWithoutCatalog()
            waitOnMain {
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
        ) { model, fixture ->
            val selfOverlayVisit =
                model.openAndSelectOverlay(
                    fixture.checklist.id,
                    fixture.checklist.id,
                    openingFocus = "link:self",
                    threadId = artifactDocumentImageScope(fixture.checklist.id),
                )
            compose.runOnUiThread {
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
            waitOnMain {
                val preview = model.preview(fixture.checklist.id)
                preview?.problem == ArtifactProblem.Missing && preview.content == null
            }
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
            },
        ) { model, fixture ->
            val v1Revision = checkNotNull(model.markdown(fixture.summary.id)).revision
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = artifactDocumentImageScope(fixture.summary.id),
            )
            waitOnMain { model.hasText(fixture.checklist.id) }

            // Replace the opener's underlying resource while its document-scoped overlay is open.
            replaceResource.set(true)
            summaryMarkdown.set("# Summary v2")
            model.reactivateWithoutCatalog()
            waitOnMain {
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
        ) { model, fixture ->
            // Cache checklist in shared `previews` via a healthy chat while CHAT_IN_PROJECT is
            // already unavailable, then close the overlay.
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = CHAT_PERSONAL,
            )
            waitOnMain { model.hasText(fixture.checklist.id) }
            model.closeOverlay()
            assertTrue(model.hasText(fixture.checklist.id))

            // Re-selecting checklist inside an unavailable chat must fail closed instead of
            // returning the stale cached preview.
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = CHAT_IN_PROJECT,
            )
            waitOnMain {
                val preview = model.preview(fixture.checklist.id)
                preview?.problem == ArtifactProblem.Missing && preview.content == null
            }
            assertTrue(model.hasText(fixture.summary.id))

            model.resumeWithUnavailable(unavailable)
            waitOnMain { model.hasText(fixture.checklist.id) }
        }
    }

    @Test
    fun selectingOverlayImageAsRootDoesNotReuseCancelledOverlayPinOrScope() {
        val gateRootDetail = AtomicBoolean(false)
        val releaseRootDetail = CountDownLatch(1)
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        try {
            withLoadedSummary(
                markdown = null,
                unavailable = unavailable,
                sourceChatId = CHAT_PERSONAL,
                query = ArtifactQuery(chatThreadId = CHAT_PERSONAL),
                configure = { api, fixture ->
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
                },
            ) { model, fixture ->
                val imageItem =
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null)
                model.openAndSelectOverlay(
                    fixture.summary.id,
                    fixture.image.id,
                    openingFocus = "img:avatar",
                    threadId = CHAT_IN_PROJECT,
                    item = imageItem,
                )
                waitOnMain {
                    model.preview(fixture.image.id)?.content is ArtifactContent.OriginalImage
                }
                val overlayContent =
                    checkNotNull(
                        model.preview(fixture.image.id)?.content as? ArtifactContent.OriginalImage,
                    )

                gateRootDetail.set(true)
                compose.runOnUiThread { model.select(fixture.image.id) }
                compose.waitForIdle()
                shadowOf(Looper.getMainLooper()).idle()

                assertNull(model.previewStore.documentOverlay)
                assertFalse(
                    model.preview(fixture.image.id)?.content is ArtifactContent.OriginalImage,
                )
                waitOnMain { overlayContent.source.pin()?.also { it.close() } == null }

                releaseRootDetail.countDown()
                waitOnMain {
                    val content =
                        model.preview(fixture.image.id)?.content as? ArtifactContent.OriginalImage
                    content != null && content.source !== overlayContent.source
                }
                val rootContent =
                    checkNotNull(
                        model.preview(fixture.image.id)?.content as? ArtifactContent.OriginalImage,
                    )
                assertNotSame(overlayContent.source, rootContent.source)

                // Evicting the former overlay chat must not evict root's CHAT_PERSONAL preview.
                compose.runOnUiThread { unavailable.value = setOf(CHAT_IN_PROJECT) }
                waitOnMain {
                    model
                        .observeCatalog(ArtifactQuery(chatThreadId = CHAT_IN_PROJECT))
                        .value
                        .failedRead == ArtifactCatalogFailure.ChatUnavailable
                }
                assertSame(rootContent, model.preview(fixture.image.id)?.content)
            }
        } finally {
            releaseRootDetail.countDown()
        }
    }
}
