package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouNavDisplay
import ai.okou.android.WorkspacePageDirection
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

private fun ArtifactDocumentOverlay.usesImageTransition(): Boolean =
    when (this) {
        is ArtifactDocumentOverlay.Diagram -> !initiallyExpanded
        is ArtifactDocumentOverlay.Visit -> visit.opensImage && !initiallyExpanded
        is ArtifactDocumentOverlay.FullCode -> false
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
        transition = { from, to, stackDirection ->
            val direction =
                stackDirection
                    ?: WorkspacePageDirection.Push.takeIf {
                        from is ArtifactDocumentOverlay && to is ArtifactDocumentOverlay
                    }
                    ?: return@OkouNavDisplay null
            val image =
                if (direction == WorkspacePageDirection.Push) {
                    when (to) {
                        is ArtifactDocumentOverlay -> to.usesImageTransition()
                        is ZipEntryOverlay -> to.usesImageTransition(settled = false)
                        else -> false
                    }
                } else {
                    when (from) {
                        is ArtifactDocumentOverlay -> from.usesImageTransition()
                        is ZipEntryOverlay -> from.usesImageTransition(settled = true)
                        else -> false
                    }
                }
            artifactPreviewTransition(direction, image)
        },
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
