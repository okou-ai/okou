package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.ComposeTestModels
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.InlineImageFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.advance
import ai.okou.android.bounds
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.HtmlSizeKey
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.chat.MarkdownHtmlPreviewHost
import ai.okou.android.chat.startChatWebView
import ai.okou.android.clipboardManager
import ai.okou.android.core.markdown.R as MarkdownR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
import ai.okou.android.runWithManualClock
import ai.okou.android.setOkouContent
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.waitDesc
import ai.okou.android.waitExists
import ai.okou.android.waitIdle
import ai.okou.android.waitTag
import ai.okou.android.withViewModels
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ArtifactMarkdownHtmlPreviewTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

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

    private fun tagNodes(tag: String) = compose.onAllNodesWithTag(tag)

    private fun waitText(label: String, substring: Boolean = false, timeoutMillis: Long = 5_000) =
        waitExists(hasText(label, substring = substring), timeoutMillis)

    private fun waitTagCount(tag: String, count: Int) =
        compose.waitUntil(5_000) { tagNodes(tag).fetchSemanticsNodes().size == count }

    private fun waitMain(timeoutMillis: Long = 5_000, condition: () -> Boolean) =
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }

    private fun assertNoHtmlPreviews() {
        tagNodes("conversation_html_preview").assertCountEquals(0)
        tagNodes("conversation_html_placeholder").assertCountEquals(0)
    }

    private fun withCatalogApi(block: (ChatListApiFixture, ComposeTestModels) -> Unit) {
        ChatListApiFixture().use { api ->
            compose.withViewModels("artifact catalog") { owners -> block(api, owners) }
        }
    }

    private fun newCatalogModel(
        api: ChatListApiFixture,
        owners: ComposeTestModels,
        key: String = "artifactCatalog",
        unavailableThreads: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet()),
        sessionFailure: (Exception) -> Unit = {
            throw AssertionError("Unexpected session failure", it)
        },
    ): ArtifactCatalogModel =
        owners.create(key) {
            ArtifactCatalogModel(
                api.service.artifacts,
                unavailableThreads = unavailableThreads,
                sessionFailure = sessionFailure,
            )
        }

    private fun withSummaryPreview(
        summaryBody: (ChatListApiFixture, ArtifactApiFixture) -> String,
        configure: (ChatListApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
        block:
            (
                ChatListApiFixture,
                ArtifactApiFixture,
                ArtifactCatalogModel,
                ArtifactMarkdownContent,
            ) -> Unit,
    ) = withCatalogApi { api, owners ->
        val fixture = ArtifactApiFixture(api).apply { install() }
        configure(api, fixture)
        val body = summaryBody(api, fixture)
        api.interceptCommandPath("/artifact-bytes/summary") { MockResponse().setBody(body) }
        val model = newCatalogModel(api, owners, key = "summary", sessionFailure = {})
        compose.runOnUiThread {
            model.setActive(true, showCatalog = false)
            model.select(fixture.summary.id)
        }
        fun summaryMarkdown() =
            (model.observePreview(fixture.summary.id).value?.content as? ArtifactContent.Text)
                ?.markdown
        waitMain { summaryMarkdown() != null }
        block(api, fixture, model, checkNotNull(summaryMarkdown()))
    }

    private fun setPreviewContent(
        dark: Boolean = false,
        host: (@Composable () -> MarkdownHtmlPreviewHost?)? = {
            remember { MarkdownHtmlPreviewHost { CompletableDeferred(true) } }
        },
        lifecycle: LifecycleOwner? = null,
        interactive: (() -> Boolean)? = null,
        layoutDirection: LayoutDirection? = null,
        content: @Composable () -> Unit,
    ) {
        compose.setOkouContent(dark = dark) {
            val provided = buildList {
                if (host != null) add(LocalMarkdownHtmlPreview provides host())
                if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
                if (interactive != null) add(LocalDestinationInteractive provides interactive())
                if (layoutDirection != null) add(LocalLayoutDirection provides layoutDirection)
            }
            CompositionLocalProvider(*provided.toTypedArray(), content = content)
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
        lateinit var images: InlineImageFixture
        withSummaryPreview(
            configure = { api, _ ->
                images = InlineImageFixture(api).apply { install(earlier = false) }
            },
            summaryBody = { _, _ ->
                """
                Before mark ![mark](/artifacts/${images.readyReference}) after mark

                ```html-preview
                <p>mark</p>
                ```
                """
                    .trimIndent()
            },
        ) { _, fixture, model, document ->
            assertTrue(document.hasInlineMedia)
            val enabled = mutableStateOf(true)
            val host = MarkdownHtmlPreviewHost { CompletableDeferred(true) }
            val page = ArtifactPageState()
            setPreviewContent(host = { host.takeIf { enabled.value } }, interactive = { true }) {
                SummarySelectionPreview(model, page, fixture.summary.id)
            }
            waitTag("conversation_html_preview", 5_000)
            desc("More actions").performClick()
            waitText("Find")
            text("Find").performClick()
            waitTag("artifact_find_input", 5_000)
            tag("artifact_find_input").performTextInput("mark")
            waitText("1 / 2")
            compose.runOnIdle { enabled.value = false }
            waitText("1 / 3")
            compose.runOnIdle { enabled.value = true }
            waitText("1 / 2")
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
        tagNodes("conversation_html_preview").assertCountEquals(2)
        tagNodes("conversation_code_card").assertCountEquals(2)
        text("Summary prose").assertIsDisplayed()

        // Turning the switch off immediately shows code cards for the same cached document.
        compose.runOnIdle { enabled.value = false }
        waitTagCount("conversation_code_card", 4)
        assertNoHtmlPreviews()
        text("<p>Metric</p>", substring = true).assertIsDisplayed()
        text("<p>Quoted</p>", substring = true).assertIsDisplayed()

        // Re-enabling restores the static HTML previews without re-parsing.
        compose.runOnIdle { enabled.value = true }
        waitTagCount("conversation_html_preview", 2)
        tagNodes("conversation_code_card").assertCountEquals(2)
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
        tagNodes("conversation_html_placeholder").assertCountEquals(12)
        // A long gesture can admit a chat card, but a report must still wait for both axes.
        advance(250)
        compose.runOnIdle {
            assertTrue(scroll.isScrollInProgress)
            assertEquals(0, starts)
            stopped.complete(Unit)
        }
        // Horizontal pager drag continues deferring startup after vertical scroll settles.
        advance(250)
        compose.runOnIdle {
            assertFalse(scroll.isScrollInProgress)
            assertEquals(0, starts)
            paging.value = false
        }
        waitIdle(5_000) { starts == 1 }
        tagNodes("conversation_html_preview").assertCountEquals(0)

        compose.runOnIdle { startup.complete(true) }
        compose.waitUntil(5_000) {
            tagNodes("conversation_html_preview").fetchSemanticsNodes().isNotEmpty()
        }
        val mounted = tagNodes("conversation_html_preview").fetchSemanticsNodes().size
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
        tag("conversation_html_placeholder").assertHeightIsEqualTo(132.dp)
        tagNodes("conversation_html_preview").assertCountEquals(0)
        assertEquals(0, starts)

        compose.runOnIdle {
            active.value = true
            lifecycle.currentState = Lifecycle.State.RESUMED
        }
        waitTag("conversation_html_preview", 5_000)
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
        val slot = tag("conversation_html_placeholder")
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
        waitTag("conversation_code_card", 5_000)
        assertNoHtmlPreviews()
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
        waitTag("conversation_code_card", 5_000)
        text("<p>Offline</p>", substring = true).assertIsDisplayed()
        assertNoHtmlPreviews()
    }

    @Test
    fun managedImageResolvesInDocumentScopeExternalImageFallsBackAndOverlayRendersPreview() {
        lateinit var images: InlineImageFixture
        withSummaryPreview(
            configure = { api, _ ->
                images = InlineImageFixture(api).apply { install(earlier = false) }
                api.interceptCommandPath("/artifact-bytes/checklist") {
                    MockResponse().setBody("```html-preview\n<p>Overlay card</p>\n```")
                }
            },
            summaryBody = { _, _ ->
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
                    .trimIndent()
            },
        ) { _, fixture, model, summaryDoc ->
            assertFalse(summaryDoc.hasInlineMedia)
            assertTrue(summaryDoc.hasHtmlPreviews)

            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            val shown = mutableStateOf(true)
            val page = ArtifactPageState()
            setPreviewContent(lifecycle = lifecycle, interactive = { true }) {
                if (shown.value) SummarySelectionPreview(model, page, fixture.summary.id)
            }
            waitTag("conversation_html_preview", 5_000)
            waitTag("conversation_code_card", 5_000)
            text("tracker.png", substring = true).assertIsDisplayed()
            assertEquals(listOf(images.readyReference), images.references.toList())

            // Resuming an html-preview-only report marks its document image scope for
            // revalidation, so returning from STARTED to RESUMED rechecks authorization.
            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            compose.runOnIdle { shown.value = false }
            compose.waitForIdle()
            compose.runOnIdle { shown.value = true }
            compose.waitForIdle()
            tagNodes("conversation_html_preview").assertCountEquals(0)
            assertEquals(listOf(images.readyReference), images.references.toList())

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
            waitTag("conversation_html_preview", 5_000)
            waitIdle(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                images.references.count { it == images.readyReference } >= 2
            }

            // Linked Markdown artifacts opened in the single-level overlay also render
            // html-preview.
            text("Checklist").performFirstLinkClick()
            waitMain { model.previewStore.documentOverlay is ArtifactDocumentOverlay.Visit }
            waitMain {
                tagNodes("conversation_html_preview").fetchSemanticsNodes().size == 1 &&
                    tagNodes("conversation_code_card").fetchSemanticsNodes().isEmpty()
            }
        }
    }

    private fun assertCopySelection(label: String) {
        val word = text(label)
        word.performMouseInput { doubleClick() }
        word.performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.C)
            keyUp(Key.CtrlLeft)
        }
        val clipboard = compose.activity.clipboardManager()
        waitIdle(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == label }
    }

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
        waitTag("artifact_find_bar_two_row", 5_000)
        tag("artifact_text_truncation_notice").assertIsDisplayed()
        tag("artifact_find_input").performTextInput("hit")
    }

    private fun expectVisibleHit(counter: String, target: SemanticsNodeInteraction) {
        waitText(counter)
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
        waitTag("conversation_html_preview", 5_000)
        text("Selectable").assertIsDisplayed()
        assertCopySelection("Selectable")
        text("Tail").performScrollTo().assertIsDisplayed()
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
        setPreviewContent(dark = true, host = null, layoutDirection = LayoutDirection.Rtl) {
            PreviewUnderTest(preview)
        }
        val first = text("رقم").assertIsDisplayed().bounds()
        val second = text("اسم").assertIsDisplayed().bounds()
        assertTrue(first.left >= second.right)
        assertCopySelection("Selectable")
        text("النهاية").performScrollTo().assertIsDisplayed()
    }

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
        val heading = text("HIT start", useUnmergedTree = true)
        val cell = text("Hit cell", useUnmergedTree = true)
        val code = tag("conversation_code_source")
        expectVisibleHit("1 / 3", heading)
        tag("artifact_find_next").performClick()
        expectVisibleHit("2 / 3", cell)
        tag("artifact_find_next").performClick()
        expectVisibleHit("3 / 3", code)
        tag("artifact_find_next").performClick()
        expectVisibleHit("1 / 3", heading)
        tag("artifact_text_truncation_notice").assertExists()
    }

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
        expectVisibleHit("1 / 3", text("hit title", useUnmergedTree = true))
        tag("artifact_find_prev").performClick()
        expectVisibleHit("3 / 3", text("Hit link", substring = true, useUnmergedTree = true))
        tag("artifact_find_prev").performClick()
        expectVisibleHit("2 / 3", text("hit quote", useUnmergedTree = true))
        tag("artifact_find_input").performTextReplacement("absent")
        waitText("0 / 0")
        tag("artifact_find_next").assertIsNotEnabled()
        desc("Clear search").performClick()
        tag("artifact_find_count").assertDoesNotExist()
        tag("artifact_text_truncation_notice").assertExists()
    }

    @Test
    fun fallbackHtmlPreviewRestoresFullCodeFocusOnReturn() {
        val longExternalHtml = buildString {
            appendLine("```html-preview")
            appendLine("""<img src="https://example.invalid/tracker.png">""")
            repeat(20) { index -> appendLine("<p>Line $index</p>") }
            append("```")
        }
        withSummaryPreview(summaryBody = { _, _ -> longExternalHtml }) { _, fixture, model, _ ->
            val page = ArtifactPageState()
            val viewCodeLabel = compose.activity.getString(MarkdownR.string.conversation_code_view)
            setPreviewContent(interactive = { true }) {
                SummarySelectionPreview(model, page, fixture.summary.id)
            }
            waitTag("conversation_code_card", 5_000)
            text(viewCodeLabel).performClick()
            waitMain { model.previewStore.documentOverlay is ArtifactDocumentOverlay.FullCode }
            compose.runOnUiThread { model.previewStore.closeDocumentOverlay() }
            waitIdle(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.previewStore.documentOverlay == null &&
                    model.previewStore.documentReturn == null
            }
            text(viewCodeLabel).assertIsNotFocused()
        }
    }

    @Test
    fun lateMountWaitsOnlyForTheRemainingReadTime() {
        val clock = TestTimeSource()
        val state =
            ArtifactCatalogState(initialReadRound = ArtifactCatalogReadRound(clock.markNow()))
        clock += 160.milliseconds
        setPreviewContent(host = null) {
            if (rememberArtifactCatalogSkeleton(state)) Text("Loading artifacts")
        }
        val skeleton = text("Loading artifacts")

        compose.runWithManualClock {
            skeleton.assertDoesNotExist()
            advance(48)
            skeleton.assertDoesNotExist()
            advance(100)
            skeleton.assertIsDisplayed()
        }
    }

    @Test
    fun keyAddressedSelectionPreviewRetainsItsItemOnSwitchAndReflectsModelRevocation() =
        withCatalogApi { api, owners ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val unavailable = MutableStateFlow<Set<String>>(emptySet())
            val model = newCatalogModel(api, owners, unavailableThreads = unavailable)
            model.setActive(true, showCatalog = false)
            model.select(fixture.summary.id, sourceChatId = CHAT_PERSONAL)
            var interactive by mutableStateOf(true)
            val page = ArtifactPageState()
            setPreviewContent(host = null, interactive = { interactive }) {
                SummarySelectionPreview(model, page, fixture.summary.id)
            }
            waitText("Positioning: help teams", substring = true, timeoutMillis = 10_000)

            // Switch active model selection to another artifact while keeping this preview
            // mounted as an inactive route: it keeps displaying its own key-addressed preview.
            compose.runOnIdle {
                interactive = false
                model.select(fixture.checklist.id, sourceChatId = CHAT_IN_PROJECT)
            }
            waitIdle {
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text
            }
            text("Positioning: help teams", substring = true, useUnmergedTree = true).assertExists()
            text("Check the release notes", substring = true, useUnmergedTree = true)
                .assertDoesNotExist()

            // Revoking CHAT_PERSONAL through unavailableThreads immediately evicts the
            // inactive summary preview while leaving checklist intact.
            compose.runOnIdle { unavailable.value = setOf(CHAT_PERSONAL) }
            waitIdle { model.observePreview(fixture.summary.id).value == null }
            text("Positioning: help teams", substring = true, useUnmergedTree = true)
                .assertDoesNotExist()
            assertNull(model.observePreview(fixture.checklist.id).value?.problem)
            assertNotNull(model.observePreview(fixture.checklist.id).value?.content)

            // Workspace-wide catalog denial also revokes the remaining preview cleanly.
            compose.runOnIdle { model.evictDeniedCatalogs() }
            waitIdle {
                model.observePreview(fixture.checklist.id).value?.problem ==
                    ArtifactProblem.Denied &&
                    model.observePreview(fixture.summary.id).value?.problem ==
                        ArtifactProblem.Denied
            }
        }

    @Test
    fun loadingChatResourceVideoKeepsVideoViewerWhileExiting() = withCatalogApi { api, owners ->
        val videoGate = CountDownLatch(1)
        releaseLatches(videoGate) {
            val fixture = ArtifactApiFixture(api, includeVideo = true).apply { install() }
            val gateDetail = AtomicBoolean(false)
            api.interceptCommandPath("/api/artifacts/catalog/${fixture.video.id}") {
                if (gateDetail.get()) videoGate.await(10, TimeUnit.SECONDS)
                null
            }
            val firstModel = newCatalogModel(api, owners, key = "first")
            val restoredModel = newCatalogModel(api, owners, key = "restored")
            var activeModel = firstModel
            var mounts = 0
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                val model = remember {
                    (if (mounts++ == 0) firstModel else restoredModel).also { activeModel = it }
                }
                OkouTheme(dark = false) {
                    ChatResourcesScreen(
                        model = model,
                        threadId = CHAT_PERSONAL,
                        wide = false,
                        onClose = {},
                        history =
                            ConversationUiState(phase = HistoryPhase.Ready)
                                .resourceHistory(onOpenWorkflow = null),
                        resourceFocusKey = null,
                        availableRelatedChats = emptyMap(),
                        actions = rememberArtifactPreviewActions(onSource = {}),
                        onResourceFocusTaken = {},
                        onOpenLink = { _, _ -> },
                    )
                }
            }
            waitText(fixture.video.title, timeoutMillis = 10_000)
            text(fixture.video.title).performClick()
            waitDesc("Play")

            gateDetail.set(true)
            restoration.emulateSavedInstanceStateRestore()
            compose.waitUntil(10_000) {
                activeModel.observePreview(fixture.video.id).value?.let {
                    it.item == null && it.readStartedAt != null
                } == true
            }
            advance(ContentReadFeedbackDelayMillis + 48)
            tag("artifact_video_loading_skeleton").assertIsDisplayed()
            tag("artifact_preview_loading").assertDoesNotExist()

            compose.runWithManualClock {
                desc("Back to chat resources").performClick()
                advance(80)
                tag("artifact_video_loading_skeleton", useUnmergedTree = true).assertExists()
                tag("artifact_preview_loading", useUnmergedTree = true).assertDoesNotExist()
                advance(250)
            }
            tag("chat_resources_list").assertIsDisplayed()
        }
    }

    @Test
    fun loadingPdfViewerKeepsSkeletonAcrossExitWhenPreviewClears() = withCatalogApi { api, owners ->
        val model = newCatalogModel(api, owners, key = "catalog")
        val clock = TestTimeSource()
        var interactive by mutableStateOf(true)
        var preview by
            mutableStateOf<ArtifactPreviewState?>(
                ArtifactPreviewState("pdf-1", item = null, readStartedAt = clock.markNow()),
            )
        setPreviewContent(host = null, interactive = { interactive }) {
            PdfViewerPage(
                source = ViewerMediaSource.Artifact(preview, model),
                description = "Spec PDF",
                modifier = Modifier.fillMaxSize(),
                active = true,
            )
        }
        advance(ContentReadFeedbackDelayMillis + 48)
        tag("artifact_pdf_loading_skeleton").assertIsDisplayed()

        compose.runOnIdle {
            interactive = false
            preview = null
        }
        val skeleton = tag("artifact_pdf_loading_skeleton", useUnmergedTree = true)
        skeleton.assertExists()

        compose.runOnIdle {
            preview =
                ArtifactPreviewState(
                    "pdf-1",
                    item = ArtifactItem("pdf-1", "Spec PDF", ArtifactKind.Pdf, null),
                )
        }
        skeleton.assertExists()

        compose.runOnIdle {
            preview = ArtifactPreviewState("pdf-1", item = null, problem = ArtifactProblem.Denied)
        }
        skeleton.assertDoesNotExist()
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
