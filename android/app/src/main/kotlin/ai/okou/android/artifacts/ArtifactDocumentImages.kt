package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspacePageHost
import ai.okou.android.WorkspacePredictiveBackSpec
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.state.rememberArtifactPageState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel

internal data class ArtifactDocumentImages(
    val artifactId: String,
    val openingFocus: String,
    val visit: ArtifactPreviewVisit?,
)

internal fun artifactDocumentImageScope(id: String): String = "document:$id"

private data object DocumentPage

/** Keep the document's reading position while its bounded image visit owns the pane. */
@Composable
internal fun ArtifactDocumentLayers(
    model: ArtifactCatalogModel,
    preview: ArtifactPreviewState?,
    wide: Boolean,
    expanded: Boolean,
    onOpenImage: () -> Unit,
    captureDocumentPreview: Boolean = true,
    content: @Composable (ChatArtifactActions?) -> Unit,
) {
    val document = (preview?.content as? ArtifactContent.Text)?.markdown
    val documentId = preview?.id?.takeIf { document?.images?.isNotEmpty() == true }
    val interactive = LocalDestinationInteractive.current
    if (interactive && documentId != null) {
        key(model, documentId) {
            LifecycleEventEffect(Lifecycle.Event.ON_START) {
                model.inlineImages.revisit(artifactDocumentImageScope(documentId))
            }
        }
    }
    val open = model.documentImages?.takeIf { it.artifactId == preview?.id }
    val visit = open?.visit?.takeIf { document != null }
    val back = { if (open != null) model.closeDocumentImages(open) }
    val reading = rememberArtifactPageHolder()
    WorkspacePageHost(
        visit ?: DocumentPage,
        currentWindowSizeDp(),
        Modifier.fillMaxSize(),
        retainBackPreviews = true,
        captureBackPreview =
            captureDocumentPreview && documentId != null && !expanded && visit == null,
        predictiveBack =
            if (visit != null) WorkspacePredictiveBackSpec(DocumentPage, back) else null,
        transition = { from, to ->
            when {
                from == DocumentPage && to is ArtifactPreviewVisit ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Push,
                        to.opensImage && !expanded,
                    )
                to == DocumentPage && from is ArtifactPreviewVisit ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Pop,
                        from.opensImage && !expanded,
                    )
                else -> null
            }
        },
    ) {
        if (visit != null) {
            val owner = rememberViewModelStoreOwner()
            val viewer =
                viewModel<ArtifactCatalogModel>(viewModelStoreOwner = owner) {
                    model.documentImageModel(visit)
                }
            if (interactive) {
                LifecycleStartEffect(viewer) {
                    viewer.setActive(true, showCatalog = false)
                    onStopOrDispose { viewer.setActive(false) }
                }
            }
            val page = rememberArtifactPageState()
            ArtifactPreviewSequence(
                viewer,
                visit,
                wide,
                back,
                R.string.artifact_return_preview,
                page,
                rememberArtifactSaveLauncher(viewer, page),
                initiallyExpanded = expanded,
            )
        } else {
            val actions = documentId?.let { id ->
                ChatArtifactActions(
                    open = { _, focus ->
                        if (model.openDocumentImages(id, focus, autoPlay = false)) onOpenImage()
                    },
                    openInlineVideo = { _, focus ->
                        if (model.openDocumentImages(id, focus, autoPlay = true)) onOpenImage()
                    },
                    restoreKey = open?.openingFocus.takeIf { interactive },
                    restored = { model.restoreDocumentImageFocus(open) },
                    images = model.inlineImages,
                    threadId = artifactDocumentImageScope(id),
                )
            }
            reading.SaveableStateProvider("artifact") { content(actions) }
        }
    }
}
