package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SyncFrontierCursors
import ai.okou.android.api.SyncFrontierStore
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

internal suspend fun observeSyncFrontier(
    owner: WorkspaceSession,
    frontier: SyncFrontierStore,
    identity: WorkspaceIdentity,
    cache: ChatCacheStore.Lease,
    changes: Flow<ChatChanges>,
    foreground: StateFlow<Boolean>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
) {
    merge(
            foreground.filter { it }.map { Unit },
            changes.filter { it.resync }.map { Unit },
        )
        .conflate()
        .collect {
            if (!foreground.value || !authorized()) {
                frontier.release()
                return@collect
            }
            frontier.begin()
            try {
                val cursors = readCachedFrontierCursors(identity, cache)
                val response = owner.readSyncFrontier(cursors)
                if (response == null) {
                    frontier.release()
                    return@collect
                }
                if (response.userId != identity.userId || response.orgId != identity.workspaceId) {
                    throw ApiFailure.IncompatibleResponse()
                }
                frontier.publish(response)
            } catch (error: CancellationException) {
                frontier.release()
                throw error
            } catch (error: Exception) {
                frontier.release()
                onFailure(error)
            }
        }
}

private suspend fun readCachedFrontierCursors(
    identity: WorkspaceIdentity,
    cache: ChatCacheStore.Lease,
): SyncFrontierCursors = coroutineScope {
    val chatThreads = async { runCatching { cache.load()?.checkpoint?.cursor?.seqId }.getOrNull() }
    val projects = async {
        runCatching { cache.loadProjects()?.checkpoint?.cursor?.seqId }.getOrNull()
    }
    val artifacts = async {
        runCatching {
                cache.artifactDirectory.read(ArtifactSyncPage.serializer())?.takeIf {
                    it.reset &&
                        !it.more &&
                        it.userId == identity.userId &&
                        it.orgId == identity.workspaceId &&
                        it.favorites?.let { fav -> fav.reset && !fav.more } != false
                }
            }
            .getOrNull()
    }
    val connectors = async {
        runCatching {
                cache.connectorDirectory.read(ConnectorSyncPage.serializer())?.takeIf {
                    it.accounts.reset &&
                        it.permissions.reset &&
                        it.userId == identity.userId &&
                        it.orgId == identity.workspaceId
                }
            }
            .getOrNull()
    }
    val devices = async {
        runCatching {
                cache.computerDirectory.read(RemoteDeviceSyncPage.serializer())?.takeIf {
                    it.reset && !it.more && it.forMember(identity)
                }
            }
            .getOrNull()
    }
    val artifactPage = artifacts.await()
    val connectorPage = connectors.await()
    SyncFrontierCursors(
        chatThreads = chatThreads.await(),
        projects = projects.await(),
        artifacts = artifactPage?.throughSeq,
        artifactFavorites = artifactPage?.favorites?.throughSeq,
        connectorAccounts = connectorPage?.accounts?.throughSeq,
        connectorPermissions = connectorPage?.permissions?.throughSeq,
        devices = devices.await()?.throughSeq,
    )
}
