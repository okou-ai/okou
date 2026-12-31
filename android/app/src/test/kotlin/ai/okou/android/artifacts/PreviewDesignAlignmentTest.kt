package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactCatalogModel as CatalogModel
import ai.okou.android.chat.*
import ai.okou.android.core.markdown.R as MarkdownR
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.politeLiveRegion
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.lifecycle.viewmodel.*
import java.io.File
import java.util.concurrent.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
internal class PreviewDesignAlignmentTest : ActivityFileFixture() {
    private fun string(resId: Int): String = compose.activity.getString(resId)

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun withArtifactCatalog(
        customize: (ChatListApiFixture) -> Unit = {},
        block: (ArtifactApiFixture, CatalogModel) -> Unit,
    ): Unit =
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api)
            fixture.install()
            customize(api)
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer { CatalogModel(api.service.artifacts, sessionFailure = {}) }
                    },
                )[CatalogModel::class.java]
            }
            block(fixture, model)
        }

    private fun setInteractiveContent(
        withLifecycle: Boolean = false,
        fontScale: Float? = null,
        content: @Composable () -> Unit,
    ) = compose.setOkouContent {
        val lifecycle =
            if (withLifecycle) remember { TestLifecycleOwner(Lifecycle.State.RESUMED) } else null
        val density = fontScale?.let { Density(LocalDensity.current.density, fontScale = it) }
        val providers = buildList {
            add(LocalDestinationInteractive provides true)
            if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
            if (density != null) add(LocalDensity provides density)
        }
        CompositionLocalProvider(*providers.toTypedArray(), content = content)
    }

    private fun assertPoliteLiveRegion(tagName: String, contentDescription: String? = null) {
        val node = tag(tagName).assertIsDisplayed()
        if (contentDescription != null) node.assert(hasContentDescription(contentDescription))
        node.assert(politeLiveRegion)
    }

    private fun advanceAndIdle(millis: Long): Unit = advanceAndSettle(millis)

    private fun waitForTextOnMain(text: String) =
        compose.waitUntil(5_000) {
            idleMain()
            nodeCount(hasText(text)) == 1
        }

    @Test
    fun fullCodePageStaysSilentBefore250msThenShowsStaticSkeletonWithAccessibleLabel() {
        val loadingLabel = string(MarkdownR.string.conversation_code_loading)
        compose.mainClock.autoAdvance = false
        try {
            setInteractiveContent {
                FullCodePage(source = null, wide = false, expanded = false, back = {}, expand = {})
            }
            advanceAndIdle(200L)
            assertMissing(tag("conversation_full_code_loading"), text(loadingLabel))
            advanceAndIdle(100L)
            assertPoliteLiveRegion("conversation_full_code_loading", loadingLabel)
            text(loadingLabel).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private data class CatalogStub(
        val id: String,
        val title: String,
        val contentType: String,
        val reference: String,
    ) {
        val kind = if (contentType == "image/png") "image" else "file"
        val filename = id.substringBefore('-') + "." + reference.substringAfterLast('.')
    }

    @Test
    fun previewSequenceKeepsAuthorizedSourceActionOnMissingAndHidesOnDeniedAcrossModes() {
        val missing =
            listOf(
                CatalogStub("missing-img", "Missing photo", "image/png", "missing101.png"),
                CatalogStub("missing-pdf", "Missing PDF", "application/pdf", "missing102.pdf"),
                CatalogStub("missing-doc", "Missing doc", "text/markdown", "missing103.md"),
            )
        val denied =
            listOf(
                CatalogStub("denied-ref-img", "Denied ref photo", "image/png", "denied1001.png"),
                CatalogStub("denied-ref-doc", "Denied ref doc", "text/markdown", "denied1002.md"),
            )
        val stubs = (missing + denied).associateBy { "/api/artifacts/catalog/${it.id}" }
        val forbiddenPaths =
            denied.map { "/api/artifact-references/${it.reference}" } +
                listOf("/api/artifacts/catalog/denied-img", "/api/artifacts/catalog/denied-doc")
        val missingPaths = missing.map { "/api/artifact-references/${it.reference}" }
        withArtifactCatalog(
            customize = { api ->
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    val stub = stubs[path]
                    when {
                        stub != null -> {
                            val extra =
                                if (stub.kind == "image") ""","model":null,"provider":null"""
                                else ""
                            val body =
                                """{"id":"${stub.id}","title":"${stub.title}","kind":"${stub.kind}","createdAt":"2026-01-01T10:20:00.000Z","updatedAt":"2026-01-01T10:20:00.000Z","thumbnail":null,"sourceChatThreadId":"$CHAT_PERSONAL","file":{"id":"${stub.id}","filename":"${stub.filename}","contentType":"${stub.contentType}","size":40,"url":"/artifacts/${stub.reference}","previewImageUrl":null}$extra}"""
                            body.toJsonResponse()
                        }
                        path in forbiddenPaths -> MockResponse().setResponseCode(403)
                        path in missingPaths -> MockResponse().setResponseCode(404)
                        else -> previous(request)
                    }
                }
            },
        ) { _, model ->
            val date = "2026-01-01T00:00:00Z"
            val sourceThread =
                testConfirmedChat(CHAT_PERSONAL, "Personal chat", sortAt = date, muted = null)
            fun singleVisit(id: String, title: String, kind: ArtifactKind) =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(
                        ArtifactPreviewEntry(id, title, item = ArtifactItem(id, title, kind, null)),
                    ),
                    0,
                )
            val visitState =
                mutableStateOf(singleVisit("missing-img", "Missing photo", ArtifactKind.Image))
            val openedSources = mutableListOf<ArtifactChatSourceRequest>()
            setInteractiveContent {
                ChatArtifactSequence(
                    model,
                    visitState.value,
                    false,
                    {},
                    actions =
                        rememberArtifactPreviewActions(
                            threads = listOf(sourceThread),
                            onSource = { openedSources += it },
                        ),
                )
            }
            val imageActions = string(MediaR.string.artifact_image_actions)
            val moreActions = string(UiR.string.chat_more_actions)
            val viewSource = string(MediaR.string.artifact_view_source)
            val imageUnavailable = string(MediaR.string.artifact_image_unavailable)
            val sourceUnavailable = string(MediaR.string.artifact_preview_source_unavailable)
            val accessDenied = string(MediaR.string.artifact_access_denied)
            fun showVisit(id: String, title: String, kind: ArtifactKind, errorText: String) {
                onIdle { visitState.value = singleVisit(id, title, kind) }
                waitForTextOnMain(errorText)
            }
            fun clickMenuSource(menuDesc: String, expectedCount: Int) {
                desc(menuDesc).assertDisplayedAndClick()
                text(viewSource).assertDisplayedAndClick()
                assertEquals(expectedCount, openedSources.size)
            }
            // Missing Image: keeps View source conversation in overflow menu.
            waitForTextOnMain(imageUnavailable)
            clickMenuSource(imageActions, expectedCount = 1)
            // Missing PDF: keeps View source conversation in overflow menu and shows Source
            // unavailable.
            showVisit("missing-pdf", "Missing PDF", ArtifactKind.Pdf, sourceUnavailable)
            clickMenuSource(moreActions, expectedCount = 2)
            // Missing Document: the same menu keeps it.
            showVisit("missing-doc", "Missing doc", ArtifactKind.File, sourceUnavailable)
            clickMenuSource(moreActions, expectedCount = 3)
            // Authorized metadata + file-reference 403 keeps View source conversation consistently
            // across Image and Document (matching Presentation and ArtifactPreviewRootTest).
            showVisit("denied-ref-img", "Denied ref photo", ArtifactKind.Image, imageUnavailable)
            clickMenuSource(imageActions, expectedCount = 4)
            showVisit("denied-ref-doc", "Denied ref doc", ArtifactKind.File, accessDenied)
            clickMenuSource(moreActions, expectedCount = 5)
            // Catalog-level 403 clears metadata and hides View source conversation across modes.
            showVisit("denied-img", "Denied photo", ArtifactKind.Image, imageUnavailable)
            assertMissing(desc(imageActions), text(viewSource))
            showVisit("denied-doc", "Denied doc", ArtifactKind.File, accessDenied)
            assertMissing(desc(moreActions), text(viewSource))
        }
    }
}
