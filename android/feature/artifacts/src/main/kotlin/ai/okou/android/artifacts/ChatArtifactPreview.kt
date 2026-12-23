package ai.okou.android.artifacts

import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.state.rememberArtifactPageState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
fun ChatArtifactSequence(
    model: ArtifactCatalogModel,
    visit: ArtifactPreviewVisit,
    wide: Boolean,
    onBack: () -> Unit,
    actions: ArtifactPreviewActions,
    handleSystemBack: Boolean = true,
) {
    LiveDestinationBackHandler(enabled = handleSystemBack, onBack = onBack)
    val entry = visit.entries.singleOrNull()
    val diagram = entry?.diagram
    if (entry != null && diagram != null) {
        key(diagram) {
            ChatDiagramViewer(
                diagram,
                entry.description,
                wide,
                onBack,
                current = {
                    model.previewVisit === visit && visit.edge != ArtifactPreviewEdge.Denied
                },
            )
        }
        return
    }
    val page = rememberArtifactPageState()
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    if (LocalDestinationInteractive.current && rememberDestinationActivated(model, visit)) {
        // A page under the finger is only paused. Letting its file go there would drop a picture to
        // its fallback in mid-pull and read it again afterwards, so only a stop or an exit does.
        LifecycleResumeEffect(model, visit) {
            model.setActive(true, showCatalog = false)
            onPauseOrDispose {}
        }
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { model.setActive(false) }
        DisposableEffect(model, visit) { onDispose { model.setActive(false) } }
    }
    ArtifactDocumentHost(
        model,
        visit,
        wide,
        onBack,
        UiR.string.okou_back,
        page,
        saveLauncher,
        actions,
    )
}

@Composable
fun ChatArtifactLinkPreview(
    model: ArtifactCatalogModel,
    link: String,
    wide: Boolean,
    onClose: () -> Unit,
    actions: ArtifactPreviewActions,
    threadId: String? = null,
    handleSystemBack: Boolean = true,
) {
    val scopeTitle =
        stringResource(
            when {
                parsePreviewTarget(link) is PreviewTarget.ChatAttachment -> actions.attachmentsLabel
                threadId != null -> actions.replyContentLabel
                else -> R.string.artifact_title
            },
        )
    val initialMode =
        remember(model, link, threadId) {
            model.knownArtifactKind(link, threadId)?.previewMode() ?: ArtifactPreviewMode.Standard
        }
    val page = rememberArtifactPageState { id ->
        model.observePreview(id).value?.info?.item?.kind
    }
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(model, link, threadId) {
            model.select(link, sourceChatId = threadId)
            model.setActive(true, showCatalog = false)
            onPauseOrDispose { model.setActive(false) }
        }
    }
    LiveDestinationBackHandler(enabled = handleSystemBack, onBack = onClose)
    Column(Modifier.fillMaxSize()) {
        ArtifactSelectionPreview(
            model,
            page = page,
            selectedId = link,
            wide = wide,
            saveLauncher = saveLauncher,
            onBack = onClose,
            backLabel = UiR.string.okou_back,
            actions = actions,
            scopeTitle = scopeTitle,
            openingMode = initialMode,
        )
    }
}
