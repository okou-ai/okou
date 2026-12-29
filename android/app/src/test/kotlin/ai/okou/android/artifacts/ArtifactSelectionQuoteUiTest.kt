package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.chat.*
import ai.okou.android.chat.ConversationTextContextMenuKeys as MenuKeys
import ai.okou.android.state.*
import androidx.compose.foundation.text.contextmenu.data.*
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

internal class ArtifactSelectionQuoteUiTest : TextSelectionFixture() {
    private fun renderWithContextMenu(content: @Composable () -> Unit): CapturingToolbarProvider {
        val provider = CapturingToolbarProvider()
        compose.setSystemThemedContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalTextContextMenuToolbarProvider provides provider,
                content = content,
            )
        }
        compose.waitForIdle()
        return provider
    }

    private fun renderArtifactPreview(
        preview: () -> ArtifactPreviewState,
        target: @Composable () -> ArtifactQuoteTarget? = { null },
        documentActions: ArtifactDocumentActions? = null,
        onAccepted: () -> Unit = {},
    ): CapturingToolbarProvider = renderWithContextMenu {
        TestArtifactPreview(
            preview(),
            rememberArtifactTextSelectionModifier(target(), onAccepted),
            documentActions = documentActions,
        )
    }

    private fun artifactPreview(
        id: String,
        filename: String,
        fileId: String,
        content: ArtifactContent.Text,
        sourceChatId: String? = null,
        contentType: String = "text/plain",
    ): ArtifactPreviewState {
        val item = Item(id, filename, Kind.File, null)
        val resource =
            ArtifactResource.File(
                url = "https://cdn.okou.io/$filename",
                name = filename,
                type = contentType,
                cover = null,
                fileId = fileId,
            )
        val info = ArtifactInfo(item = item, sourceChatId = sourceChatId, resource = resource)
        val url = "https://cdn.okou.io/$filename".toHttpUrl()
        val access = ArtifactAccess(url = url, type = contentType, name = filename, fileId = fileId)
        return ArtifactPreviewState(id, item, info, access, content = content)
    }

    private fun longClickQuote(
        provider: CapturingToolbarProvider,
        text: String,
    ) {
        val node = partialText(text)
        val layout = node.textLayoutResult()
        val offset = layout.layoutInput.text.text.indexOf(text) + text.length / 2
        val point = layout.getBoundingBox(offset).center
        node.performTouchInput { longClick(point) }
        waitMainIdle(5_000) { provider.dataProvider != null }
        invokeMenuItem(provider, readMenuItems(provider).item(MenuKeys.Quote))
    }

    private fun markdownPreview(
        id: String,
        filename: String,
        fileId: String,
        markdown: String,
        sourceChatId: String? = null,
    ) =
        artifactPreview(
            id,
            filename,
            fileId,
            ArtifactContent.Text(markdown, ArtifactMarkdownDocument(markdown)),
            sourceChatId,
            "text/markdown",
        )

    private fun withComposerModel(
        initialDrafts: Map<String, EditableComposerDraft> = emptyMap(),
        test: (ComposerApiFixture, ChatComposerModel) -> Unit,
    ): Unit =
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            try {
                if (initialDrafts.isNotEmpty()) {
                    val saved =
                        ComposerJournal(CURRENT_COMPOSER_JOURNAL_FORMAT, drafts = initialDrafts)
                    val actual = runBlocking { journal.persist(fixture.identity, saved).await() }
                    assertEquals(ComposerCommit.Committed, actual)
                }
                compose.withViewModelStore { viewModels ->
                    val chatComposerModel =
                        ChatComposerModel(
                            fixture.service,
                            journal,
                            fixture.identity,
                            { true },
                            {},
                            {},
                        )
                    test(fixture, viewModels.own("composer", chatComposerModel))
                }
            } finally {
                runBlocking { journal.close() }
            }
        }

    @Test
    fun chatQuoteAppendsMultipleArtifactPassagesPreservesDraftTextSetsFocusAndCloses(): Unit =
        withComposerModel(
            initialDrafts =
                mapOf(
                    ServerDraftTarget(CHAT_PERSONAL).key to
                        EditableComposerDraft(text = "Existing intro", dirty = true),
                ),
        ) { _, composer ->
            var closedCount = 0
            val previewState =
                mutableStateOf(
                    markdownPreview("art-1", "spec.md", "file-1", "Budget target exceeded"),
                )
            val provider =
                renderArtifactPreview(
                    preview = previewState::value,
                    target = {
                        val composerState = composer.uiState.collectAsStateWithLifecycle()
                        rememberChatArtifactQuoteHandler(
                                enabled = true,
                                chatId = CHAT_PERSONAL,
                                composer = composer,
                                composerInput = composerState,
                                parseArtifact = ::parseMessageArtifact,
                                onQuoteAccepted = { closedCount += 1 },
                            )
                            ?.rememberTarget(previewState.value)
                    },
                )
            waitMainIdle(5_000) { composer.uiState.value.journal != null }
            longClickQuote(provider, "Budget")
            assertEquals(1, closedCount)
            val target = ComposerTarget(threadId = CHAT_PERSONAL)
            val afterFirst = checkNotNull(composer.uiState.value.draft(target))
            assertEquals(1, afterFirst.feedbackBlocks.size)
            assertEquals("Existing intro", afterFirst.textGaps.first().text)
            val expected = ComposerFeedbackSource.Artifact("file-1", "spec.md", "art-1")
            assertEquals(expected, afterFirst.feedbackBlocks[0].source)
            assertEquals(target.key, composer.blockFocusRequest?.targetKey)
            assertEquals(afterFirst.feedbackBlocks[0].id, composer.blockFocusRequest?.blockId)
            // Quote from a second artifact into the same chat draft
            updateAndSettle {
                previewState.value =
                    artifactPreview(
                        id = "art-2",
                        filename = "metrics.log",
                        fileId = "file-2",
                        content = ArtifactContent.Text("Latency spike confirmed"),
                    )
            }
            longClickQuote(provider, "Latency")
            assertEquals(2, closedCount)
            val afterSecond = checkNotNull(composer.uiState.value.draft(target))
            assertEquals(2, afterSecond.feedbackBlocks.size)
            val expectedArtifact = ComposerFeedbackSource.Artifact("file-2", "metrics.log", "art-2")
            assertEquals(expectedArtifact, afterSecond.feedbackBlocks[1].source)
            assertEquals(afterSecond.feedbackBlocks[1].id, composer.blockFocusRequest?.blockId)
        }

    @Test
    fun hubQuoteNavigatesToAuthorizedSourceChatAndHidesWhenSourceChatHiddenOrMissing(): Unit =
        withComposerModel { _, composer ->
            val confirmedChats =
                listOf(testConfirmedChat(CHAT_PERSONAL, "Launch Plan", hidden = false))
            val threads = mutableStateOf(confirmedChats)
            val hubRequests = mutableListOf<ArtifactChatSourceRequest>()
            val preview =
                markdownPreview(
                    "art-hub-1",
                    "summary.md",
                    "file-hub-1",
                    "Key milestone reached",
                    sourceChatId = CHAT_PERSONAL,
                )
            var resolvedTarget: ArtifactQuoteTarget? = null
            val provider =
                renderArtifactPreview(
                    preview = { preview },
                    target = {
                        val composerState = composer.uiState.collectAsStateWithLifecycle()
                        rememberHubArtifactQuoteHandler(
                                composer = composer,
                                composerInput = composerState,
                                threadsState = threads,
                                parseArtifact = ::parseMessageArtifact,
                                onQuoteAccepted = { hubRequests += it },
                            )
                            ?.rememberTarget(preview)
                            .also { resolvedTarget = it }
                    },
                )
            waitMainIdle(5_000) { composer.uiState.value.journal != null }
            assertNotNull(resolvedTarget)
            longClickQuote(provider, "milestone")
            assertEquals(ConversationLink.Chat(CHAT_PERSONAL, null), hubRequests.single().chat)
            assertEquals(ArtifactDocumentChatOrigin("art-hub-1"), hubRequests.single().origin)
            val draft =
                checkNotNull(composer.uiState.value.draft(ComposerTarget(threadId = CHAT_PERSONAL)))
            val expected = ComposerFeedbackSource.Artifact("file-hub-1", "summary.md", "art-hub-1")
            assertEquals(expected, draft.feedbackBlocks.single().source)
            // Hidden source chat disables quoting
            updateAndSettle {
                threads.value =
                    listOf(testConfirmedChat(CHAT_PERSONAL, "Launch Plan", hidden = true))
            }
            assertNull(resolvedTarget)
            // Missing source chat disables quoting
            updateAndSettle {
                threads.value = listOf(testConfirmedChat(CHAT_IN_PROJECT, "Other", hidden = false))
            }
            assertNull(resolvedTarget)
        }

    @Test
    fun staleClickRejectsAfterChatQuoteDisabledOrTargetCleared(): Unit =
        withComposerModel { _, composer ->
            val enabledState = mutableStateOf(true)
            var chatAccepted = 0
            val preview =
                artifactPreview(
                    id = "art-stale-1",
                    filename = "notes.md",
                    fileId = "file-stale-1",
                    content = ArtifactContent.Text("Critical deployment checkpoint"),
                    contentType = "text/markdown",
                )
            var capturedChatTarget: ArtifactQuoteTarget? = null
            var capturedPdfAction: PdfSelectionQuoteAction? = null
            var modifierAccepted = 0
            var pdfAccepted = 0
            val provider = renderWithContextMenu {
                val composerState = composer.uiState.collectAsStateWithLifecycle()
                val handler =
                    rememberChatArtifactQuoteHandler(
                        enabled = enabledState.value,
                        chatId = CHAT_PERSONAL,
                        composer = composer,
                        composerInput = composerState,
                        parseArtifact = ::parseMessageArtifact,
                        onQuoteAccepted = { chatAccepted += 1 },
                    )
                val liveChatTarget = handler?.rememberTarget(preview)
                if (liveChatTarget != null) capturedChatTarget = liveChatTarget
                val textModifier =
                    rememberArtifactTextSelectionModifier(liveChatTarget) { modifierAccepted += 1 }
                val pdfAction =
                    rememberArtifactPdfSelectionQuoteAction(liveChatTarget) { pdfAccepted += 1 }
                if (pdfAction != null) capturedPdfAction = pdfAction
                TestArtifactPreview(preview, textModifier)
            }
            waitMainIdle(5_000) { composer.uiState.value.journal != null }
            val staleTarget = checkNotNull(capturedChatTarget)
            val stalePdfAction = checkNotNull(capturedPdfAction)
            val menuItems = longClickMenu(provider, "deployment")
            val staleQuoteItem = checkNotNull(menuItems.firstOrNull { it.key == MenuKeys.Quote })
            updateAndSettle { enabledState.value = false }
            // Stale chat target rejects without mutating draft or firing onQuoteAccepted
            val handled =
                staleTarget.onQuote(
                    ComposerFeedbackSelection(quote = "deployment", source = staleTarget.source),
                ) {
                    modifierAccepted += 1
                }
            assertFalse(handled)
            // Stale PDF action rejects both canQuote and onQuote
            assertFalse(stalePdfAction.canQuote("deployment"))
            assertFalse(stalePdfAction.onQuote("deployment"))
            // Stale Compose menu item click closes session without quoting
            val session = FakeSession()
            compose.runOnIdle { staleQuoteItem.onClick.invoke(session) }
            assertTrue(session.closed)
            assertNull(composer.uiState.value.draft(ComposerTarget(threadId = CHAT_PERSONAL)))
            assertEachCount(0, chatAccepted, modifierAccepted, pdfAccepted)
        }
}
