package ai.okou.android.artifacts

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun artifactMenuActions(
    model: ArtifactCatalogModel,
    item: ArtifactItem,
    link: String? = null,
    onFavoriteFailure: () -> Unit,
): ViewerOverflowActions =
    // A live row can supply ownership or a new thumbnail while a cached row's menu is open.
    key(model, item.id, link, item.kind, item.isOwner == false) {
        val actions = model.actions
        val scope = rememberCoroutineScope()
        var lookup by remember { mutableStateOf<Job?>(null) }
        var resolved by remember { mutableStateOf<ArtifactItem?>(null) }
        var failed by remember { mutableStateOf(false) }
        var confirmation by remember { mutableStateOf<ArtifactItem?>(null) }
        val target =
            when {
                link != null -> resolved
                item.isOwner != null -> item
                else -> resolved ?: item
            }
        confirmation
            ?.takeIf { target?.isOwner == true }
            ?.let { request ->
                DeleteArtifactDialog(
                    request,
                    actions,
                    source = item.id,
                    dismiss = { confirmation = null },
                )
            }
        ViewerOverflowActions(
            hasActions = true,
            panelOpen = confirmation != null,
            onOpen = {
                if (
                    item.kind != ArtifactKind.Unavailable &&
                        (link != null || item.isOwner == null || actions.favorite(item) == null)
                ) {
                    lookup?.cancel()
                    resolved = null
                    failed = false
                    lookup = scope.launch {
                        try {
                            resolved =
                                retryArtifactOperation(canRetry = model::isAuthorized) {
                                    actions.resolve(item, link)
                                }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            model.handleSessionFailure(error)
                            failed = true
                        }
                    }
                }
            },
            menuItems = {
                buildList {
                    val favorite = target?.let(actions::favorite)
                    val enabled = target != null && !actions.busy(target.id)
                    if (target != null && favorite != null) {
                        add(
                            WorkspaceMenuItem(
                                stringResource(
                                    if (favorite) R.string.artifact_unfavorite
                                    else R.string.artifact_favorite,
                                ),
                                R.drawable.okou_ic_star,
                                enabled = enabled,
                            ) {
                                actions.setFavorite(target, !favorite, onFavoriteFailure)
                            },
                        )
                    }
                    if (
                        favorite == null ||
                            (target.isOwner == null && item.kind != ArtifactKind.Unavailable)
                    ) {
                        add(
                            WorkspaceMenuItem(
                                stringResource(
                                    if (failed) R.string.artifact_actions_failed
                                    else R.string.artifact_link_loading,
                                ),
                                enabled = false,
                                onClick = {},
                            ),
                        )
                    }
                    if (target?.isOwner == true) {
                        add(
                            WorkspaceMenuItem(
                                stringResource(UiR.string.okou_action_delete),
                                UiR.drawable.okou_ic_delete,
                                enabled = enabled,
                                destructive = true,
                            ) {
                                confirmation = target
                            },
                        )
                    }
                }
            },
        )
    }

@Composable
private fun DeleteArtifactDialog(
    item: ArtifactItem,
    actions: ArtifactActions,
    source: String,
    dismiss: () -> Unit,
) {
    val pending = actions.deleting(item.id)
    var failed by remember(item) { mutableStateOf(false) }
    val impact =
        when (item.kind) {
            ArtifactKind.Website,
            ArtifactKind.Presentation -> R.string.artifact_delete_site
            ArtifactKind.SharedConversation -> R.string.artifact_delete_chat
            else -> R.string.artifact_delete_file
        }
    OkouConfirmationDialog(
        title = stringResource(R.string.artifact_delete_title),
        confirm = stringResource(UiR.string.okou_action_delete),
        destructive = true,
        confirmPending = pending,
        confirmEnabled = !actions.busy(item.id),
        dismissEnabled = !pending,
        pendingConfirmLabel = stringResource(UiR.string.okou_action_deleting),
        onDismiss = dismiss,
        onConfirm = {
            failed = false
            actions.delete(item, source) { failed = true }
        },
        actionStatus =
            if (!failed) null
            else {
                {
                    Text(
                        stringResource(R.string.artifact_delete_failed),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
    ) {
        Text(stringResource(impact, item.title))
    }
}
