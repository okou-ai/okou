package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.jsonResponse
import ai.okou.android.state.rememberArtifactPageHolder
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import okhttp3.mockwebserver.MockResponse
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
class ArtifactPreviewVisitTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
            setVisitContent(clipboard) { ChatArtifactSequence(model, v, wide = false, onBack = {}) }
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
    fun sourceDetourRestoresVisitAndSwitchingSelectionClearsOverlay() =
        withVisitFixture { f, model ->
            val v = visit(f.summary.toItem(), f.checklist.toItem())
            val store = model.previewStore
            compose.runOnUiThread {
                fun detour(restore: Boolean) {
                    store.retainSourcePreview()
                    model.showArtifactVisit(null)
                    assertNull(model.previewVisit)
                    store.finishSourceDetour(restore = restore)
                }
                model.showArtifactVisit(v)
                detour(restore = true)
                assertSame(v, model.previewVisit)
                detour(restore = false)
                assertNull(model.previewVisit)
                detour(restore = true)
                assertNull(model.previewVisit)
            }
        }

    @Test
    fun fullCodeLayerRetiresToDocumentErrorWhenReplacementReadFailsTemporarily() =
        assertReplacementRetiresOverlay(
            body = codeDoc(),
            open = { f, m -> openFullCode(m, f.summary.id) },
            assertGone = { compose.onNodeWithTag("conversation_full_code").assertDoesNotExist() },
        )

    @Test
    fun fullCodeLayerStaysReadableWhenUnchangedRefreshFailsTemporarily() {
        val fail = AtomicBoolean(false)
        withVisitFixture(
            setup = { f, r ->
                r["/artifact-bytes/summary"] = { MockResponse().setBody(codeDoc()) }
                r["/api/artifacts/catalog/${f.summary.id}"] = {
                    if (fail.get())
                        MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                    else null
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
                r["/artifact-bytes/summary-v2"] = {
                    MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                }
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
            val fixture = ArtifactApiFixture(api)
            fixture.install()
            val routes = LinkedHashMap<String, () -> MockResponse?>()
            api.setup(fixture, routes)
            if (routes.isNotEmpty()) {
                val previous = api.commandResponse
                api.commandResponse = { req ->
                    routes[req.requestUrl?.encodedPath]?.invoke() ?: previous(req)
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
            block(fixture, model)
        }
    }

    private fun ArtifactApiFixture.Item.toItem() = ArtifactItem(id, title, ArtifactKind.File, null)

    private fun visit(vararg items: ArtifactItem) =
        ArtifactPreviewVisit(CHAT_PERSONAL, items.map(ArtifactItem::previewEntry), 0)

    private fun privateVis(id: String) =
        jsonResponse(
            """{"artifactId":"$id","kind":"file","visibility":"private","ownerUrl":"https://app.okou.ai/artifacts/ownerlink1","shareUrl":null,"shortUrl":null,"organization":{"id":"org","name":"Launch team"}}""",
        )

    private fun codeDoc() =
        "~~~kotlin\n" + (1..16).joinToString("\n", postfix = "\n") { "val item$it = $it" } + "~~~"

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
            ChatArtifactLinkPreview(model, link, wide = false, onClose = {})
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

    private fun waitOnMain(timeout: Long = 5_000, condition: () -> Boolean) =
        compose.waitUntil(timeout) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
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
