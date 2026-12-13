package ai.okou.android

import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.artifactPreviewTransition
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.state.WorkspaceTarget
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize

internal sealed interface WorkspaceDetailPage {
    data class Hub(val kind: HubDetailKind) : WorkspaceDetailPage

    data class Main(val target: WorkspaceTarget, val composerKey: String?) : WorkspaceDetailPage

    data class Find(val visit: ConversationFindVisit) : WorkspaceDetailPage

    data class Resources(val threadId: String) : WorkspaceDetailPage

    data class InlineArtifact(
        val stateKey: String,
        val ownerKey: Any,
        val link: String,
        val threadId: String? = null,
        val visit: ArtifactPreviewVisit? = null,
        val opensImage: Boolean = false,
    ) : WorkspaceDetailPage

    data class FullCode(val visit: ConversationCodeVisit) : WorkspaceDetailPage
}

internal sealed interface WorkspaceDetailOrigin {
    data object ForYou : WorkspaceDetailOrigin

    data object HubArtifact : WorkspaceDetailOrigin

    data class Recovery(val target: WorkspaceTarget) : WorkspaceDetailOrigin
}

internal data class WorkspaceDetailRoute(
    val page: WorkspaceDetailPage,
    val linkDepth: Int,
    val linkGeneration: Int,
    val origin: WorkspaceDetailOrigin? = null,
) {
    val key: Any
        get() = page.key
}

internal val WorkspaceDetailPage.key: Any
    get() =
        when (this) {
            is WorkspaceDetailPage.Hub -> "hub:${kind.name}"
            is WorkspaceDetailPage.Main -> composerKey ?: this
            is WorkspaceDetailPage.InlineArtifact -> stateKey
            else -> this
        }

internal fun workspaceDetailContent(
    route: WorkspaceDetailRoute,
    viewport: IntSize,
    animate: Boolean,
    predictiveBack: LivePredictiveBackSpec<WorkspaceDetailRoute>?,
    content: @Composable ColumnScope.(WorkspaceDetailPage) -> Unit,
): @Composable (Modifier) -> Unit = { modifier ->
    LivePageHost(
        route,
        viewport,
        modifier,
        transition = ::workspaceDetailTransition,
        contentKey = WorkspaceDetailRoute::key,
        enabled = animate,
        pauseOnDrag = route.page is WorkspaceDetailPage.InlineArtifact,
        predictiveBack = predictiveBack,
    ) { entry ->
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            content(entry.page)
        }
    }
}

internal fun workspaceDetailTransition(
    from: WorkspaceDetailRoute,
    to: WorkspaceDetailRoute,
): WorkspacePageTransition? {
    if (from.key == to.key) return null
    val source = from.page
    val destination = to.page
    val direction =
        when {
            isFindPair(source, destination) ->
                return WorkspacePageTransition(
                    if (destination is WorkspaceDetailPage.Find) WorkspacePageDirection.Push
                    else WorkspacePageDirection.Pop,
                    WorkspacePageMotion.FadeThrough,
                )
            to.linkGeneration == from.linkGeneration && to.linkDepth > from.linkDepth ->
                WorkspacePageDirection.Push
            to.linkGeneration == from.linkGeneration && to.linkDepth < from.linkDepth ->
                WorkspacePageDirection.Pop
            isConversationSubpage(source, destination) ->
                return artifactPreviewTransition(
                    WorkspacePageDirection.Push,
                    (destination as? WorkspaceDetailPage.InlineArtifact)?.opensImage == true,
                )
            isConversationSubpage(destination, source) ->
                return artifactPreviewTransition(
                    WorkspacePageDirection.Pop,
                    (source as? WorkspaceDetailPage.InlineArtifact)?.opensImage == true,
                )
            isContextualDestination(source, destination, to.origin) -> WorkspacePageDirection.Push
            isContextualDestination(destination, source, from.origin) -> WorkspacePageDirection.Pop
            else -> return null
        }
    return WorkspacePageTransition(direction)
}

private fun isFindPair(source: WorkspaceDetailPage, destination: WorkspaceDetailPage): Boolean =
    (source is WorkspaceDetailPage.Main &&
        destination is WorkspaceDetailPage.Find &&
        source.target == WorkspaceTarget.Chat(destination.visit.threadId)) ||
        (source is WorkspaceDetailPage.Find &&
            destination is WorkspaceDetailPage.Main &&
            destination.target == WorkspaceTarget.Chat(source.visit.threadId))

private fun isConversationSubpage(
    source: WorkspaceDetailPage,
    destination: WorkspaceDetailPage,
): Boolean {
    val main = source as? WorkspaceDetailPage.Main ?: return false
    val threadId = (main.target as? WorkspaceTarget.Chat)?.id
    return when (destination) {
        is WorkspaceDetailPage.Resources -> threadId == destination.threadId
        is WorkspaceDetailPage.FullCode -> threadId == destination.visit.threadId
        is WorkspaceDetailPage.InlineArtifact -> main.key == destination.ownerKey
        else -> false
    }
}

private fun isContextualDestination(
    source: WorkspaceDetailPage,
    destination: WorkspaceDetailPage,
    origin: WorkspaceDetailOrigin?,
): Boolean =
    when (origin) {
        WorkspaceDetailOrigin.ForYou ->
            source is WorkspaceDetailPage.Main &&
                source.target == WorkspaceTarget.ForYou &&
                destination is WorkspaceDetailPage.Main &&
                destination.target is WorkspaceTarget.Chat
        WorkspaceDetailOrigin.HubArtifact ->
            source == WorkspaceDetailPage.Hub(HubDetailKind.Artifact) &&
                destination is WorkspaceDetailPage.Main &&
                destination.target is WorkspaceTarget.Chat
        is WorkspaceDetailOrigin.Recovery ->
            source is WorkspaceDetailPage.Main &&
                source.target == origin.target &&
                destination is WorkspaceDetailPage.Main &&
                destination.target is WorkspaceTarget.NewChat
        null -> false
    }
