package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouNavDisplay
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspacePageTransition
import ai.okou.android.retainLivePageContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Local files and archive entries share the same restricted Markdown behavior. */
class ReadOnlyPreviewMarkdown(
    internal val parse: (String) -> ArtifactMarkdownContent,
    internal val actions:
        @Composable
        (Boolean, (CopyFeedbackNotice) -> Unit) -> ArtifactDocumentActions,
)

private data object RootDocumentPage

/**
 * A diagram or a linked file rises over the document as its own preview. Archive entries, tables
 * and a code block's reader are levels inside the open one.
 */
internal fun previewOverlayTransition(
    from: Any,
    to: Any,
    stackDirection: WorkspacePageDirection?,
): WorkspacePageTransition? {
    val direction =
        stackDirection
            ?: WorkspacePageDirection.Push.takeIf {
                from is ArtifactDocumentOverlay && to is ArtifactDocumentOverlay
            }
            ?: return null
    val moving = if (direction == WorkspacePageDirection.Push) to else from
    return artifactPreviewTransition(
        direction,
        inside =
            moving !is ArtifactDocumentOverlay.Visit && moving !is ArtifactDocumentOverlay.Diagram,
    )
}

@Composable
fun PreviewOverlayHost(
    overlays: PreviewOverlayStack,
    wide: Boolean,
    markdown: ReadOnlyPreviewMarkdown,
    exportAccess: @Composable (String) -> (() -> Boolean),
    overlay: ArtifactDocumentOverlay? = null,
    closeDocument: (ArtifactDocumentOverlay) -> Unit = {},
    base: @Composable (ArtifactDocumentOverlay?) -> Unit,
) {
    val interactive = LocalDestinationInteractive.current
    val zipStack = retainLivePageContent(interactive, overlays.zipEntryStack)
    val sqliteOverlay = retainLivePageContent(interactive, overlays.sqliteTableOverlay)
    val backStack: List<Any> = buildList {
        add(RootDocumentPage)
        if (overlay != null) add(overlay)
        addAll(zipStack)
        if (sqliteOverlay != null) add(sqliteOverlay)
    }
    val topZip = zipStack.lastOrNull()
    val backHandler: (() -> Unit)? =
        when {
            sqliteOverlay != null -> ({ overlays.popSqliteTableOverlay(sqliteOverlay) })
            topZip != null -> ({ overlays.popZipOverlay(topZip) })
            overlay != null -> ({ closeDocument(overlay) })
            else -> null
        }
    OkouNavDisplay(
        backStack = backStack,
        modifier = Modifier.fillMaxSize(),
        contentKey = { page ->
            when (page) {
                is ArtifactDocumentOverlay -> "doc:${page.overlayId}"
                is ZipEntryOverlay -> "zip:${page.overlayId}"
                is SqliteTableOverlay -> "sqlite:${page.overlayId}"
                else -> RootDocumentPage
            }
        },
        onBack = backHandler,
        pauseOnDrag = true,
        transition = ::previewOverlayTransition,
    ) { entry ->
        when (entry) {
            is SqliteTableOverlay -> {
                val allowed = exportAccess(entry.openerArtifactId)
                SqliteTableDetailScreen(
                    overlay = entry,
                    wide = wide,
                    onBack = { overlays.popSqliteTableOverlay(entry) },
                    canExport = entry.canExport && allowed(),
                )
            }
            is ZipEntryOverlay ->
                ZipEntrySequenceScreen(
                    overlays = overlays,
                    overlay = entry,
                    wide = wide,
                    canExportArchive = exportAccess(entry.openerArtifactId),
                    markdown = markdown,
                )
            else -> base(entry as? ArtifactDocumentOverlay)
        }
    }
}
