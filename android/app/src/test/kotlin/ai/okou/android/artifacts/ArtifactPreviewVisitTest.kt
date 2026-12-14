package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.jsonResponse
import ai.okou.android.state.rememberArtifactPageHolder
import android.os.Looper
import androidx.activity.ComponentActivity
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
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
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
    fun aShorterVisitStartsAtItsOwnPageAndTheOriginalResumesWhereItSettled() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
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
            val first =
                ArtifactItem(fixture.checklist.id, fixture.checklist.title, ArtifactKind.File, null)
            val second =
                ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, null)
            val gallery =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(first.previewEntry(), second.previewEntry()),
                    0,
                )
            val single = ArtifactPreviewVisit(CHAT_PERSONAL, listOf(first.previewEntry()), 0)
            fun show(visit: ArtifactPreviewVisit?) {
                compose.runOnIdle { model.showArtifactVisit(visit) }
                compose.waitForIdle()
            }
            compose.setContent {
                OkouTheme(dark = false) {
                    val holder = rememberArtifactPageHolder()
                    model.previewVisit?.let { visit ->
                        holder.SaveableStateProvider("chat-artifact-link") {
                            ChatArtifactSequence(
                                model,
                                visit,
                                wide = false,
                                onBack = { model.showArtifactVisit(null) },
                            )
                        }
                    }
                }
            }
            show(gallery)

            advanceFrom(first)
            assertPage(second)

            // Leaving this slot temporarily retains its saveable state, as on navigation away.
            show(null)
            show(single)
            assertPage(first)

            show(null)
            show(gallery)
            assertPage(second)
            show(null)
        }
    }

    @Test
    fun leavingThePageCancelsItsPendingOverflowCopy() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val first =
                ArtifactItem(fixture.checklist.id, fixture.checklist.title, ArtifactKind.File, null)
            val second =
                ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, null)
            val url = "https://app.okou.ai/artifacts/ownerlink1"
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.path == "/api/artifacts/${first.id}/visibility") {
                    jsonResponse(
                        """{"artifactId":"${first.id}","kind":"file","visibility":"private","ownerUrl":"$url","shareUrl":null,"shortUrl":null,"organization":{"id":"org","name":"Launch team"}}""",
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
            val clipboard = PendingClipboard()
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(first.previewEntry(), second.previewEntry()),
                    0,
                )
            compose.runOnUiThread { model.showArtifactVisit(visit) }
            compose.setContent {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    OkouTheme(dark = false) {
                        ChatArtifactSequence(model, visit, wide = false, onBack = {})
                    }
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.state.value.preview?.takeIf { it.id == first.id }?.linkSource != null
            }
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("Copy link")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Copy link").performClick()
            compose.waitUntil(5_000) { clipboard.started.isCompleted }

            advanceFrom(first)
            assertPage(second)
            compose.waitUntil(5_000) { clipboard.cancelled.isCompleted }
            compose.onNodeWithText("Couldn’t copy link.").assertDoesNotExist()
        }
    }

    @Test
    fun standaloneNestedDocumentCancelsRootOverflowCopyAndRefreshesLinksOnReturn() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val url = "https://app.okou.ai/artifacts/ownerlink1"
            val visibilityReads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/summary" ->
                        MockResponse().setBody("[Checklist](/artifacts/checklist1.md)")
                    "/api/artifacts/${fixture.summary.id}/visibility" -> {
                        visibilityReads.incrementAndGet()
                        jsonResponse(
                            """{"artifactId":"${fixture.summary.id}","kind":"file","visibility":"private","ownerUrl":"$url","shareUrl":null,"shortUrl":null,"organization":{"id":"org","name":"Launch team"}}""",
                        )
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
            val clipboard = PendingClipboard()
            compose.setContent {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    OkouTheme(dark = false) {
                        ChatArtifactLinkPreview(
                            model = model,
                            link = fixture.summary.id,
                            wide = false,
                            onClose = {},
                        )
                    }
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                visibilityReads.get() == 1 &&
                    compose.onAllNodes(hasText("Checklist")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("Copy link")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Copy link").performClick()
            compose.waitUntil(5_000) { clipboard.started.isCompleted }

            compose.onNodeWithText("Checklist").performFirstLinkClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose
                    .onAllNodes(hasText("Check the release notes"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.waitUntil(5_000) { clipboard.cancelled.isCompleted }
            compose.onNodeWithText("Couldn’t copy link.").assertDoesNotExist()

            compose.onNodeWithContentDescription("Back to artifact preview").performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                visibilityReads.get() == 2 &&
                    compose.onAllNodes(hasText("Checklist")).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun sourceDetourRestoresVisitAndSwitchingSelectionClearsOverlay() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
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
            val summary =
                ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, null)
            val checklist =
                ArtifactItem(fixture.checklist.id, fixture.checklist.title, ArtifactKind.File, null)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(summary.previewEntry(), checklist.previewEntry()),
                    0,
                )

            compose.runOnUiThread {
                model.showArtifactVisit(visit)
                model.openDocumentChat(summary.id, "rev-1".encodeUtf8(), "link:chat")
                model.retainSourcePreview()
                model.showArtifactVisit(null)
                assertNull(model.previewVisit)
                assertNull(model.documentReturn)

                model.finishSourceDetour(restore = true)
                assertSame(visit, model.previewVisit)
                assertEquals(summary.id, model.documentReturn?.artifactId)
                assertEquals("link:chat", model.documentReturn?.openingFocus)

                model.retainSourcePreview()
                model.showArtifactVisit(null)
                model.finishSourceDetour(restore = false)
                assertNull(model.previewVisit)
                assertNull(model.documentReturn)

                model.openDocumentChat(summary.id, "rev-1".encodeUtf8(), "link:hub")
                model.retainSourcePreview()
                model.showArtifactVisit(null)
                assertNull(model.documentReturn)

                model.finishSourceDetour(restore = true)
                assertNull(model.previewVisit)
                assertEquals(summary.id, model.documentReturn?.artifactId)
                assertEquals("link:hub", model.documentReturn?.openingFocus)
            }
        }
    }

    @Test
    fun fullCodeLayerRetiresToDocumentErrorWhenReplacementReadFailsTemporarily() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val source = (1..16).joinToString("\n", postfix = "\n") { "val item$it = $it" }
            val failReplacement = AtomicBoolean(false)
            val replacementUrl = api.server.url("/artifact-bytes/summary-v2").toString()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/${fixture.summary.id}" ->
                        if (failReplacement.get()) {
                            jsonResponse(
                                """{"id":"${fixture.summary.id}","title":"${fixture.summary.title}","kind":"file","createdAt":"${fixture.summary.date}","updatedAt":"${fixture.summary.date}","thumbnail":null,"sourceChatThreadId":"$CHAT_PERSONAL","file":{"id":"${fixture.summary.id}","filename":"launch.md","contentType":"text/markdown","size":40,"url":"$replacementUrl","previewImageUrl":null}}""",
                            )
                        } else previous(request)
                    "/artifact-bytes/summary" -> MockResponse().setBody("~~~kotlin\n$source~~~")
                    "/artifact-bytes/summary-v2" ->
                        MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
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
            compose.setContent {
                OkouTheme(dark = false) {
                    ChatArtifactLinkPreview(
                        model = model,
                        link = fixture.summary.id,
                        wide = false,
                        onClose = {},
                    )
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasText("View full code")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("View full code").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose
                    .onAllNodes(hasTestTag("conversation_full_code"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            failReplacement.set(true)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            val unavailable = compose.activity.getString(R.string.artifact_preview_unavailable)
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.documentOverlay == null &&
                    compose.onAllNodes(hasText(unavailable)).fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(model.documentReturn)
            compose.onNodeWithTag("conversation_full_code").assertDoesNotExist()
            compose.onNodeWithText(unavailable).assertIsDisplayed()
        }
    }

    @Test
    fun fullCodeLayerStaysReadableWhenUnchangedRefreshFailsTemporarily() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val source = (1..16).joinToString("\n", postfix = "\n") { "val item$it = $it" }
            val failRefresh = AtomicBoolean(false)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/${fixture.summary.id}" ->
                        if (failRefresh.get()) {
                            MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                        } else previous(request)
                    "/artifact-bytes/summary" -> MockResponse().setBody("~~~kotlin\n$source~~~")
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
            compose.setContent {
                OkouTheme(dark = false) {
                    ChatArtifactLinkPreview(
                        model = model,
                        link = fixture.summary.id,
                        wide = false,
                        onClose = {},
                    )
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasText("View full code")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("View full code").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose
                    .onAllNodes(hasTestTag("conversation_full_code"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            failRefresh.set(true)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(fixture.summary.id).value?.problem == ArtifactProblem.Temporary
            }
            assertTrue(model.documentOverlay is ArtifactDocumentOverlay.FullCode)
            compose.onNodeWithTag("conversation_full_code").assertIsDisplayed()
            compose.onNodeWithText("val item16 = 16", substring = true).assertExists()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.conversation_code_copy),
                )
                .assertIsEnabled()
        }
    }

    @Test
    fun linkedOverlayRetiresToDocumentErrorWhenReplacementReadFailsTemporarily() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val failReplacement = AtomicBoolean(false)
            val replacementUrl = api.server.url("/artifact-bytes/summary-v2").toString()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/${fixture.summary.id}" ->
                        if (failReplacement.get()) {
                            jsonResponse(
                                """{"id":"${fixture.summary.id}","title":"${fixture.summary.title}","kind":"file","createdAt":"${fixture.summary.date}","updatedAt":"${fixture.summary.date}","thumbnail":null,"sourceChatThreadId":"$CHAT_PERSONAL","file":{"id":"${fixture.summary.id}","filename":"launch.md","contentType":"text/markdown","size":40,"url":"$replacementUrl","previewImageUrl":null}}""",
                            )
                        } else previous(request)
                    "/artifact-bytes/summary" ->
                        MockResponse().setBody("[Checklist](/artifacts/checklist1.md)")
                    "/artifact-bytes/summary-v2" ->
                        MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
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
            compose.setContent {
                OkouTheme(dark = false) {
                    ChatArtifactLinkPreview(
                        model = model,
                        link = fixture.summary.id,
                        wide = false,
                        onClose = {},
                    )
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasText("Checklist")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Checklist").performFirstLinkClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose
                    .onAllNodes(hasText("Check the release notes"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            failReplacement.set(true)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            val unavailable = compose.activity.getString(R.string.artifact_preview_unavailable)
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.documentOverlay == null &&
                    compose.onAllNodes(hasText(unavailable)).fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(model.documentReturn)
            compose.onNodeWithText("Check the release notes").assertDoesNotExist()
            compose.onNodeWithText(unavailable).assertIsDisplayed()
        }
    }

    @Test
    fun documentLinkToPublishedFileOnConfiguredApiOriginOpensNestedPreview() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val publishedPath = "/artifacts/a1b2c3d4e5.notes.md"
            val publishedUrl = api.server.url(publishedPath).toString()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/summary" ->
                        MockResponse().setBody("[Published notes]($publishedUrl)")
                    publishedPath ->
                        MockResponse()
                            .setHeader("Content-Type", "text/markdown")
                            .setBody("Published file body")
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
            compose.setContent {
                OkouTheme(dark = false) {
                    ChatArtifactLinkPreview(
                        model = model,
                        link = fixture.summary.id,
                        wide = false,
                        onClose = {},
                    )
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasText("Published notes")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Published notes").performFirstLinkClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose
                    .onAllNodes(hasText("Published file body"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose
                .onNodeWithText(compose.activity.getString(R.string.artifact_link_unavailable))
                .assertDoesNotExist()
        }
    }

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

    private fun assertPage(item: ArtifactItem) {
        compose
            .onNode(hasTestTag("artifact_preview_title") and hasText(item.title))
            .assertIsDisplayed()
    }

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
