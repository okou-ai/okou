package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.chat.*
import ai.okou.android.chat.ConversationTextContextMenuKeys as MenuKeys
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.state.*
import android.os.Looper
import androidx.compose.foundation.text.contextmenu.data.*
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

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

    private fun markdownDocumentActions(
        onOpenFullCode: (ConversationCodeTarget) -> Unit = {},
    ): ArtifactDocumentActions =
        ArtifactDocumentActions(
            media = testArtifactActions(),
            links = testLinkActions(),
            code =
                ConversationCodeActions(
                    open = { target, _ -> onOpenFullCode(target) },
                    returning = null,
                    restored = {},
                    feedback = {},
                    mermaid = ConversationMermaidRenderer(compose.activity),
                ),
        )

    private fun awaitSyntaxHighlight(text: String) {
        val node = partialText(text)
        waitMainIdle(5_000) { node.textLayoutResult().layoutInput.text.spanStyles.isNotEmpty() }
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

    private fun awaitTextNode(text: String, substring: Boolean = false) =
        waitMainIdle(5_000) { hasAny(hasText(text, substring = substring)) }

    private fun longClickQuote(
        provider: CapturingToolbarProvider,
        text: String,
        missing: String? = null,
    ) {
        val quote = longClickMenu(provider, text).firstOrNull { it.key == MenuKeys.Quote }
        if (missing != null) assertNotNull(missing, quote)
        invokeMenuItem(provider, checkNotNull(quote))
    }

    private fun recordingQuoteTarget(
        fileId: String,
        filename: String,
        artifactId: String,
        quoted: MutableList<ComposerFeedbackSelection>,
        notify: Boolean = true,
    ) =
        ArtifactQuoteTarget(ComposerFeedbackSource.Artifact(fileId, filename, artifactId)) { s, nav
            ->
            quoted += s
            if (notify) nav()
            true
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

    private fun codePreview(
        id: String,
        fileId: String,
        language: String,
        label: String = "Code",
        text: String = "val latencyMs = 42",
    ) =
        artifactPreview(
            id,
            "Main.kt",
            fileId,
            ArtifactContent.Text(
                text,
                structured = ArtifactStructuredText.Code(language, label, text, text),
            ),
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
    fun markdownPreviewKeepsLinkAndQuoteColorsAcrossTheSelection() {
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        val target = recordingQuoteTarget("file-md-1", "report.md", "art-md-1", quoted)
        val preview =
            markdownPreview(
                "art-md-1",
                "report.md",
                "file-md-1",
                "Intro paragraph\n\nRead [guide](https://example.org/guide)\n\n> Details",
            )
        val provider =
            renderArtifactPreview(
                { preview },
                target = { target },
                documentActions = markdownDocumentActions(),
            )
        val menu = selectAll(provider, longClickMenu(provider, "Intro")).second
        val paragraph = unmergedText("Read guide").pixels()
        val quote = unmergedText("Details")
        val highlight = OkouLightColors.textSelection.backgroundColor
        assertTrue(paragraph.containsColor(highlight))
        assertTrue(paragraph.containsColor(OkouLightColors.scheme.tertiary, .06f))
        assertTrue(quote.pixels().containsColor(highlight))
        quote.assertTextColor(OkouLightColors.scheme.onSurfaceVariant)
        invokeMenuItem(provider, menu.single { it.key == MenuKeys.Quote })
        assertEquals("Intro paragraph\nRead guide\nDetails", quoted.single().quote)
    }

    @Test
    fun markdownPreviewPrioritizesQuoteAfterCopyAndPreservesSelectAllAndProcessText() {
        registerProcessTextActivity()
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        var acceptedCount = 0
        val target = recordingQuoteTarget("file-md-1", "release-plan.md", "art-md-1", quoted)
        val preview =
            markdownPreview("art-md-1", "release-plan.md", "file-md-1", "Alpha rollout checklist")
        val provider =
            renderArtifactPreview({ preview }, target = { target }) { acceptedCount += 1 }
        val items = longClickMenu(provider, "Alpha")
        val copyIndex = items.indexOfFirst { it.key == TextContextMenuKeys.CopyKey }
        val quoteIndex = items.indexOfFirst { it.key == MenuKeys.Quote }
        val selectAllIndex = items.indexOfFirst { it.key == MenuKeys.SelectAll }
        val translateIndex = items.indexOfFirst {
            it.key is MenuKeys.ProcessText && it.label == "Translate"
        }
        assertTrue(copyIndex >= 0)
        assertEquals(copyIndex + 1, quoteIndex)
        assertAllTrue(selectAllIndex > quoteIndex, translateIndex > selectAllIndex)
        assertFalse(items.any { it.key == MenuKeys.Fork })
        invokeMenuItem(provider, items[quoteIndex])
        val selectionQuote = quoted.single()
        assertEquals(1, acceptedCount)
        assertEquals(target.source, selectionQuote.source)
        assertAllNull(selectionQuote.eventId, selectionQuote.range)
        assertTrue(selectionQuote.quote.isNotEmpty())
    }

    @Test
    fun codeJsonCsvAndTruncatedPlainTextExposeQuoteAndExcludeHeadersAndNotice() {
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        val target =
            recordingQuoteTarget("file-fmt-1", "sample.txt", "art-fmt-1", quoted, notify = false)
        val previewState =
            mutableStateOf(codePreview("art-code", "file-fmt-1", "kt", label = "Kotlin"))
        val provider = renderArtifactPreview(previewState::value, target = { target })
        fun assertQuoteWorks(targetText: String, forbiddenHeader: String? = null) {
            val items = longClickMenu(provider, targetText)
            val copyIdx = items.indexOfFirst { it.key == TextContextMenuKeys.CopyKey }
            val quoteIdx = items.indexOfFirst { it.key == MenuKeys.Quote }
            assertTrue("Expected Copy in menu for $targetText", copyIdx >= 0)
            assertEquals("Expected Quote right after Copy for $targetText", copyIdx + 1, quoteIdx)
            val before = quoted.size
            invokeMenuItem(provider, items[quoteIdx])
            assertEquals(before + 1, quoted.size)
            if (forbiddenHeader != null) assertFalse(quoted.last().quote.contains(forbiddenHeader))
        }
        fun show(preview: ArtifactPreviewState) = updateAndSettle { previewState.value = preview }
        // 1. Source code preview
        awaitSyntaxHighlight("latencyMs")
        assertQuoteWorks("latencyMs", forbiddenHeader = "Copy code")
        // 2. Formatted JSON preview
        show(
            artifactPreview(
                id = "art-json",
                filename = "config.json",
                fileId = "file-fmt-1",
                content =
                    ArtifactContent.Text(
                        text = "{\"region\":\"us-west\"}",
                        structured =
                            ArtifactStructuredText.FormattedJson("{\n  \"region\": \"us-west\"\n}"),
                    ),
                contentType = "application/json",
            ),
        )
        awaitSyntaxHighlight("region")
        assertQuoteWorks("region", forbiddenHeader = "Copy code")
        // 3. CSV table preview
        show(
            artifactPreview(
                id = "art-csv",
                filename = "metrics.csv",
                fileId = "file-fmt-1",
                content =
                    ArtifactContent.Text(
                        text = "Service,Status\nGateway,Healthy",
                        structured =
                            ArtifactStructuredText.Table(
                                formatLabel = "CSV",
                                rows =
                                    listOf(
                                        listOf("Service", "Status"),
                                        listOf("Gateway", "Healthy"),
                                    ),
                            ),
                    ),
                contentType = "text/csv",
            ),
        )
        assertQuoteWorks("Gateway", forbiddenHeader = "Copy table")
        // 4. Truncated plain text / log preview
        show(
            artifactPreview(
                id = "art-log",
                filename = "server.log",
                fileId = "file-fmt-1",
                content =
                    ArtifactContent.Text(
                        text = "ERROR timeout waiting for worker",
                        truncation = ArtifactTextTruncation(MAX_TEXT_BYTES, 1_000_000L),
                    ),
            ),
        )
        tag("artifact_text_truncation_notice").assertIsDisplayed()
        assertQuoteWorks("timeout", forbiddenHeader = "Showing the first")
    }

    private fun csvPreviewWithExpectedBody(): Pair<ArtifactPreviewState, String> {
        val rows = (1..100).map { listOf("Item ${it.toString().padStart(3, '0')}", "Value $it") }
        val table = ArtifactStructuredText.Table("CSV", listOf(listOf("Item", "Value")) + rows)
        val preview =
            artifactPreview(
                "art-csv",
                "metrics.csv",
                "file-csv",
                ArtifactContent.Text(
                    table.rows.joinToString("\n") { it.joinToString(",") },
                    structured = table,
                ),
                contentType = "text/csv",
            )
        return preview to rows.flatten().joinToString("\n")
    }

    @Test
    fun csvSelectAllQuotesTheWholeBodyIncludingRowsBeyondTheFirstScreen() {
        val (preview, body) = csvPreviewWithExpectedBody()
        val quotes = mutableListOf<ComposerFeedbackSelection>()
        val target = recordingQuoteTarget("file-csv", "metrics.csv", "art-csv", quotes)
        val provider = renderArtifactPreview({ preview }, target = { target })
        val menu = longClickMenu(provider, "Item 001")
        val expanded = selectAll(provider, menu).second
        invokeMenuItem(provider, expanded.single { it.key == MenuKeys.Quote })
        assertEquals(body, quotes.single().quote)
    }

    @Test
    fun csvMouseSelectAllWithoutPriorSelectionCopiesTheWholeBody() {
        val (preview, body) = csvPreviewWithExpectedBody()
        val dropdown = CapturingToolbarProvider()
        renderWithContextMenu {
            CompositionLocalProvider(LocalTextContextMenuDropdownProvider provides dropdown) {
                TestArtifactPreview(preview)
            }
        }
        fun choose(key: Any) {
            partialText("Item 001").performMouseInput { click(button = MouseButton.Secondary) }
            waitMainIdle(5_000) { dropdown.dataProvider != null }
            val action = readMenuItems(dropdown).single { it.key == key }
            updateAndSettle {
                action.onClick.invoke(FakeSession())
                dropdown.dismiss()
            }
        }
        partialText("Item 100").assertDoesNotExist()
        resetClipboard()
        choose(TextContextMenuKeys.SelectAllKey)
        choose(TextContextMenuKeys.CopyKey)
        assertEquals(body, awaitClipboardUpdate())
    }

    @Test
    fun codePreviewPreservesActiveSelectionAcrossStyleOnlyRehighlightAndAppliesAfterClear() {
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        val target =
            recordingQuoteTarget(
                "file-rehighlight-1",
                "Main.kt",
                "art-rehighlight-1",
                quoted,
                notify = false,
            )
        val previewState =
            mutableStateOf(codePreview("art-rehighlight-1", "file-rehighlight-1", "kt"))
        val provider = renderArtifactPreview(previewState::value, target = { target })
        val codeNode = partialText("latencyMs")
        fun highlightedTokens(): List<String> {
            val annotated = codeNode.textLayoutResult().layoutInput.text
            return annotated.spanStyles.map { annotated.text.substring(it.start, it.end) }
        }
        waitMainIdle(5_000) { highlightedTokens() == listOf("val", "42") }
        val quoteItem = longClickMenu(provider, "latencyMs").first { it.key == MenuKeys.Quote }
        // Trigger a style-only re-highlight on the same displayText while selection is active.
        updateAndSettle {
            previewState.value = codePreview("art-rehighlight-1", "file-rehighlight-1", "py")
        }
        assertNotNull(provider.dataProvider)
        assertEquals(listOf("val", "42"), highlightedTokens())
        invokeMenuItem(provider, quoteItem)
        assertEquals("latencyMs", quoted.single().quote)
        waitMainIdle(5_000) { highlightedTokens() == listOf("42") }
    }

    @Test
    fun whitespaceAndNbspOnlySelectionOmitsQuoteAndKeepsNativeItems() {
        registerProcessTextActivity()
        val source = ComposerFeedbackSource.Artifact("file-ws", "notes.txt", "art-ws")
        val target = ArtifactQuoteTarget(source) { _, _ -> true }
        lateinit var capturedSelection: SelectionState
        val provider = renderWithContextMenu {
            val quoteModifier = rememberArtifactTextSelectionModifier(target) {}
            ArtifactTextPreviewBody(
                text = "Alpha \u00A0\uFEFF Bravo",
                markdown = null,
                interactiveActive = true,
                documentActions = null,
                selectionKey = "art-ws",
            ) { state ->
                capturedSelection = state
                checkNotNull(quoteModifier).invoke(state)
            }
        }
        compose.runOnIdle { capturedSelection.select(TextRange(5, 9)) }
        waitMainIdle(5_000) { provider.dataProvider != null }
        val items = readMenuItems(provider)
        assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
        assertTrue(items.any { it.key == TextContextMenuKeys.SelectAllKey })
        assertTrue(items.any { it.key is ProcessTextKey && it.label == "Translate" })
        assertFalse(items.any { it.key == MenuKeys.Quote })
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
    fun chatOriginDocumentOverlayAllowsQuotingWhileHubOverlayDisablesQuoting() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            compose.withViewModelStore { store ->
                val model = compose.runOnUiThread {
                    val artifactCatalogModel =
                        ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                    store.own("catalog", artifactCatalogModel)
                }
                val forwardOverlay = mutableStateOf(true)
                val quoted = mutableListOf<ComposerFeedbackSelection>()
                val stubHandler =
                    object : ArtifactQuoteHandler {
                        @Composable
                        override fun rememberTarget(
                            preview: ArtifactPreviewState?,
                        ): ArtifactQuoteTarget? {
                            val metadata =
                                preview.resolveQuoteMetadata(model::parseArtifact) ?: return null
                            return ArtifactQuoteTarget(metadata.toFeedbackSource()) {
                                selection,
                                before ->
                                before()
                                quoted += selection
                                true
                            }
                        }
                    }
                val rootItem = Item(fixture.checklist.id, fixture.checklist.title, Kind.File, null)
                val overlayItem = Item(fixture.summary.id, fixture.summary.title, Kind.File, null)
                val rootVisit =
                    ArtifactPreviewVisit(CHAT_PERSONAL, listOf(rootItem.previewEntry()), 0)
                val overlayVisit = ArtifactPreviewVisit(null, listOf(overlayItem.previewEntry()), 0)
                compose.runOnUiThread {
                    model.showArtifactVisit(rootVisit)
                    model.setActive(true, showCatalog = false)
                }
                lateinit var rootPage: ArtifactPageState
                val provider = renderWithContextMenu {
                    val page = rememberArtifactPageState().also { rootPage = it }
                    val saveLauncher = rememberArtifactSaveLauncher(model, page)
                    ArtifactDocumentHost(
                        model = model,
                        visit = rootVisit,
                        wide = false,
                        onBack = {},
                        backLabel = UiR.string.okou_back,
                        page = page,
                        saveLauncher = saveLauncher,
                        actions =
                            rememberArtifactPreviewActions(
                                quoteHandler = stubHandler,
                                forwardQuoteToDocumentOverlay = forwardOverlay.value,
                            ),
                    )
                }
                waitMainIdle(5_000) {
                    (model.observePreview(fixture.checklist.id).value?.content
                            as? ArtifactContent.Text)
                        ?.markdown != null
                }
                compose.waitForIdle()
                // Quoting on the root preview clears any stale restoreSourceArtifactId flag.
                compose.runOnIdle { rootPage.restoreSourceArtifactId = fixture.checklist.id }
                longClickQuote(provider, "release notes")
                assertNull(rootPage.restoreSourceArtifactId)
                assertEquals(1, quoted.size)
                assertEquals(
                    fixture.checklist.id,
                    (quoted.last().source as ComposerFeedbackSource.Artifact).artifactId,
                )
                compose.runOnIdle {
                    val opened =
                        model.previewStore.openDocumentVisit(
                            fixture.checklist.id,
                            "link:summary",
                            overlayVisit,
                        )
                    assertTrue(opened)
                }
                awaitTextNode("Positioning", substring = true)
                compose.waitForIdle()
                // Chat-origin overlay (forwardQuoteToDocumentOverlay = true) exposes Quote with
                // overlay's own metadata
                val message = "Expected Quote inside chat-origin document overlay"
                longClickQuote(provider, "Positioning", message)
                assertEquals(2, quoted.size)
                assertEquals(
                    fixture.summary.id,
                    (quoted.last().source as ComposerFeedbackSource.Artifact).artifactId,
                )
                // Hub overlay (forwardQuoteToDocumentOverlay = false) hides Quote
                updateAndSettle { forwardOverlay.value = false }
                assertFalse(longClickMenu(provider, "Positioning").any { it.key == MenuKeys.Quote })
            }
        }
    }

    @Test
    fun eligibilityGatesRejectDraftAttachmentsUnsupportedDraftsPendingNewChatAndDisabledHosts() {
        val attachmentLink =
            ChatAttachmentReference("file-draft-1", "draft.txt", "text/plain").attachmentPreviewId()
        val previewEntries = listOf(ArtifactPreviewEntry(attachmentLink, "draft.txt"))
        val draftVisit = ArtifactPreviewVisit(CHAT_PERSONAL, previewEntries, 0)
        assertTrue(isComposerDraftAttachmentPreview(attachmentLink, null, null))
        assertFalse(isComposerDraftAttachmentPreview(attachmentLink, draftVisit, null))
        assertFalse(isComposerDraftAttachmentPreview(attachmentLink, null, "link/card-1"))
        assertFalse(
            isComposerDraftAttachmentPreview(
                "https://app.okou.ai/artifacts/abc1234567.md",
                null,
                null,
            ),
        )
        val unsupportedState =
            ComposerState(
                journal = ComposerJournal(CURRENT_COMPOSER_JOURNAL_FORMAT),
                synchronization =
                    mapOf(ServerDraftTarget(CHAT_PERSONAL).key to ComposerSync.Unsupported),
            )
        assertFalse(canQuoteIntoChat(unsupportedState, CHAT_PERSONAL))
        val serverDraftTarget =
            ServerDraftTarget(CHAT_PERSONAL).key to
                EditableComposerDraft(
                    structuredParts = listOf(textDraftPart("complex")),
                )
        val serverDraftTargets = mapOf(serverDraftTarget)
        val composerJournal =
            ComposerJournal(format = CURRENT_COMPOSER_JOURNAL_FORMAT, drafts = serverDraftTargets)
        val structuredDraftState = ComposerState(journal = composerJournal)
        assertFalse(canQuoteIntoChat(structuredDraftState, CHAT_PERSONAL))
        // Pending first send for a new chat disables quoting into that pending thread ID
        val holdSend = CountDownLatch(1)
        val sendEntered = CountDownLatch(1)
        withComposerModel { fixture, composer ->
            fixture.beforeSendReturn = {
                sendEntered.signalAndAwait { holdSend.await(5, TimeUnit.SECONDS) }
            }
            releaseLatches(holdSend) {
                compose.runOnUiThread { composer.open(ComposerTarget()) }
                compose.setSystemThemedContent {}
                waitMainIdle(5_000) {
                    composer.uiState.value.journal != null &&
                        composer.uiState.value.context == ComposerContext.Ready
                }
                compose.runOnUiThread {
                    composer.edit(ComposerTarget(), "First prompt")
                    composer.send(ComposerTarget())
                }
                assertTrue(sendEntered.await(5, TimeUnit.SECONDS))
                waitMainIdle(5_000) {
                    composer.uiState.value.journal?.entries?.values?.any {
                        it.pending?.firstInput != null
                    } == true
                }
                val pendingThreadIdOrNull =
                    composer.uiState.value.journal
                        ?.entries
                        ?.values
                        ?.firstOrNull { it.pending?.firstInput != null }
                        ?.pending
                        ?.threadId
                val pendingThreadId = checkNotNull(pendingThreadIdOrNull)
                assertFalse(canQuoteIntoChat(composer.uiState.value, pendingThreadId))
            }
        }
    }

    @Test
    fun pdfSelectionQuoteActionNormalizesWebWhitespaceAndPropagatesAcceptance() {
        val received = mutableListOf<ComposerFeedbackSelection>()
        var accepted = 0
        var shouldAccept = true
        val source = ComposerFeedbackSource.Artifact("file-pdf-1", "report.pdf", "art-pdf-1")
        val target =
            ArtifactQuoteTarget(source) { selection, beforeNavigate ->
                received += selection
                if (shouldAccept) beforeNavigate()
                shouldAccept
            }
        var action: PdfSelectionQuoteAction? = null
        compose.setSystemThemedContent {
            action = rememberArtifactPdfSelectionQuoteAction(target) { accepted += 1 }
        }
        compose.waitForIdle()
        val resolved = checkNotNull(action)
        assertEquals("Quote", resolved.label)
        assertFalse(resolved.canQuote(" \t\n\u00A0\uFEFF "))
        assertTrue(resolved.canQuote("\u00A0Key takeaway\uFEFF"))
        assertFalse(resolved.onQuote("  \u00A0  "))
        assertTrue(received.isEmpty())
        assertEquals(0, accepted)
        assertTrue(resolved.onQuote(" \u00A0Key takeaway\n "))
        assertEquals("Key takeaway", received.single().quote)
        assertEquals(source, received.single().source)
        assertEquals(1, accepted)
        shouldAccept = false
        assertFalse(resolved.onQuote("Rejected passage"))
        assertEquals(1, accepted)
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
            var capturedTextModifier: (@Composable (SelectionState) -> Modifier)? = null
            var capturedPdfAction: PdfSelectionQuoteAction? = null
            var modifierAccepted = 0
            var pdfAccepted = 0
            val tick = mutableStateOf(0)
            val provider = renderWithContextMenu {
                val composerState = composer.uiState.collectAsStateWithLifecycle()
                check(tick.value >= 0)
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
                if (textModifier != null) capturedTextModifier = textModifier
                val pdfAction =
                    rememberArtifactPdfSelectionQuoteAction(liveChatTarget) { pdfAccepted += 1 }
                if (pdfAction != null) capturedPdfAction = pdfAction
                TestArtifactPreview(preview, textModifier)
            }
            waitMainIdle(5_000) { composer.uiState.value.journal != null }
            val firstModifier = checkNotNull(capturedTextModifier)
            val staleTarget = checkNotNull(capturedChatTarget)
            val stalePdfAction = checkNotNull(capturedPdfAction)
            // Recomposition keeps a stable remembered textSelectionModifier reference
            updateAndSettle { tick.value = 1 }
            assertTrue(firstModifier === capturedTextModifier)
            // Open selection menu and capture the live Quote menu item before disabling eligibility
            val menuItems = longClickMenu(provider, "deployment")
            val staleQuoteItem = checkNotNull(menuItems.firstOrNull { it.key == MenuKeys.Quote })
            // Flip enabled -> false (e.g. conversationMissing or share mode) before invoking stale
            // actions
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

    @Test
    fun markdownArtifactPreviewExcludesCodeMermaidAndTableControlsFromCopyAndQuote() {
        val kotlinSource = (1..16).joinToString("\n", postfix = "\n") { "const val step$it = $it" }
        val validMermaid = "flowchart LR\n  AlphaNode[Plan] --> BetaNode[Ship]\n"
        val invalidMermaid = "journey\n section Release\n  Check 1: 5: Team\n"
        val markdown =
            listOf(
                    "Document intro.",
                    "```kt\n$kotlinSource```",
                    "```mermaid\n$validMermaid```",
                    "```mermaid\n$invalidMermaid```",
                    "| Column | Status |\n| --- | --- |\n| Build | Green |",
                    "Document outro.",
                )
                .joinToString("\n\n")
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        val openedFullCode = mutableListOf<ConversationCodeTarget>()
        val target =
            recordingQuoteTarget("file-md-controls", "architecture.md", "art-md-controls", quoted)
        val preview =
            markdownPreview("art-md-controls", "architecture.md", "file-md-controls", markdown)
        val actions = markdownDocumentActions { openedFullCode += it }
        val provider =
            renderArtifactPreview({ preview }, target = { target }, documentActions = actions)
        awaitTextNode("Diagram source")
        awaitTextNode("Couldn’t render this diagram")
        fun assertCleanText(text: String) =
            assertSelectionContent(
                text,
                listOf("Document intro.", "Column", "Status", "Build", "Green", "Document outro."),
            )

        fun selectAllMenu(): List<TextContextMenuItem> {
            text("Document intro.").performScrollTo().performTouchInput { longClick() }
            waitMainIdle(5_000) { provider.dataProvider != null }
            return selectAll(provider, readMenuItems(provider)).second
        }
        fun assertSelectAllClean() {
            resetClipboard()
            val item = selectAllMenu().single { it.key == TextContextMenuKeys.CopyKey }
            invokeMenuItem(provider, item)
            assertCleanText(awaitClipboardUpdate())
            invokeMenuItem(provider, selectAllMenu().single { it.key == MenuKeys.Quote })
            assertCleanText(quoted.last().quote)
        }
        val controls =
            listOf("Kotlin", "Couldn’t render this diagram", "Showing 12 / 16 lines").map {
                it to text(it)
            } + ("Diagram" to compose.onAllNodesWithText("Diagram")[0])
        for ((label, node) in controls) {
            node.performScrollTo().performTouchInput { longClick() }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("Expected no selection toolbar on '$label'", provider.dataProvider)
        }
        // Before expanding the diagram's source: Select all -> Copy and Quote stay clean.
        assertSelectAllClean()
        // Expanded: the row that folds the source stays excluded and the source stays copyable.
        fun sourceNode(substring: String) =
            hasTestTag("conversation_code_source") and hasText(substring, substring = true)
        fun sourceShown(substring: String) = hasAny(sourceNode(substring))
        val sourceRow = text("Diagram source")
        sourceRow.scrollAndClick()
        waitMainIdle(5_000) { sourceShown("flowchart LR") }
        assertSelectAllClean()
        val copiedMermaid = copySelectedCode(provider, "flowchart LR")
        assertTrue(copiedMermaid.isNotBlank() && validMermaid.contains(copiedMermaid))
        val copiedCode = copySelectedCode(provider, "const val step1")
        assertTrue(copiedCode.isNotBlank() && kotlinSource.contains(copiedCode))
        // Dedicated card actions continue to work.
        resetClipboard()
        compose.onAllNodesWithContentDescription("Copy code")[0].scrollAndClick()
        assertEquals(kotlinSource, awaitClipboardUpdate())
        resetClipboard()
        val table = node(hasTableCopy).performScrollTo()
        compose.runOnIdle { table.copyTable() }
        assertEquals("Column\tStatus\nBuild\tGreen", awaitClipboardUpdate())

        text("View full code").performScrollTo().clickAndSettle()
        assertEquals(1, openedFullCode.size)
        sourceRow.scrollAndClick()
        waitMainIdle(5_000) { !sourceShown("flowchart LR") }
        sourceRow.assertExists()
    }

    @Test
    fun markdownArtifactPreviewWithoutQuoteTargetPreservesCleanCopyWithoutQuote() {
        val markdown =
            listOf(
                    "Read-only intro.",
                    "```kt\nconst val value = 1\n```",
                    "| Key | Value |\n| --- | --- |\n| Mode | Readonly |",
                )
                .joinToString("\n\n")
        val preview =
            markdownPreview("art-md-no-quote", "readonly.md", "file-md-no-quote", markdown)
        val provider =
            renderArtifactPreview({ preview }, documentActions = markdownDocumentActions())
        text("Read-only intro.").performScrollTo().performTouchInput { longClick() }
        waitMainIdle(5_000) { provider.dataProvider != null }
        val items = readMenuItems(provider)
        assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
        assertTrue(items.any { it.key == TextContextMenuKeys.SelectAllKey })
        assertFalse(items.any { it.key == MenuKeys.Quote })
        val session = FakeSession()
        updateAndSettle {
            items.single { it.key == TextContextMenuKeys.SelectAllKey }.onClick.invoke(session)
        }
        assertNotNull(provider.dataProvider)
        resetClipboard()
        val item = readMenuItems(provider).single { it.key == TextContextMenuKeys.CopyKey }
        invokeMenuItem(provider, item)
        val copied = awaitClipboardUpdate()
        for (expected in listOf("Read-only intro.", "Key", "Readonly")) {
            assertTrue(copied.contains(expected))
        }
        for (forbidden in listOf("Kotlin", "Table")) assertFalse(copied.contains(forbidden))
    }
}
