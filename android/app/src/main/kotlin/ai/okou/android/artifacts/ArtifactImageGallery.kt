package ai.okou.android.artifacts

import ai.okou.android.R
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactPageState
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File

internal data class ImageGalleryPage(
    val source: String,
    val description: String,
    val localFile: File? = null,
    val item: ArtifactItem? = null,
    val localBitmap: Bitmap? = null,
)

internal class ImageGalleryVisit(
    val threadId: String?,
    val images: List<ImageGalleryPage>,
    val start: Int,
) {
    val initialLink = images[start].source
}

internal fun List<ArtifactItem>.imageVisit(selected: ArtifactItem): ImageGalleryVisit? {
    if (selected.kind != ArtifactKind.Image) return null
    val images = filter {
        it.kind == ArtifactKind.Image
    }
        .map {
            ImageGalleryPage(it.id, it.title, item = it)
        }
    val start = images.indexOfFirst { it.source == selected.id }
    return if (start < 0) null else ImageGalleryVisit(null, images, start)
}

@Composable
internal fun ChatImageViewer(
    model: ArtifactCatalogModel,
    visit: ImageGalleryVisit,
    wide: Boolean,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val diagram = visit.images.singleOrNull()
    val bitmap = diagram?.localBitmap
    if (bitmap != null) {
        ChatDiagramViewer(bitmap, diagram.description, wide, onBack)
        return
    }
    val page = rememberArtifactPageState()
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    LifecycleStartEffect(model, visit) {
        model.setActive(true, showCatalog = false)
        onStopOrDispose { model.setActive(false) }
    }
    ArtifactImageGallery(model, visit, wide, onBack, R.string.back, page, saveLauncher)
}

@Composable
internal fun ArtifactImageGallery(
    model: ArtifactCatalogModel,
    visit: ImageGalleryVisit,
    wide: Boolean,
    onBack: () -> Unit,
    @StringRes backLabel: Int,
    page: ArtifactPageState,
    saveLauncher: ActivityResultLauncher<Intent>,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ConfirmedChat) -> Unit)? = null,
) {
    val pager = rememberPagerState(visit.start) { visit.images.size }
    val selectedPage = visit.images[pager.settledPage]
    val selected = selectedPage.source
    val state by model.state.collectAsStateWithLifecycle()
    val current = state.preview?.takeIf { it.id == selected }
    val revoked = model.imageVisitProblem(selected)
    val original = current?.access?.save.takeIf { revoked == null }
    val export =
        rememberArtifactExportControls(model, state, page, selected, saveLauncher, original)
    LaunchedEffect(model, selectedPage) { model.select(selected, selectedPage.item) }
    val source =
        current
            ?.info
            ?.sourceChatId
            ?.takeIf { revoked == null }
            ?.let { id ->
                threads.firstOrNull { it.id == id && it.hidden != true }
            }
    val openSource =
        if (source == null || onSource == null) null
        else {
            {
                export.cancelShare()
                page.restoreSource = true
                onSource(source)
            }
        }
    ImageViewerGroup(
        pager,
        wide,
        onBack,
        activeUnavailable = revoked != null || current?.problem.isImageUnavailable,
        toolbar = { number, expanded, toggle ->
            ArtifactLinkControls(
                current?.linkSource.takeIf { revoked == null },
                current?.item?.title.orEmpty(),
                model,
                export.snackbar,
            ) { links ->
                ImageViewerToolbar(
                    backLabel,
                    onBack,
                    wide,
                    expanded,
                    toggle,
                    export.enabled,
                    original?.let { { export.save(it) } },
                    export.share,
                    export.sharing,
                    onSource = openSource,
                    links = links,
                    restoreSourceFocus = page.restoreSource,
                    onSourceFocusRestored = { page.restoreSource = false },
                    pageNumber = number,
                )
            }
        },
    ) { index, zoom, viewer, modifier ->
        val image = visit.images[index]
        val id = image.source
        val active = zoom != null
        val thumbnail =
            if (visit.threadId != null)
                remember(model, visit.threadId, id) {
                        model.inlineImages.observeThumbnail(visit.threadId, id)
                    }
                    .collectAsStateWithLifecycle(model.inlineImages.thumbnail(visit.threadId, id))
                    .value
            else {
                val url = image.item?.thumbnail
                produceState<Bitmap?>(null, model, url) {
                        value = url?.let { model.thumbnail(it, cacheOnly = true) }
                    }
                    .value
            }
        val preview =
            model.imageVisitProblem(id)?.let { ArtifactPreviewState(id, null, problem = it) }
                ?: state.preview?.takeIf { active && it.id == id }
        ImageViewerPage(
            preview,
            model,
            image.description.ifBlank {
                preview?.item?.title ?: stringResource(R.string.artifact_image)
            },
            zoom,
            viewer,
            modifier,
            localFile = image.localFile,
            thumbnail = thumbnail,
            keyboardPaging = visit.images.size > 1,
            saveResult = export.result.takeIf { active },
            shareSnackbar = export.snackbar.takeIf { active },
        )
    }
}
