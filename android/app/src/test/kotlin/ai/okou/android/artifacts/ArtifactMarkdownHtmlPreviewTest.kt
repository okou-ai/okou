package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.artifacts.ArtifactCatalogModel as CatalogModel
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.state.ArtifactPageState
import android.util.AndroidRuntimeException
import android.webkit.WebView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ArtifactMarkdownHtmlPreviewTest : ActivityComposeFixture() {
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

    private fun tagNodes(tag: String) = compose.onAllNodesWithTag(tag)

    private fun waitText(label: String, substring: Boolean = false, timeoutMillis: Long = 5_000) =
        waitExists(hasText(label, substring = substring), timeoutMillis)

    private fun assertNoHtmlPreviews() {
        tagNodes("conversation_html_preview").assertCountEquals(0)
        tagNodes("conversation_html_placeholder").assertCountEquals(0)
    }

    private fun withCatalogApi(block: (ChatApi, ComposeTestModels) -> Unit): Unit =
        ChatApi().use { api ->
            compose.withViewModels("artifact catalog") { owners -> block(api, owners) }
        }

    private fun newCatalogModel(
        api: ChatApi,
        owners: ComposeTestModels,
        key: String = "artifactCatalog",
        unavailableThreads: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet()),
        sessionFailure: (Exception) -> Unit = {
            throw AssertionError("Unexpected session failure", it)
        },
    ): CatalogModel =
        owners.create(key) {
            CatalogModel(
                api.service.artifacts,
                unavailableThreads = unavailableThreads,
                sessionFailure = sessionFailure,
            )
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
    ) =
        compose.setOkouContent(dark = dark) {
            val provided = buildList {
                if (host != null) add(LocalMarkdownHtmlPreview provides host())
                if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
                if (interactive != null) add(LocalDestinationInteractive provides interactive())
                if (layoutDirection != null) add(LocalLayoutDirection provides layoutDirection)
            }
            CompositionLocalProvider(*provided.toTypedArray(), content = content)
        }

    @Composable
    private fun SummarySelectionPreview(
        model: CatalogModel,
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
    @Config(shadows = [MissingReportWebViewProvider::class])
    fun missingSystemWebViewProviderFallsBackToReadableCode() {
        val (preview, _) = markdownPreview("offline-report", "```html-preview\n<p>Offline</p>\n```")
        setPreviewContent(
            host = {
                val context = LocalContext.current
                remember(context) { MarkdownHtmlPreviewHost { startChatWebView(context) } }
            },
        ) {
            TestArtifactPreview(preview)
        }
        waitTag("conversation_code_card", 5_000)
        partialText("<p>Offline</p>").assertIsDisplayed()
        assertNoHtmlPreviews()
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

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp", fontScale = 2f)
    fun compactWidthLargeFontScaleDarkThemeKeepsProseSelectableAlongsideHtmlPreview() {
        val source =
            "Selectable\n\n```html-preview\n<p>Revenue 24%</p>\n```\n\n" +
                "Details\n\n".repeat(12) +
                "Tail"
        val (preview, _) = markdownPreview("compact-dark", source)
        setPreviewContent(dark = true) { TestArtifactPreview(preview) }
        waitTag("conversation_html_preview", 5_000)
        assertDisplayed("Selectable")
        assertCopySelection("Selectable")
        text("Tail").scrollAndAssertDisplayed()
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
            compose.runOnIdle { unavailable.value = setOf(CHAT_PERSONAL) }
            waitIdle { model.observePreview(fixture.summary.id).value == null }
            text("Positioning: help teams", substring = true, useUnmergedTree = true)
                .assertDoesNotExist()
            assertTrue(
                model.observePreview(fixture.checklist.id).value?.content is ArtifactContent.Text,
            )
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
