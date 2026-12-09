package ai.okou.android.artifacts

import ai.okou.android.LocalWorkspacePaneInteractive
import ai.okou.android.R
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspacePageHost
import ai.okou.android.WorkspacePaneBackHandler
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.retainWorkspacePageValue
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
    content: @Composable (ChatArtifactActions?) -> Unit,
) {
    val document = (preview?.content as? ArtifactContent.Text)?.markdown
    val documentId = preview?.id?.takeIf { document?.images?.isNotEmpty() == true }
    val interactive = LocalWorkspacePaneInteractive.current
    if (interactive && documentId != null) {
        key(model, documentId) {
            LifecycleEventEffect(Lifecycle.Event.ON_START) {
                model.inlineImages.revisit(artifactDocumentImageScope(documentId))
            }
        }
    }
    val open =
        retainWorkspacePageValue(
            interactive,
            model.documentImages?.takeIf { it.artifactId == preview?.id },
        )
    val visit = open?.visit?.takeIf { document != null }
    val reading = rememberArtifactPageHolder()
    fun pageContent(): @Composable () -> Unit = {
        if (visit != null) {
            val owner = rememberViewModelStoreOwner()
            val viewer =
                viewModel<ArtifactCatalogModel>(viewModelStoreOwner = owner) {
                    model.documentImageModel(visit)
                }
            val back = { model.closeDocumentImages(open) }
            WorkspacePaneBackHandler(onBack = back)
            if (LocalWorkspacePaneInteractive.current) {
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
                    restoreKey =
                        open?.openingFocus.takeIf { LocalWorkspacePaneInteractive.current },
                    restored = { model.restoreDocumentImageFocus(open) },
                    images = model.inlineImages,
                    threadId = artifactDocumentImageScope(id),
                )
            }
            reading.SaveableStateProvider("artifact") { content(actions) }
        }
    }
    WorkspacePageHost(
        visit ?: DocumentPage,
        currentWindowSizeDp(),
        Modifier.fillMaxSize(),
        direction = { from, to ->
            when {
                from == DocumentPage -> WorkspacePageDirection.Push
                to == DocumentPage -> WorkspacePageDirection.Pop
                else -> null
            }
        },
        enabled = interactive,
        content = pageContent(),
    )
}
