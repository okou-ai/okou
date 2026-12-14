package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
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
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import okhttp3.mockwebserver.MockResponse
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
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
            val model = compose.runOnIdle {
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
            val model = compose.runOnIdle {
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
            compose.runOnIdle { model.showArtifactVisit(visit) }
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
            val model = compose.runOnIdle {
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
    fun sourceDetourPreservesStandaloneStackAndSelectNullKeepsVisitStack() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val model = compose.runOnIdle {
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
            val rev = "rev-1".encodeUtf8()
            val nestedLayer =
                ArtifactDocumentLayer.Visit(
                    openerArtifactId = summary.id,
                    openerRevision = rev,
                    openingFocus = "link:checklist",
                    visit = ArtifactPreviewVisit(null, listOf(checklist.previewEntry()), 0),
                    initiallyExpanded = false,
                )

            compose.runOnIdle {
                model.select(summary.id, summary)
                assertTrue(model.documentStack.push(0, nestedLayer))
                assertTrue(model.documentStack.openChat(1, checklist.id, rev, "link:chat"))
                val originalStack = model.documentStack

                model.retainSourcePreview()
                model.showArtifactVisit(null)
                assertTrue(model.documentStack !== originalStack)
                assertTrue(model.documentStack.layers.isEmpty())
                assertEquals(1, originalStack.layers.size)

                model.finishSourceDetour(restore = true)
                assertSame(originalStack, model.documentStack)
                assertEquals(1, model.documentStack.layers.size)
                assertEquals("link:chat", model.documentStack.pendingReturn?.openingFocus)

                model.retainSourcePreview()
                model.showArtifactVisit(null)
                model.finishSourceDetour(restore = false)
                assertTrue(model.documentStack.layers.isEmpty())

                val visit =
                    ArtifactPreviewVisit(
                        CHAT_PERSONAL,
                        listOf(summary.previewEntry(), checklist.previewEntry()),
                        0,
                    )
                model.showArtifactVisit(visit)
                assertTrue(visit.documentStack.push(0, nestedLayer))
                model.select(null)
                assertEquals(1, visit.documentStack.layers.size)

                model.select(checklist.id, checklist)
                assertTrue(visit.documentStack.layers.isEmpty())
            }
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
