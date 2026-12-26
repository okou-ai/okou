package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.LocalFilePreviewKind as Kind
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.state.rememberArtifactPageState
import android.content.Intent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.*
import java.io.File
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
internal abstract class ArtifactPreviewUiFixture : ActivityFileFixture() {
    protected fun str(id: Int, vararg args: Any): String = compose.activity.getString(id, *args)

    protected fun waitText(label: String) = waitExists(hasText(label), 5_000)

    protected fun writeFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    protected fun openEntry(name: String) {
        awaitLabel(name, 5_000).performClick()
    }

    protected fun toolbarMore() =
        node(
            hasContentDescription(str(UiR.string.chat_more_actions)) and
                inTag("artifact_image_toolbar"),
        )

    protected fun localItem(
        accessKey: String,
        kind: Kind,
        file: File,
        contentType: String,
        filename: String = file.name,
        fileState: LocalFileState = LocalFileState.Ready(file),
    ) = LocalFilePreviewItem(accessKey, kind, filename, contentType, file.length(), fileState)

    protected fun mountLocalViewer(
        items: List<LocalFilePreviewItem>,
        scopeTitle: String? = null,
        interactive: Boolean = true,
    ) = compose.setOkouContent {
        val viewer: @Composable () -> Unit = {
            LocalFileViewer(items = items, wide = false, onBack = {}, scopeTitle = scopeTitle)
        }
        if (interactive)
            CompositionLocalProvider(LocalDestinationInteractive provides true, content = viewer)
        else viewer()
    }

    protected fun mountLocalViewer(
        item: LocalFilePreviewItem,
        scopeTitle: String? = null,
        interactive: Boolean = true,
    ) = mountLocalViewer(listOf(item), scopeTitle = scopeTitle, interactive = interactive)

    protected fun createModel(api: ChatListApiFixture): ArtifactCatalogModel =
        compose.runOnUiThread {
            ViewModelProvider(
                compose.activity,
                viewModelFactory {
                    initializer { ArtifactCatalogModel(api.service.artifacts, sessionFailure = {}) }
                },
            )[ArtifactCatalogModel::class.java]
        }

    protected fun awaitViewIntent(
        expectedType: String? = null,
        expectedLabel: String? = null,
        expectedBytes: ByteArray? = null,
    ) {
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        val view = checkNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, view.action)
        if (expectedType != null) assertEquals(expectedType, view.type)
        if (expectedLabel != null) assertEquals(expectedLabel, view.clipData?.description?.label)
        if (expectedBytes != null) {
            assertReadOnlyGrant(view)
            val uri = checkNotNull(view.data)
            assertEquals("content", uri.scheme)
            assertEquals(
                expectedBytes.toList(),
                compose.activity.contentResolver
                    .openInputStream(uri)
                    ?.use { it.readBytes() }
                    ?.toList(),
            )
        }
    }

    protected fun backToDirectory(backDescription: String, filename: String, rowTag: String) =
        compose.runWithManualClock {
            desc(backDescription).performClick()
            val title = hasTestTag("artifact_preview_title") and hasText(filename)
            compose.mainClock.advanceTimeUntil(1_000) { hasAny(title) }
            tag(rowTag).assertExists()
        }

    protected fun withRemoteArtifactPreview(
        id: String,
        filename: String,
        kind: ArtifactKind,
        awaitZipContent: Boolean = false,
        routes: ArtifactFileRoutes.() -> Unit,
        block: (ArtifactCatalogModel) -> Unit,
    ): Unit =
        ChatListApiFixture().use { api ->
            ArtifactApiFixture(api).apply { install() }
            ArtifactFileRoutes(api).apply(routes).installOn(api)
            val model = createModel(api)
            val item = ArtifactItem(id, filename, kind, null)
            val entries = listOf(ArtifactPreviewEntry(id, filename, item = item))
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, entries, start = 0)
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.showArtifactVisit(visit)
            }
            compose.setOkouContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    val page = rememberArtifactPageState()
                    val saveLauncher = rememberArtifactSaveLauncher(model, page)
                    ArtifactDocumentHost(
                        model = model,
                        visit = visit,
                        wide = false,
                        onBack = {},
                        backLabel = UiR.string.okou_back,
                        page = page,
                        saveLauncher = saveLauncher,
                        actions = rememberArtifactPreviewActions(),
                    )
                }
            }
            if (awaitZipContent)
                waitMainIdle(5_000) {
                    model.observePreview(id).value?.content is ArtifactContent.Zip
                }
            block(model)
        }
}
