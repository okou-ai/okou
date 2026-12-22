package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposerApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.CURRENT_COMPOSER_JOURNAL_FORMAT
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerCommit
import ai.okou.android.chat.ComposerContext
import ai.okou.android.chat.ComposerFeedbackSelection
import ai.okou.android.chat.ComposerFeedbackSource
import ai.okou.android.chat.ComposerJournal
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerSync
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.ConversationTextContextMenuKeys
import ai.okou.android.chat.EditableComposerDraft
import ai.okou.android.chat.LocalFileViewer
import ai.okou.android.chat.NoOpMagnifierShadow
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.rememberReadOnlyPreviewMarkdown
import ai.okou.android.chat.textDraftPart
import ai.okou.android.own
import ai.okou.android.releaseLatches
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.textLayoutResult
import ai.okou.android.withViewModelStore
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.contextmenu.data.ProcessTextKey
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
    shadows = [NoOpMagnifierShadow::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactSelectionQuoteUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private class CapturingToolbarProvider : TextContextMenuProvider {
        var dataProvider: TextContextMenuDataProvider? = null
            private set

        private var activeSession: CompletableDeferred<Unit>? = null

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            val deferred = CompletableDeferred<Unit>()
            this.dataProvider = dataProvider
            this.activeSession = deferred
            try {
                deferred.await()
            } finally {
                if (this.dataProvider === dataProvider) this.dataProvider = null
                if (this.activeSession === deferred) this.activeSession = null
            }
        }

        fun dismiss() {
            activeSession?.complete(Unit)
        }
    }

    private class FakeSession : TextContextMenuSession {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    private fun await(condition: () -> Boolean) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun readMenuItems(provider: CapturingToolbarProvider): List<TextContextMenuItem> =
        compose.runOnIdle {
            checkNotNull(provider.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
        }

    private fun renderWithContextMenu(content: @Composable () -> Unit): CapturingToolbarProvider {
        val provider = CapturingToolbarProvider()
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalTextContextMenuToolbarProvider provides provider,
                    content = content,
                )
            }
        }
        compose.waitForIdle()
        return provider
    }

    @Composable
    private fun PreviewSurface(
        preview: ArtifactPreviewState,
        textSelectionModifier: (@Composable (SelectionState) -> Modifier)?,
        documentActions: ArtifactDocumentActions? = null,
    ) {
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
            documentActions = documentActions,
            textSelectionModifier = textSelectionModifier,
        )
    }

    private fun renderArtifactPreview(
        preview: () -> ArtifactPreviewState,
        target: @Composable () -> ArtifactQuoteTarget? = { null },
        documentActions: ArtifactDocumentActions? = null,
        onAccepted: () -> Unit = {},
    ): CapturingToolbarProvider = renderWithContextMenu {
        PreviewSurface(
            preview(),
            rememberArtifactTextSelectionModifier(target(), onAccepted),
            documentActions = documentActions,
        )
    }

    private fun resetClipboard() {
        compose.runOnIdle {
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
                .setPrimaryClip(ClipData.newPlainText("test", "__clipboard_sentinel__"))
        }
    }

    private fun clipboardText(): String? = compose.runOnIdle {
        checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()
    }

    private fun awaitClipboardUpdate(): String {
        var copied: String? = null
        await {
            copied = clipboardText()?.takeUnless { it == "__clipboard_sentinel__" }
            copied != null
        }
        return checkNotNull(copied)
    }

    private fun markdownDocumentActions(
        onOpenFullCode: (ConversationCodeTarget) -> Unit = {},
    ): ArtifactDocumentActions =
        ArtifactDocumentActions(
            media = ChatArtifactActions(open = { _, _ -> }, restoreKey = null, restored = {}),
            links = ConversationLinkActions(open = { _, _ -> }, restoreKey = null, restored = {}),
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
        val node = compose.onNodeWithText(text, substring = true)
        await { node.textLayoutResult().layoutInput.text.spanStyles.isNotEmpty() }
    }

    private fun longClickMenu(
        provider: CapturingToolbarProvider,
        text: String,
    ): List<TextContextMenuItem> {
        compose.onNodeWithText(text, substring = true).performTouchInput { longClick() }
        await { provider.dataProvider != null }
        return readMenuItems(provider)
    }

    private fun invokeMenuItem(provider: CapturingToolbarProvider, item: TextContextMenuItem) {
        val session = FakeSession()
        compose.runOnIdle { item.onClick.invoke(session) }
        await { provider.dataProvider == null }
        assertTrue(session.closed)
    }

    private fun registerProcessTextActivity(label: String) {
        val packageName = "com.example.translate"
        val className = "com.example.translate.TranslateActivity"
        val component = ComponentName(packageName, className)
        val activityInfo =
            ActivityInfo().apply {
                this.packageName = packageName
                this.name = className
                this.exported = true
                nonLocalizedLabel = label
                applicationInfo =
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        flags = ApplicationInfo.FLAG_INSTALLED
                    }
            }
        val filter =
            IntentFilter(Intent.ACTION_PROCESS_TEXT).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataType("text/plain")
            }
        val packageManager = shadowOf(compose.activity.packageManager)
        packageManager.addOrUpdateActivity(activityInfo)
        packageManager.addIntentFilterForActivity(component, filter)
    }

    private fun confirmedChat(id: String, title: String = "Chat", hidden: Boolean = false) =
        ConfirmedChat(
            id = id,
            title = title,
            sortAt = "2026-12-19T12:00:00Z",
            createdAt = "2026-12-19T12:00:00Z",
            updatedAt = "2026-12-19T12:00:00Z",
            pinnedAt = null,
            archived = false,
            renamedAt = null,
            hidden = hidden,
        )

    private fun artifactPreview(
        id: String,
        filename: String,
        fileId: String,
        content: ArtifactContent.Text,
        sourceChatId: String? = null,
        contentType: String = "text/plain",
        problem: ArtifactProblem? = null,
    ): ArtifactPreviewState {
        val item = ArtifactItem(id, filename, ArtifactKind.File, null)
        val resource =
            ArtifactResource.File(
                url = "https://cdn.okou.io/$filename",
                name = filename,
                type = contentType,
                cover = null,
                fileId = fileId,
            )
        val info = ArtifactInfo(item = item, sourceChatId = sourceChatId, resource = resource)
        val access =
            ArtifactAccess(
                url = "https://cdn.okou.io/$filename".toHttpUrl(),
                type = contentType,
                name = filename,
                fileId = fileId,
            )
        return ArtifactPreviewState(
            id = id,
            item = item,
            info = info,
            access = access,
            content = content,
            problem = problem,
        )
    }

    private fun withComposerModel(
        initialDrafts: Map<String, EditableComposerDraft> = emptyMap(),
        test: (ComposerApiFixture, ChatComposerModel) -> Unit,
    ) {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            try {
                if (initialDrafts.isNotEmpty()) {
                    val saved =
                        ComposerJournal(
                            format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                            drafts = initialDrafts,
                        )
                    assertEquals(
                        ComposerCommit.Committed,
                        runBlocking { journal.persist(fixture.identity, saved).await() },
                    )
                }
                compose.withViewModelStore { viewModels ->
                    val model =
                        viewModels.own(
                            "composer",
                            ChatComposerModel(
                                fixture.service,
                                journal,
                                fixture.identity,
                                { true },
                                {},
                                {},
                            ),
                        )
                    test(fixture, model)
                }
            } finally {
                runBlocking { journal.close() }
            }
        }
    }

    @Test
    fun markdownPreviewPrioritizesQuoteAfterCopyAndPreservesSelectAllAndProcessText() {
        registerProcessTextActivity("Translate")
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        var acceptedCount = 0
        val source =
            ComposerFeedbackSource.Artifact(
                fileId = "file-md-1",
                filenameSnapshot = "release-plan.md",
                artifactId = "art-md-1",
            )
        val target =
            ArtifactQuoteTarget(source = source) { selection, beforeNavigate ->
                quoted += selection
                beforeNavigate()
                true
            }
        val preview =
            artifactPreview(
                id = "art-md-1",
                filename = "release-plan.md",
                fileId = "file-md-1",
                content =
                    ArtifactContent.Text(
                        text = "Alpha rollout checklist",
                        markdown = ArtifactMarkdownDocument("Alpha rollout checklist"),
                    ),
                contentType = "text/markdown",
            )

        val provider =
            renderArtifactPreview({ preview }, target = { target }) { acceptedCount += 1 }

        val items = longClickMenu(provider, "Alpha")
        val copyIndex = items.indexOfFirst { it.key == TextContextMenuKeys.CopyKey }
        val quoteIndex = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Quote }
        val selectAllIndex = items.indexOfFirst {
            it.key == ConversationTextContextMenuKeys.SelectAll
        }
        val translateIndex = items.indexOfFirst {
            it.key is ConversationTextContextMenuKeys.ProcessText && it.label == "Translate"
        }

        assertTrue(copyIndex >= 0)
        assertEquals(copyIndex + 1, quoteIndex)
        assertTrue(selectAllIndex > quoteIndex)
        assertTrue(translateIndex > selectAllIndex)
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Fork })

        invokeMenuItem(provider, items[quoteIndex])
        assertEquals(1, quoted.size)
        assertEquals(1, acceptedCount)
        assertEquals(source, quoted.single().source)
        assertNull(quoted.single().eventId)
        assertNull(quoted.single().range)
        assertTrue(quoted.single().quote.isNotEmpty())
    }

    @Test
    fun codeJsonCsvAndTruncatedPlainTextExposeQuoteAndExcludeHeadersAndNotice() {
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        val source =
            ComposerFeedbackSource.Artifact(
                fileId = "file-fmt-1",
                filenameSnapshot = "sample.txt",
                artifactId = "art-fmt-1",
            )
        val target =
            ArtifactQuoteTarget(source = source) { selection, _ ->
                quoted += selection
                true
            }
        val previewState =
            mutableStateOf(
                artifactPreview(
                    id = "art-code",
                    filename = "Main.kt",
                    fileId = "file-fmt-1",
                    content =
                        ArtifactContent.Text(
                            text = "val latencyMs = 42",
                            structured =
                                ArtifactStructuredText.Code(
                                    language = "kt",
                                    label = "Kotlin",
                                    displayText = "val latencyMs = 42",
                                    copyText = "val latencyMs = 42",
                                ),
                        ),
                ),
            )
        val provider = renderArtifactPreview(previewState::value, target = { target })

        fun assertQuoteWorks(targetText: String, forbiddenHeader: String? = null) {
            val items = longClickMenu(provider, targetText)
            val copyIdx = items.indexOfFirst { it.key == TextContextMenuKeys.CopyKey }
            val quoteIdx = items.indexOfFirst { it.key == ConversationTextContextMenuKeys.Quote }
            assertTrue("Expected Copy in menu for $targetText", copyIdx >= 0)
            assertEquals("Expected Quote right after Copy for $targetText", copyIdx + 1, quoteIdx)
            val before = quoted.size
            invokeMenuItem(provider, items[quoteIdx])
            assertEquals(before + 1, quoted.size)
            if (forbiddenHeader != null) {
                assertFalse(quoted.last().quote.contains(forbiddenHeader))
            }
        }

        // 1. Source code preview
        awaitSyntaxHighlight("latencyMs")
        assertQuoteWorks("latencyMs", forbiddenHeader = "Copy code")

        // 2. Formatted JSON preview
        compose.runOnIdle {
            previewState.value =
                artifactPreview(
                    id = "art-json",
                    filename = "config.json",
                    fileId = "file-fmt-1",
                    content =
                        ArtifactContent.Text(
                            text = "{\"region\":\"us-west\"}",
                            structured =
                                ArtifactStructuredText.FormattedJson(
                                    "{\n  \"region\": \"us-west\"\n}",
                                ),
                        ),
                    contentType = "application/json",
                )
        }
        compose.waitForIdle()
        awaitSyntaxHighlight("region")
        assertQuoteWorks("region", forbiddenHeader = "Copy code")

        // 3. CSV table preview
        compose.runOnIdle {
            previewState.value =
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
                )
        }
        compose.waitForIdle()
        assertQuoteWorks("Gateway", forbiddenHeader = "Copy table")

        // 4. Truncated plain text / log preview
        compose.runOnIdle {
            previewState.value =
                artifactPreview(
                    id = "art-log",
                    filename = "server.log",
                    fileId = "file-fmt-1",
                    content =
                        ArtifactContent.Text(
                            text = "ERROR timeout waiting for worker",
                            truncation = ArtifactTextTruncation(MAX_TEXT_BYTES, 1_000_000L),
                        ),
                )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
        assertQuoteWorks("timeout", forbiddenHeader = "Showing the first")
    }

    @Test
    fun codePreviewPreservesActiveSelectionAcrossStyleOnlyRehighlightAndAppliesAfterClear() {
        val quoted = mutableListOf<ComposerFeedbackSelection>()
        val source =
            ComposerFeedbackSource.Artifact(
                fileId = "file-rehighlight-1",
                filenameSnapshot = "Main.kt",
                artifactId = "art-rehighlight-1",
            )
        val target =
            ArtifactQuoteTarget(source = source) { selection, _ ->
                quoted += selection
                true
            }
        val previewState =
            mutableStateOf(
                artifactPreview(
                    id = "art-rehighlight-1",
                    filename = "Main.kt",
                    fileId = "file-rehighlight-1",
                    content =
                        ArtifactContent.Text(
                            text = "val latencyMs = 42",
                            structured =
                                ArtifactStructuredText.Code(
                                    language = "kt",
                                    label = "Code",
                                    displayText = "val latencyMs = 42",
                                    copyText = "val latencyMs = 42",
                                ),
                        ),
                ),
            )
        val provider = renderArtifactPreview(previewState::value, target = { target })

        val codeNode = compose.onNodeWithText("latencyMs", substring = true)

        fun highlightedTokens(): List<String> {
            val annotated = codeNode.textLayoutResult().layoutInput.text
            return annotated.spanStyles.map { annotated.text.substring(it.start, it.end) }
        }

        await { highlightedTokens() == listOf("val", "42") }
        val items = longClickMenu(provider, "latencyMs")
        val quoteItem = items.first { it.key == ConversationTextContextMenuKeys.Quote }

        // Trigger a style-only re-highlight on the same displayText while selection is active.
        compose.runOnIdle {
            previewState.value =
                artifactPreview(
                    id = "art-rehighlight-1",
                    filename = "Main.kt",
                    fileId = "file-rehighlight-1",
                    content =
                        ArtifactContent.Text(
                            text = "val latencyMs = 42",
                            structured =
                                ArtifactStructuredText.Code(
                                    language = "py",
                                    label = "Code",
                                    displayText = "val latencyMs = 42",
                                    copyText = "val latencyMs = 42",
                                ),
                        ),
                )
        }
        compose.waitForIdle()
        assertNotNull(provider.dataProvider)
        assertEquals(listOf("val", "42"), highlightedTokens())

        invokeMenuItem(provider, quoteItem)
        assertEquals(1, quoted.size)
        assertEquals("latencyMs", quoted.single().quote)
        await { highlightedTokens() == listOf("42") }
    }

    @Test
    fun whitespaceAndNbspOnlySelectionOmitsQuoteAndKeepsNativeItems() {
        registerProcessTextActivity("Translate")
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
                selectionModifier = { state ->
                    capturedSelection = state
                    checkNotNull(quoteModifier).invoke(state)
                },
            )
        }
        compose.runOnIdle { capturedSelection.select(TextRange(5, 9)) }
        await { provider.dataProvider != null }
        val items = readMenuItems(provider)
        assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
        assertTrue(items.any { it.key == TextContextMenuKeys.SelectAllKey })
        assertTrue(items.any { it.key is ProcessTextKey && it.label == "Translate" })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Quote })
    }

    @Test
    fun chatQuoteAppendsMultipleArtifactPassagesPreservesDraftTextSetsFocusAndCloses() {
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
                    artifactPreview(
                        id = "art-1",
                        filename = "spec.md",
                        fileId = "file-1",
                        content =
                            ArtifactContent.Text(
                                text = "Budget target exceeded",
                                markdown = ArtifactMarkdownDocument("Budget target exceeded"),
                            ),
                        contentType = "text/markdown",
                    ),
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
            await { composer.uiState.value.journal != null }

            val firstMenu = longClickMenu(provider, "Budget")
            invokeMenuItem(
                provider,
                firstMenu.first { it.key == ConversationTextContextMenuKeys.Quote },
            )
            assertEquals(1, closedCount)

            val target = ComposerTarget(threadId = CHAT_PERSONAL)
            val afterFirst = checkNotNull(composer.uiState.value.draft(target))
            assertEquals(1, afterFirst.feedbackBlocks.size)
            assertEquals("Existing intro", afterFirst.textGaps.first().text)
            assertEquals(
                ComposerFeedbackSource.Artifact("file-1", "spec.md", "art-1"),
                afterFirst.feedbackBlocks[0].source,
            )
            assertEquals(target.key, composer.blockFocusRequest?.targetKey)
            assertEquals(afterFirst.feedbackBlocks[0].id, composer.blockFocusRequest?.blockId)

            // Quote from a second artifact into the same chat draft
            compose.runOnIdle {
                previewState.value =
                    artifactPreview(
                        id = "art-2",
                        filename = "metrics.log",
                        fileId = "file-2",
                        content = ArtifactContent.Text("Latency spike confirmed"),
                    )
            }
            compose.waitForIdle()

            val secondMenu = longClickMenu(provider, "Latency")
            invokeMenuItem(
                provider,
                secondMenu.first { it.key == ConversationTextContextMenuKeys.Quote },
            )
            assertEquals(2, closedCount)

            val afterSecond = checkNotNull(composer.uiState.value.draft(target))
            assertEquals(2, afterSecond.feedbackBlocks.size)
            assertEquals(
                ComposerFeedbackSource.Artifact("file-2", "metrics.log", "art-2"),
                afterSecond.feedbackBlocks[1].source,
            )
            assertEquals(afterSecond.feedbackBlocks[1].id, composer.blockFocusRequest?.blockId)
        }
    }

    @Test
    fun hubQuoteNavigatesToAuthorizedSourceChatAndHidesWhenSourceChatHiddenOrMissing() {
        withComposerModel { _, composer ->
            val threads = mutableStateOf(listOf(confirmedChat(CHAT_PERSONAL, "Launch Plan")))
            val hubRequests = mutableListOf<ArtifactChatSourceRequest>()
            val preview =
                artifactPreview(
                    id = "art-hub-1",
                    filename = "summary.md",
                    fileId = "file-hub-1",
                    sourceChatId = CHAT_PERSONAL,
                    content =
                        ArtifactContent.Text(
                            text = "Key milestone reached",
                            markdown = ArtifactMarkdownDocument("Key milestone reached"),
                        ),
                    contentType = "text/markdown",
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
            await { composer.uiState.value.journal != null }
            assertNotNull(resolvedTarget)

            val items = longClickMenu(provider, "milestone")
            invokeMenuItem(
                provider,
                items.first { it.key == ConversationTextContextMenuKeys.Quote },
            )
            assertEquals(1, hubRequests.size)
            assertEquals(ConversationLink.Chat(CHAT_PERSONAL, null), hubRequests.single().chat)
            assertEquals(ArtifactDocumentChatOrigin("art-hub-1"), hubRequests.single().origin)
            val draft =
                checkNotNull(composer.uiState.value.draft(ComposerTarget(threadId = CHAT_PERSONAL)))
            assertEquals(
                ComposerFeedbackSource.Artifact("file-hub-1", "summary.md", "art-hub-1"),
                draft.feedbackBlocks.single().source,
            )

            // Hidden source chat disables quoting
            compose.runOnIdle {
                threads.value = listOf(confirmedChat(CHAT_PERSONAL, "Launch Plan", hidden = true))
            }
            compose.waitForIdle()
            assertNull(resolvedTarget)

            // Missing source chat disables quoting
            compose.runOnIdle { threads.value = listOf(confirmedChat(CHAT_IN_PROJECT, "Other")) }
            compose.waitForIdle()
            assertNull(resolvedTarget)
        }
    }

    @Test
    fun chatOriginDocumentOverlayAllowsQuotingWhileHubOverlayDisablesQuoting() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            compose.withViewModelStore { store ->
                val model = compose.runOnUiThread {
                    store.own(
                        "catalog",
                        ArtifactCatalogModel(api.service.artifacts, sessionFailure = {}),
                    )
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

                val rootItem =
                    ArtifactItem(
                        fixture.checklist.id,
                        fixture.checklist.title,
                        ArtifactKind.File,
                        null,
                    )
                val overlayItem =
                    ArtifactItem(
                        fixture.summary.id,
                        fixture.summary.title,
                        ArtifactKind.File,
                        null,
                    )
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
                        backLabel = ai.okou.android.core.ui.R.string.okou_back,
                        page = page,
                        saveLauncher = saveLauncher,
                        actions =
                            rememberArtifactPreviewActions(
                                quoteHandler = stubHandler,
                                forwardQuoteToDocumentOverlay = forwardOverlay.value,
                            ),
                    )
                }
                await {
                    (model.observePreview(fixture.checklist.id).value?.content
                            as? ArtifactContent.Text)
                        ?.markdown != null
                }
                compose.waitForIdle()

                // Quoting on the root preview clears any stale restoreSourceArtifactId flag.
                compose.runOnIdle { rootPage.restoreSourceArtifactId = fixture.checklist.id }
                val rootItems = longClickMenu(provider, "release notes")
                invokeMenuItem(
                    provider,
                    rootItems.first { it.key == ConversationTextContextMenuKeys.Quote },
                )
                assertNull(rootPage.restoreSourceArtifactId)
                assertEquals(1, quoted.size)
                assertEquals(
                    fixture.checklist.id,
                    (quoted.last().source as ComposerFeedbackSource.Artifact).artifactId,
                )

                compose.runOnIdle {
                    assertTrue(
                        model.previewStore.openDocumentVisit(
                            fixture.checklist.id,
                            "link:summary",
                            overlayVisit,
                        ),
                    )
                }
                await {
                    compose
                        .onAllNodes(hasText("Positioning", substring = true))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose.waitForIdle()

                // Chat-origin overlay (forwardQuoteToDocumentOverlay = true) exposes Quote with
                // overlay's own metadata
                val chatOverlayItems = longClickMenu(provider, "Positioning")
                val quoteAction = chatOverlayItems.firstOrNull {
                    it.key == ConversationTextContextMenuKeys.Quote
                }
                assertNotNull("Expected Quote inside chat-origin document overlay", quoteAction)
                invokeMenuItem(provider, checkNotNull(quoteAction))
                assertEquals(2, quoted.size)
                assertEquals(
                    fixture.summary.id,
                    (quoted.last().source as ComposerFeedbackSource.Artifact).artifactId,
                )

                // Hub overlay (forwardQuoteToDocumentOverlay = false) hides Quote
                compose.runOnIdle { forwardOverlay.value = false }
                compose.waitForIdle()
                val hubOverlayItems = longClickMenu(provider, "Positioning")
                assertFalse(hubOverlayItems.any { it.key == ConversationTextContextMenuKeys.Quote })
            }
        }
    }

    @Test
    fun eligibilityGatesRejectDraftAttachmentsUnsupportedDraftsPendingNewChatAndDisabledHosts() {
        val attachmentLink =
            ChatAttachmentReference("file-draft-1", "draft.txt", "text/plain").attachmentPreviewId()
        assertTrue(
            isComposerDraftAttachmentPreview(
                link = attachmentLink,
                visit = null,
                focusKey = null,
            ),
        )
        assertFalse(
            isComposerDraftAttachmentPreview(
                link = attachmentLink,
                visit =
                    ArtifactPreviewVisit(
                        CHAT_PERSONAL,
                        listOf(ArtifactPreviewEntry(attachmentLink, "draft.txt")),
                        0,
                    ),
                focusKey = null,
            ),
        )
        assertFalse(
            isComposerDraftAttachmentPreview(
                link = attachmentLink,
                visit = null,
                focusKey = "link/card-1",
            ),
        )
        assertFalse(
            isComposerDraftAttachmentPreview(
                link = "https://app.okou.ai/artifacts/abc1234567.md",
                visit = null,
                focusKey = null,
            ),
        )

        val unsupportedState =
            ComposerState(
                journal = ComposerJournal(CURRENT_COMPOSER_JOURNAL_FORMAT),
                synchronization =
                    mapOf(ServerDraftTarget(CHAT_PERSONAL).key to ComposerSync.Unsupported),
            )
        assertFalse(canQuoteIntoChat(unsupportedState, CHAT_PERSONAL))

        val structuredDraftState =
            ComposerState(
                journal =
                    ComposerJournal(
                        format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                        drafts =
                            mapOf(
                                ServerDraftTarget(CHAT_PERSONAL).key to
                                    EditableComposerDraft(
                                        structuredParts = listOf(textDraftPart("complex")),
                                    ),
                            ),
                    ),
            )
        assertFalse(canQuoteIntoChat(structuredDraftState, CHAT_PERSONAL))

        // Pending first send for a new chat disables quoting into that pending thread ID
        val holdSend = CountDownLatch(1)
        val sendEntered = CountDownLatch(1)
        withComposerModel { fixture, composer ->
            fixture.beforeSendReturn = {
                sendEntered.countDown()
                holdSend.await(5, TimeUnit.SECONDS)
            }
            releaseLatches(holdSend) {
                compose.runOnUiThread { composer.open(ComposerTarget()) }
                compose.setContent { OkouTheme {} }
                await {
                    composer.uiState.value.journal != null &&
                        composer.uiState.value.context == ComposerContext.Ready
                }
                compose.runOnUiThread {
                    composer.edit(ComposerTarget(), "First prompt")
                    composer.send(ComposerTarget())
                }
                assertTrue(sendEntered.await(5, TimeUnit.SECONDS))
                await {
                    composer.uiState.value.journal?.entries?.values?.any {
                        it.pending?.firstInput != null
                    } == true
                }
                val pendingThreadId =
                    checkNotNull(
                        composer.uiState.value.journal
                            ?.entries
                            ?.values
                            ?.firstOrNull { it.pending?.firstInput != null }
                            ?.pending
                            ?.threadId,
                    )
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
        compose.setContent {
            OkouTheme {
                action = rememberArtifactPdfSelectionQuoteAction(target) { accepted += 1 }
            }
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
        assertEquals(1, received.size)
        assertEquals("Key takeaway", received.single().quote)
        assertEquals(source, received.single().source)
        assertEquals(1, accepted)

        shouldAccept = false
        assertFalse(resolved.onQuote("Rejected passage"))
        assertEquals(1, accepted)
    }

    @Test
    fun localFileViewerNeverExposesQuoteAction() {
        val localFile =
            temporary.newFile("draft-note.txt").apply { writeText("Unsent local draft text") }
        val localProvider = renderWithContextMenu {
            LocalFileViewer(
                item =
                    LocalFilePreviewItem(
                        accessKey = "local-1",
                        kind = LocalFilePreviewKind.Document,
                        filename = "draft-note.txt",
                        contentType = "text/plain",
                        size = localFile.length(),
                        file = LocalFileState.Ready(localFile),
                    ),
                wide = false,
                onBack = {},
            )
        }
        await {
            compose
                .onAllNodes(hasText("Unsent local draft text"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        val localItems = longClickMenu(localProvider, "Unsent")
        assertTrue(localItems.any { it.key == TextContextMenuKeys.CopyKey })
        assertFalse(localItems.any { it.key == ConversationTextContextMenuKeys.Quote })
    }

    @Test
    fun zipEntryScreenNeverExposesQuoteAction() {
        val zipFile = temporary.newFile("bundle.zip")
        zipFile.writeBytes(textZip("notes.txt" to "Archived entry text"))
        val index =
            checkNotNull(
                (ZipArchiveReader.inspect(file = zipFile, format = ArchiveFormat.Zip)
                        as? ZipInspectResult.Ready)
                    ?.index,
            )
        val overlays =
            PreviewOverlayStack(
                createDir = { temporary.newFolder("entry-$it") },
                deleteDirs = { dirs -> dirs.forEach { it.deleteRecursively() } },
            )
        assertTrue(
            overlays.openArchive(
                "art-zip-1",
                zipFile.name,
                ArtifactContent.Zip(zipFile, index),
                0,
                false,
                false,
            ),
        )
        val zipProvider = renderWithContextMenu {
            PreviewOverlayHost(
                overlays = overlays,
                wide = false,
                markdown = rememberReadOnlyPreviewMarkdown(),
                exportAccess = { { true } },
            ) {}
        }
        await {
            compose.onAllNodes(hasText("Archived entry text")).fetchSemanticsNodes().isNotEmpty()
        }
        val zipItems = longClickMenu(zipProvider, "Archived")
        assertTrue(zipItems.any { it.key == TextContextMenuKeys.CopyKey })
        assertFalse(zipItems.any { it.key == ConversationTextContextMenuKeys.Quote })
    }

    @Test
    fun staleClickRejectsAfterChatQuoteDisabledOrTargetCleared() {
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
                PreviewSurface(preview, textModifier)
            }
            await { composer.uiState.value.journal != null }
            val firstModifier = checkNotNull(capturedTextModifier)
            val staleTarget = checkNotNull(capturedChatTarget)
            val stalePdfAction = checkNotNull(capturedPdfAction)

            // Recomposition keeps a stable remembered textSelectionModifier reference
            compose.runOnIdle { tick.value = 1 }
            compose.waitForIdle()
            assertTrue(firstModifier === capturedTextModifier)

            // Open selection menu and capture the live Quote menu item before disabling eligibility
            val menuItems = longClickMenu(provider, "deployment")
            val staleQuoteItem =
                checkNotNull(
                    menuItems.firstOrNull { it.key == ConversationTextContextMenuKeys.Quote },
                )

            // Flip enabled -> false (e.g. conversationMissing or share mode) before invoking stale
            // actions
            compose.runOnIdle { enabledState.value = false }
            compose.waitForIdle()

            // Stale chat target rejects without mutating draft or firing onQuoteAccepted
            assertFalse(
                staleTarget.onQuote(
                    ComposerFeedbackSelection(quote = "deployment", source = staleTarget.source),
                ) {
                    modifierAccepted += 1
                },
            )
            // Stale PDF action rejects both canQuote and onQuote
            assertFalse(stalePdfAction.canQuote("deployment"))
            assertFalse(stalePdfAction.onQuote("deployment"))
            // Stale Compose menu item click closes session without quoting
            val session = FakeSession()
            compose.runOnIdle { staleQuoteItem.onClick.invoke(session) }
            assertTrue(session.closed)

            assertNull(composer.uiState.value.draft(ComposerTarget(threadId = CHAT_PERSONAL)))
            assertEquals(0, chatAccepted)
            assertEquals(0, modifierAccepted)
            assertEquals(0, pdfAccepted)
        }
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
        val source =
            ComposerFeedbackSource.Artifact(
                fileId = "file-md-controls",
                filenameSnapshot = "architecture.md",
                artifactId = "art-md-controls",
            )
        val target =
            ArtifactQuoteTarget(source = source) { selection, beforeNavigate ->
                quoted += selection
                beforeNavigate()
                true
            }
        val preview =
            artifactPreview(
                id = "art-md-controls",
                filename = "architecture.md",
                fileId = "file-md-controls",
                content =
                    ArtifactContent.Text(
                        text = markdown,
                        markdown = ArtifactMarkdownDocument(markdown),
                    ),
                contentType = "text/markdown",
            )
        val actions = markdownDocumentActions { openedFullCode += it }
        val provider =
            renderArtifactPreview({ preview }, target = { target }, documentActions = actions)

        await { compose.onAllNodes(hasText("Show source")).fetchSemanticsNodes().isNotEmpty() }
        await {
            compose
                .onAllNodes(hasText("Couldn’t render this diagram"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }

        val forbiddenLabels =
            listOf(
                "Kotlin",
                "Mermaid",
                "Table",
                "Show source",
                "Hide source",
                "Couldn’t render this diagram",
                "Showing 12 / 16 lines",
                "View full code",
            )

        fun assertCleanText(text: String) {
            assertTrue("Expected intro prose in: $text", text.contains("Document intro."))
            assertTrue("Expected table header Column in: $text", text.contains("Column"))
            assertTrue("Expected table header Status in: $text", text.contains("Status"))
            assertTrue("Expected table cell Build in: $text", text.contains("Build"))
            assertTrue("Expected table cell Green in: $text", text.contains("Green"))
            assertTrue("Expected outro prose in: $text", text.contains("Document outro."))
            for (label in forbiddenLabels) {
                assertFalse("Control label '$label' leaked into: $text", text.contains(label))
            }
        }

        fun selectAllMenu(): List<TextContextMenuItem> {
            compose.onNodeWithText("Document intro.").performScrollTo().performTouchInput {
                longClick()
            }
            await { provider.dataProvider != null }
            val selectAll =
                readMenuItems(provider).single {
                    it.key == ConversationTextContextMenuKeys.SelectAll
                }
            val session = FakeSession()
            compose.runOnIdle { selectAll.onClick.invoke(session) }
            compose.waitForIdle()
            assertNotNull(provider.dataProvider)
            return readMenuItems(provider)
        }

        for (controlText in
            listOf(
                "Kotlin",
                "Table",
                "Couldn’t render this diagram",
                "Showing 12 / 16 lines",
            )) {
            compose.onNodeWithText(controlText).performScrollTo().performTouchInput { longClick() }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("Expected no selection toolbar on '$controlText'", provider.dataProvider)
        }
        compose.onAllNodesWithText("Mermaid")[0].performScrollTo().performTouchInput { longClick() }
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("Expected no selection toolbar on 'Mermaid'", provider.dataProvider)

        // Before expanding Mermaid source: Select all -> Copy and Quote stay clean.
        resetClipboard()
        invokeMenuItem(provider, selectAllMenu().single { it.key == TextContextMenuKeys.CopyKey })
        assertCleanText(awaitClipboardUpdate())

        invokeMenuItem(
            provider,
            selectAllMenu().single { it.key == ConversationTextContextMenuKeys.Quote },
        )
        assertCleanText(quoted.last().quote)

        // Expand Mermaid source: Hide source stays excluded and expanded source stays copyable.
        compose.onNodeWithText("Show source").performScrollTo().performClick()
        await { compose.onAllNodes(hasText("Hide source")).fetchSemanticsNodes().isNotEmpty() }

        resetClipboard()
        invokeMenuItem(provider, selectAllMenu().single { it.key == TextContextMenuKeys.CopyKey })
        assertCleanText(awaitClipboardUpdate())

        invokeMenuItem(
            provider,
            selectAllMenu().single { it.key == ConversationTextContextMenuKeys.Quote },
        )
        assertCleanText(quoted.last().quote)

        fun copySelectedCode(substring: String): String {
            resetClipboard()
            compose
                .onNode(
                    hasTestTag("conversation_code_source") and hasText(substring, substring = true),
                )
                .performScrollTo()
                .performTouchInput { longClick(Offset(16.dp.toPx(), 10.dp.toPx())) }
            await { provider.dataProvider != null }
            val copyItem = readMenuItems(provider).single { it.key == TextContextMenuKeys.CopyKey }
            val session = FakeSession()
            compose.runOnIdle { copyItem.onClick.invoke(session) }
            assertTrue(session.closed)
            val copied = awaitClipboardUpdate()
            provider.dismiss()
            await { provider.dataProvider == null }
            return copied
        }

        val copiedMermaid = copySelectedCode("flowchart LR")
        assertTrue(copiedMermaid.isNotBlank() && validMermaid.contains(copiedMermaid))

        val copiedCode = copySelectedCode("const val step1")
        assertTrue(copiedCode.isNotBlank() && kotlinSource.contains(copiedCode))

        // Dedicated card actions continue to work.
        resetClipboard()
        compose.onAllNodesWithContentDescription("Copy code")[0].performScrollTo().performClick()
        assertEquals(kotlinSource, awaitClipboardUpdate())

        resetClipboard()
        compose.onNodeWithContentDescription("Copy table").performScrollTo().performClick()
        assertEquals("Column\tStatus\nBuild\tGreen", awaitClipboardUpdate())

        compose.onNodeWithText("View full code").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(1, openedFullCode.size)

        compose.onNodeWithText("Hide source").performScrollTo().performClick()
        await { compose.onAllNodes(hasText("Show source")).fetchSemanticsNodes().isNotEmpty() }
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
            artifactPreview(
                id = "art-md-no-quote",
                filename = "readonly.md",
                fileId = "file-md-no-quote",
                content =
                    ArtifactContent.Text(
                        text = markdown,
                        markdown = ArtifactMarkdownDocument(markdown),
                    ),
                contentType = "text/markdown",
            )
        val provider =
            renderArtifactPreview(
                { preview },
                target = { null },
                documentActions = markdownDocumentActions(),
            )
        compose.onNodeWithText("Read-only intro.").performScrollTo().performTouchInput {
            longClick()
        }
        await { provider.dataProvider != null }
        val items = readMenuItems(provider)
        assertTrue(items.any { it.key == TextContextMenuKeys.CopyKey })
        assertTrue(items.any { it.key == TextContextMenuKeys.SelectAllKey })
        assertFalse(items.any { it.key == ConversationTextContextMenuKeys.Quote })

        val session = FakeSession()
        compose.runOnIdle {
            items.single { it.key == TextContextMenuKeys.SelectAllKey }.onClick.invoke(session)
        }
        compose.waitForIdle()
        assertNotNull(provider.dataProvider)
        resetClipboard()
        invokeMenuItem(
            provider,
            readMenuItems(provider).single { it.key == TextContextMenuKeys.CopyKey },
        )
        val copied = awaitClipboardUpdate()
        assertTrue(copied.contains("Read-only intro."))
        assertTrue(copied.contains("Key"))
        assertTrue(copied.contains("Readonly"))
        assertFalse(copied.contains("Kotlin"))
        assertFalse(copied.contains("Table"))
    }
}
