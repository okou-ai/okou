package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.HtmlSizeKey
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.chat.MarkdownHtmlPreviewHost
import ai.okou.android.chat.startChatWebView
import ai.okou.android.core.markdown.R as MarkdownR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.resolvePalette
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.textLayoutResult
import android.content.ClipboardManager
import android.os.Looper
import android.util.AndroidRuntimeException
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ArtifactMarkdownHtmlPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun markdownPreview(
        id: String,
        source: String,
        inlineImages: Boolean = true,
    ): Pair<ArtifactPreviewState, ArtifactMarkdownDocument> {
        val document = ArtifactMarkdownDocument(source, inlineImages = inlineImages)
        val item = ArtifactItem(id, "Report", ArtifactKind.File, null)
        return ArtifactPreviewState(id, item, content = ArtifactContent.Text(source, document)) to
            document
    }

    @Composable
    private fun PreviewUnderTest(
        preview: ArtifactPreviewState,
        position: ScrollState = rememberScrollState(),
        active: Boolean = true,
        paging: Boolean = false,
    ) {
        ArtifactPreview(
            source = ViewerMediaSource.Artifact(preview, model = null),
            position = position,
            wide = false,
            sourceChat = null,
            restoreSourceFocus = false,
            onSourceFocusRestored = {},
            onSource = {},
            chrome = ViewerPageChrome(),
            onBrowserLaunchFailure = null,
            active = active,
            paging = paging,
        )
    }

    @Composable
    private fun rememberSeededHtmlHost(
        document: ArtifactMarkdownDocument,
        html: String,
        onStart: () -> CompletableDeferred<Boolean>,
    ): MarkdownHtmlPreviewHost {
        val density = LocalDensity.current
        return remember {
            MarkdownHtmlPreviewHost { onStart() }
                .also {
                    with(density) {
                        it.heights.put(
                            HtmlSizeKey(
                                "document/${document.revision.hex()}/0",
                                html.hashCode(),
                                200.dp.roundToPx(),
                            ),
                            132.dp.roundToPx(),
                        )
                    }
                }
        }
    }

    private fun waitTagCount(tag: String, count: Int) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == count
        }
    }

    private fun loadSummaryModel(
        api: ChatListApiFixture,
        fixture: ArtifactApiFixture,
    ): Pair<ArtifactCatalogModel, ArtifactMarkdownContent> {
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
        val document =
            checkNotNull(
                (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                    ?.markdown,
            )
        return model to document
    }

    private fun setPreviewContent(
        dark: Boolean = false,
        host: @Composable () -> MarkdownHtmlPreviewHost? = {
            remember { MarkdownHtmlPreviewHost { CompletableDeferred(true) } }
        },
        lifecycle: LifecycleOwner? = null,
        interactive: (() -> Boolean)? = null,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            OkouTheme(dark = dark) {
                val provided = buildList {
                    add(LocalMarkdownHtmlPreview provides host())
                    if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
                    if (interactive != null) {
                        add(LocalDestinationInteractive provides interactive())
                    }
                }
                CompositionLocalProvider(*provided.toTypedArray(), content = content)
            }
        }
    }

    @Composable
    private fun SummarySelectionPreview(
        model: ArtifactCatalogModel,
        page: ArtifactPageState,
        selectedId: String,
    ) {
        val saveLauncher = rememberArtifactSaveLauncher(model, page)
        ArtifactSelectionPreview(
            model = model,
            page = page,
            selectedId = selectedId,
            wide = false,
            saveLauncher = saveLauncher,
            onBack = {},
            backLabel = UiR.string.okou_back,
            actions = rememberArtifactPreviewActions(),
        )
    }

    @Test
    fun findInRemoteMarkdownSkipsImageAndHtmlContentsUntilSourceIsShown() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val images = InlineImageFixture(api).apply { install(earlier = false) }
            val previous = api.commandResponse
            val source =
                """
                Before mark ![mark](/artifacts/${images.readyReference}) after mark

                ```html-preview
                <p>mark</p>
                ```
            """
                    .trimIndent()
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse().setBody(source)
                } else previous(request)
            }
            val (model, document) = loadSummaryModel(api, fixture)
            assertTrue(document.hasInlineMedia)
            val enabled = mutableStateOf(true)
            val host = MarkdownHtmlPreviewHost { CompletableDeferred(true) }
            val page = ArtifactPageState()
            setPreviewContent(host = { host.takeIf { enabled.value } }, interactive = { true }) {
                SummarySelectionPreview(model, page, fixture.summary.id)
            }
            compose.waitUntilExactlyOneExists(hasTestTag("conversation_html_preview"), 5_000)
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
            compose.onNodeWithText("Find").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
            compose.onNodeWithTag("artifact_find_input").performTextInput("mark")
            compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)
            compose.runOnIdle { enabled.value = false }
            compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)
            compose.runOnIdle { enabled.value = true }
            compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)
        }
    }

    @Test
    fun closedHtmlPreviewFencesRenderUnderSwitchAndImmediatelyFallBackWhenDisabled() {
        val source =
            """
            Summary prose

            ```html-preview
            <p>Metric</p>
            ```

            > ~~~html-preview
            > <p>Quoted</p>
            > ~~~

            ```html-preview
            ```

            ```html
            <p>Plain html</p>
            ```

            ```html-preview
            <p>Unclosed</p>
            """
                .trimIndent()
        val (preview, document) = markdownPreview("report-1", source)
        assertTrue(document.hasHtmlPreviews)
        assertFalse(ArtifactMarkdownDocument("```html-preview\n   \n```").hasHtmlPreviews)
        val enabled = mutableStateOf(true)
        val host = MarkdownHtmlPreviewHost { CompletableDeferred(true) }
        setPreviewContent(host = { host.takeIf { enabled.value } }) { PreviewUnderTest(preview) }
        waitTagCount("conversation_html_preview", 2)
        compose.onAllNodesWithTag("conversation_html_preview").assertCountEquals(2)
        compose.onAllNodesWithTag("conversation_code_card").assertCountEquals(2)
        compose.onNodeWithText("Summary prose").assertIsDisplayed()

        // Turning the switch off immediately shows code cards for the same cached document.
        compose.runOnIdle { enabled.value = false }
        waitTagCount("conversation_code_card", 4)
        compose.onAllNodesWithTag("conversation_html_preview").assertCountEquals(0)
        compose.onAllNodesWithTag("conversation_html_placeholder").assertCountEquals(0)
        compose.onNodeWithText("<p>Metric</p>", substring = true).assertIsDisplayed()
        compose.onNodeWithText("<p>Quoted</p>", substring = true).assertIsDisplayed()

        // Re-enabling restores the static HTML previews without re-parsing.
        compose.runOnIdle { enabled.value = true }
        waitTagCount("conversation_html_preview", 2)
        compose.onAllNodesWithTag("conversation_code_card").assertCountEquals(2)
    }

    @Test
    fun denseReportDefersStartupDuringVerticalScrollAndHorizontalPagingAndMountsVisibleOnly() {
        val source = (0 until 12).joinToString("\n\n") { "```html-preview\n<p>$it</p>\n```" }
        val (preview, _) = markdownPreview("dense-report", source)
        val scroll = ScrollState(0)
        val stopped = CompletableDeferred<Unit>()
        val startup = CompletableDeferred<Boolean>()
        val paging = mutableStateOf(true)
        var starts = 0
        val host = MarkdownHtmlPreviewHost {
            starts++
            startup
        }
        setPreviewContent(host = { host }) {
            LaunchedEffect(scroll) { scroll.scroll { stopped.await() } }
            Box(Modifier.width(260.dp).height(140.dp)) {
                PreviewUnderTest(preview, position = scroll, paging = paging.value)
            }
        }
        compose.onAllNodesWithTag("conversation_html_placeholder").assertCountEquals(12)
        // A long gesture can admit a chat card, but a report must still wait for both axes.
        compose.mainClock.advanceTimeBy(250)
        compose.runOnIdle {
            assertTrue(scroll.isScrollInProgress)
            assertEquals(0, starts)
            stopped.complete(Unit)
        }
        // Horizontal pager drag continues deferring startup after vertical scroll settles.
        compose.mainClock.advanceTimeBy(250)
        compose.runOnIdle {
            assertFalse(scroll.isScrollInProgress)
            assertEquals(0, starts)
            paging.value = false
        }
        compose.waitUntil(5_000) { compose.runOnIdle { starts == 1 } }
        compose.onAllNodesWithTag("conversation_html_preview").assertCountEquals(0)

        compose.runOnIdle { startup.complete(true) }
        compose.waitUntil(5_000) {
            compose
                .onAllNodesWithTag("conversation_html_preview")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        val mounted =
            compose.onAllNodesWithTag("conversation_html_preview").fetchSemanticsNodes().size
        assertTrue("Expected only visible cards to mount, got $mounted", mounted in 1..3)
    }

    @Test
    fun passiveNeighborAndUnderlayPreserveCachedHeightWithoutStartingWebView() {
        val html = "<p>Metric</p>\n"
        val (preview, document) = markdownPreview("neighbor-report", "```html-preview\n$html```")
        val lifecycle = TestLifecycleOwner(Lifecycle.State.STARTED)
        val active = mutableStateOf(false)
        var starts = 0
        val startup = CompletableDeferred(true)
        setPreviewContent(
            host = {
                rememberSeededHtmlHost(document, html) {
                    starts++
                    startup
                }
            },
            lifecycle = lifecycle,
            interactive = { active.value },
        ) {
            Box(Modifier.width(240.dp).height(300.dp)) {
                PreviewUnderTest(preview, active = active.value)
            }
        }
        compose.onNodeWithTag("conversation_html_placeholder").assertHeightIsEqualTo(132.dp)
        compose.onAllNodesWithTag("conversation_html_preview").assertCountEquals(0)
        assertEquals(0, starts)

        compose.runOnIdle {
            active.value = true
            lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_html_preview"), 5_000)
        assertEquals(1, starts)
    }

    @Test
    fun hostRetainsHeightAcrossRemountsAndLocalDraftRemainsSourceOnly() {
        val html = "<p>Stable</p>\n"
        val first = markdownPreview("first", "```html-preview\n$html```")
        val second = markdownPreview("second", "Intro\n\n```html-preview\n$html```")
        val draft = markdownPreview("draft", "```html-preview\n$html```", inlineImages = false)
        assertFalse(draft.second.hasHtmlPreviews)

        val shown = mutableStateOf(true)
        val width = mutableStateOf(240.dp)
        val current = mutableStateOf(first.first)
        val startup = CompletableDeferred<Boolean>()
        var starts = 0
        setPreviewContent(
            host = {
                rememberSeededHtmlHost(first.second, html) {
                    starts++
                    startup
                }
            },
        ) {
            if (shown.value) {
                Box(Modifier.width(width.value).height(320.dp)) { PreviewUnderTest(current.value) }
            }
        }
        val slot = compose.onNodeWithTag("conversation_html_placeholder")
        slot.assertHeightIsEqualTo(132.dp)

        // Simulating an overlay push/pop or pager eviction preserves the cached height on remount.
        compose.runOnIdle { shown.value = false }
        compose.waitForIdle()
        compose.runOnIdle { shown.value = true }
        slot.assertHeightIsEqualTo(132.dp)

        // Width changes ignore stale width entries, and returning to the original width restores
        // it.
        compose.runOnIdle { width.value = 200.dp }
        slot.assertHeightIsEqualTo(96.dp)
        compose.runOnIdle { width.value = 240.dp }
        slot.assertHeightIsEqualTo(132.dp)

        // A different document revision uses its own height scope and does not collide, while
        // reusing the workspace host's single memoized WebView startup across remounts/pages.
        compose.runOnIdle { current.value = second.first }
        slot.assertHeightIsEqualTo(96.dp)
        compose.runOnIdle { assertEquals(1, starts) }

        // Unsent local drafts (inlineImages = false) render only as code cards even when enabled.
        compose.runOnIdle { current.value = draft.first }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_code_card"), 5_000)
        compose.onAllNodesWithTag("conversation_html_placeholder").assertCountEquals(0)
        compose.onAllNodesWithTag("conversation_html_preview").assertCountEquals(0)
    }

    @Test
    @Config(shadows = [MissingReportWebViewProvider::class])
    fun missingSystemWebViewProviderFallsBackToReadableCode() {
        val (preview, _) = markdownPreview("offline-report", "```html-preview\n<p>Offline</p>\n```")
        setPreviewContent(
            host = {
                val context = LocalContext.current
                remember(context) { MarkdownHtmlPreviewHost { startChatWebView(context) } }
            },
        ) {
            PreviewUnderTest(preview)
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_code_card"), 5_000)
        compose.onNodeWithText("<p>Offline</p>", substring = true).assertIsDisplayed()
        compose.onAllNodesWithTag("conversation_html_placeholder").assertCountEquals(0)
        compose.onAllNodesWithTag("conversation_html_preview").assertCountEquals(0)
    }

    @Test
    fun managedImageResolvesInDocumentScopeExternalImageFallsBackAndOverlayRendersPreview() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val images = InlineImageFixture(api).apply { install(earlier = false) }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/summary" ->
                        MockResponse()
                            .setBody(
                                """
                                ```html-preview
                                <img src="/artifacts/${images.readyReference}">
                                <p>Authorized</p>
                                ```

                                ```html-preview
                                <img src="https://example.invalid/tracker.png">
                                <p>External</p>
                                ```

                                [Checklist](/artifacts/checklist1.md)
                                """
                                    .trimIndent(),
                            )
                    "/artifact-bytes/checklist" ->
                        MockResponse().setBody("```html-preview\n<p>Overlay card</p>\n```")
                    else -> previous(request)
                }
            }
            val (model, summaryDoc) = loadSummaryModel(api, fixture)
            assertFalse(summaryDoc.hasInlineMedia)
            assertTrue(summaryDoc.hasHtmlPreviews)

            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            val shown = mutableStateOf(true)
            val page = ArtifactPageState()
            setPreviewContent(lifecycle = lifecycle, interactive = { true }) {
                if (shown.value) {
                    SummarySelectionPreview(model, page, fixture.summary.id)
                }
            }
            compose.waitUntilExactlyOneExists(hasTestTag("conversation_html_preview"), 5_000)
            compose.waitUntilExactlyOneExists(hasTestTag("conversation_code_card"), 5_000)
            compose.onNodeWithText("tracker.png", substring = true).assertIsDisplayed()
            assertEquals(listOf(images.readyReference), images.references.toList())

            // Resuming an html-preview-only report marks its document image scope for
            // revalidation, so returning from STARTED to RESUMED rechecks authorization.
            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            compose.runOnIdle { shown.value = false }
            compose.waitForIdle()
            compose.runOnIdle { shown.value = true }
            compose.waitForIdle()
            compose.onAllNodesWithTag("conversation_html_preview").assertCountEquals(0)
            assertEquals(listOf(images.readyReference), images.references.toList())

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
            compose.waitUntilExactlyOneExists(hasTestTag("conversation_html_preview"), 5_000)
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    shadowOf(Looper.getMainLooper()).idle()
                    images.references.count { it == images.readyReference } >= 2
                }
            }

            // Linked Markdown artifacts opened in the single-level overlay also render
            // html-preview.
            compose.onNodeWithText("Checklist").performFirstLinkClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.previewStore.documentOverlay is ArtifactDocumentOverlay.Visit
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithTag("conversation_html_preview").fetchSemanticsNodes().size ==
                    1 &&
                    compose
                        .onAllNodesWithTag("conversation_code_card")
                        .fetchSemanticsNodes()
                        .isEmpty()
            }
        }
    }

    private fun assertCopySelection(text: String) {
        val word = compose.onNodeWithText(text)
        word.performMouseInput { doubleClick() }
        word.performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.C)
            keyUp(Key.CtrlLeft)
        }
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        compose.waitUntil(5_000) {
            compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == text }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    private fun openFind(source: String) {
        val document = ArtifactMarkdownDocument(source)
        val actions =
            ArtifactDocumentActions(
                media = ChatArtifactActions({ _, _ -> }, null, {}),
                links = ConversationLinkActions({ _, _ -> }, null, {}),
                code = ConversationCodeActions({ _, _ -> }, null, {}, {}),
            )
        lateinit var find: PreviewFindController
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                OkouTheme(dark = true) {
                    find = rememberPreviewFindController(document)
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find,
                            wide = false,
                            expanded = false,
                            wideDetailInset = false,
                        ) {}
                        ArtifactReadingPreviewFrame(
                            header = null,
                            wide = false,
                            saveResult = null,
                            sharing = false,
                            shareSnackbar = null,
                            modifier = Modifier.weight(1f),
                        ) {
                            ArtifactTextPreviewBody(
                                text = source,
                                markdown = document,
                                interactiveActive = true,
                                documentActions = actions,
                                truncation = ArtifactTextTruncation(256L * 1024, 400L * 1024),
                                find = find,
                            )
                        }
                    }
                }
            }
        }
        compose.runOnIdle { find.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar_two_row"), 5_000)
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
        compose.onNodeWithTag("artifact_find_input").performTextInput("hit")
    }

    @OptIn(ExperimentalTestApi::class)
    private fun expectVisibleHit(counter: String, target: SemanticsNodeInteraction) {
        compose.waitUntilExactlyOneExists(hasText(counter), 5_000)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
        compose.waitUntil(5_000) {
            val layout = target.textLayoutResult()
            val text = layout.layoutInput.text
            val active =
                text.spanStyles.lastOrNull {
                    it.item.background == colors.primary && it.item.color == colors.onPrimary
                } ?: return@waitUntil false
            assertTrue(
                text.text.substring(active.start, active.end).equals("hit", ignoreCase = true),
            )
            val node = target.fetchSemanticsNode()
            val center = node.positionInRoot + layout.getBoundingBox(active.start).center
            node.boundsInRoot.contains(center)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp", fontScale = 2f)
    fun compactWidthLargeFontScaleDarkThemeKeepsProseSelectableAlongsideHtmlPreview() {
        val source =
            "Selectable\n\n```html-preview\n<p>Revenue 24%</p>\n```\n\n" +
                "Details\n\n".repeat(12) +
                "Tail"
        val (preview, _) = markdownPreview("compact-dark", source)
        setPreviewContent(dark = true) { PreviewUnderTest(preview) }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_html_preview"), 5_000)
        compose.onNodeWithText("Selectable").assertIsDisplayed()
        assertCopySelection("Selectable")
        compose.onNodeWithText("Tail").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rtlTableKeepsReadingOrderAndProseRemainsSelectableAtLargeFontScale() {
        val source =
            "Selectable\n\n| رقم | اسم |\n|---|---|\n|1|علي|\n\n" +
                "فقرة\n\n".repeat(12) +
                "النهاية"
        val (preview, _) = markdownPreview("review", source)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme(dark = true) { PreviewUnderTest(preview) }
            }
        }
        val first = compose.onNodeWithText("رقم").assertIsDisplayed().getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("اسم").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(first.left >= second.right)
        assertCopySelection("Selectable")
        compose.onNodeWithText("النهاية").performScrollTo().assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun navigationRevealsOffscreenTableCellAndCodeRangeAndWrapsToHeading() {
        val source = buildString {
            appendLine("# HIT start")
            appendLine()
            repeat(14) { appendLine("Filler $it\n") }
            appendLine("| A | B | C | D | E | Result |")
            appendLine("| - | - | - | - | - | - |")
            appendLine("| 1 | 2 | 3 | 4 | 5 | Hit cell |")
            appendLine()
            appendLine("~~~kotlin")
            appendLine("val longLine = " + "x".repeat(65) + "\thit")
            repeat(11) { appendLine("val n$it = $it") }
            appendLine("hit only in Full Code")
            appendLine("~~~")
        }
        openFind(source)
        val heading = compose.onNodeWithText("HIT start", useUnmergedTree = true)
        val cell = compose.onNodeWithText("Hit cell", useUnmergedTree = true)
        val code = compose.onNodeWithTag("conversation_code_source")
        expectVisibleHit("1 / 3", heading)
        compose.onNodeWithTag("artifact_find_next").performClick()
        expectVisibleHit("2 / 3", cell)
        compose.onNodeWithTag("artifact_find_next").performClick()
        expectVisibleHit("3 / 3", code)
        compose.onNodeWithTag("artifact_find_next").performClick()
        expectVisibleHit("1 / 3", heading)
        compose.onNodeWithTag("artifact_text_truncation_notice").assertExists()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun previousSkipsMathAndDividerAndHighlightsNestedLinkAfterSwatch() {
        openFind(
            """
            # hit title

            > hit quote
            >
            > - #336699 \(hit\) ~~[\(hit\) Hit link](https://example.com/hit)~~

            ---

            \[hit\]
            """
                .trimIndent(),
        )
        expectVisibleHit("1 / 3", compose.onNodeWithText("hit title", useUnmergedTree = true))
        compose.onNodeWithTag("artifact_find_prev").performClick()
        expectVisibleHit(
            "3 / 3",
            compose.onNodeWithText("Hit link", substring = true, useUnmergedTree = true),
        )
        compose.onNodeWithTag("artifact_find_prev").performClick()
        expectVisibleHit("2 / 3", compose.onNodeWithText("hit quote", useUnmergedTree = true))
        compose.onNodeWithTag("artifact_find_input").performTextReplacement("absent")
        compose.waitUntilExactlyOneExists(hasText("0 / 0"), 5_000)
        compose.onNodeWithTag("artifact_find_next").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithTag("artifact_find_count").assertDoesNotExist()
        compose.onNodeWithTag("artifact_text_truncation_notice").assertExists()
    }

    @Test
    fun fallbackHtmlPreviewRestoresFullCodeFocusOnReturn() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            val longExternalHtml = buildString {
                appendLine("```html-preview")
                appendLine("""<img src="https://example.invalid/tracker.png">""")
                repeat(20) { index -> appendLine("<p>Line $index</p>") }
                append("```")
            }
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse().setBody(longExternalHtml)
                } else previous(request)
            }
            val (model, _) = loadSummaryModel(api, fixture)
            val page = ArtifactPageState()
            val viewCodeLabel = compose.activity.getString(MarkdownR.string.conversation_code_view)
            setPreviewContent(interactive = { true }) {
                SummarySelectionPreview(model, page, fixture.summary.id)
            }
            compose.waitUntilExactlyOneExists(hasTestTag("conversation_code_card"), 5_000)
            compose.onNodeWithText(viewCodeLabel).performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.previewStore.documentOverlay is ArtifactDocumentOverlay.FullCode
            }
            compose.runOnUiThread { model.previewStore.closeDocumentOverlay() }
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    shadowOf(Looper.getMainLooper()).idle()
                    model.previewStore.documentOverlay == null &&
                        model.previewStore.documentReturn == null
                }
            }
            compose.onNodeWithText(viewCodeLabel).assertIsNotFocused()
        }
    }
}

@Implements(WebView::class)
class MissingReportWebViewProvider {
    companion object {
        @JvmStatic
        @Implementation
        fun getWebViewClassLoader(): ClassLoader = throw AndroidRuntimeException("Missing provider")
    }
}
