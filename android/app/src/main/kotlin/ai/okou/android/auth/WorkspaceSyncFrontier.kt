package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SyncFrontierCursors
import ai.okou.android.api.generated.SyncFrontierResponse
import ai.okou.android.api.generated.SyncFrontierStream
import ai.okou.android.api.generated.SyncFrontierStreamAction
import ai.okou.android.artifacts.ArtifactSyncDecision
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import ai.okou.android.connectors.ConnectorSyncDecision
import ai.okou.android.remotedevices.SavedComputers
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

internal fun WorkspaceRealtime.startSyncFrontier(
    owner: WorkspaceSession,
    identity: WorkspaceIdentity,
    cache: ChatCacheStore.Lease,
    savedComputers: SavedComputers,
    foreground: StateFlow<Boolean>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
) {
    owner.syncFrontier?.start(viewModelScope, changes, foreground, authorized, onFailure) {
        readCachedFrontierCursors(owner, identity, cache, savedComputers)
    }
}

/** One response per workspace refresh. Readers already waiting stay with that response. */
class WorkspaceSyncFrontier
internal constructor(
    private val identity: WorkspaceIdentity,
    private val read: suspend (SyncFrontierCursors) -> SyncFrontierResponse?,
) {
    private val current = AtomicReference<CompletableDeferred<Decisions?>?>()

    internal suspend fun takeChatThreads() = current.get()?.await()?.chatThreads?.getAndSet(null)

    internal suspend fun takeProjects() = current.get()?.await()?.projects?.getAndSet(null)

    internal suspend fun takeArtifacts() = current.get()?.await()?.artifacts?.getAndSet(null)

    internal suspend fun takeConnectors() = current.get()?.await()?.connectors?.getAndSet(null)

    internal suspend fun takeDevicesCurrent() =
        current.get()?.await()?.devicesCurrent?.getAndSet(null)

    internal fun start(
        scope: CoroutineScope,
        changes: Flow<ChatChanges>,
        foreground: StateFlow<Boolean>,
        authorized: () -> Boolean,
        onFailure: (Exception) -> Unit,
        readCursors: suspend () -> SyncFrontierCursors,
    ) {
        // Entry readers can run before the first foreground event reaches the collector.
        current.set(CompletableDeferred())
        scope
            .launch {
                // Both sources must keep draining into one pending refresh while a read is busy.
                channelFlow {
                    launch { foreground.collect { if (it) send(Unit) } }
                    changes.collect { if (it.resync) send(Unit) }
                }
                    .conflate()
                    .collect {
                        val previous = current.get() ?: return@collect
                        val gate =
                            if (previous.isCompleted) {
                                CompletableDeferred<Decisions?>().also { current.set(it) }
                            } else previous
                        var decisions: Decisions? = null
                        try {
                            if (!foreground.value || !authorized()) return@collect
                            val response = read(readCursors()) ?: return@collect
                            currentCoroutineContext().ensureActive()
                            if (!authorized()) return@collect
                            if (
                                response.userId != identity.userId ||
                                    response.orgId != identity.workspaceId
                            ) {
                                throw ApiFailure.IncompatibleResponse()
                            }
                            decisions = Decisions(response)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            onFailure(error)
                        } finally {
                            gate.complete(decisions)
                        }
                    }
            }
            .invokeOnCompletion { close() }
    }

    internal fun close() {
        current.getAndSet(null)?.complete(null)
    }
}

private class Decisions(response: SyncFrontierResponse) {
    val chatThreads = AtomicReference<SyncFrontierStream?>(response.chatThreads)
    val projects = AtomicReference<SyncFrontierStream?>(response.projects)
    val artifacts = AtomicReference<ArtifactSyncDecision?>(response.artifactDecision())
    val connectors =
        AtomicReference<ConnectorSyncDecision?>(
            ConnectorSyncDecision(
                accountsCurrent =
                    response.connectorAccounts.action == SyncFrontierStreamAction.UPTODATE,
                permissionsCurrent =
                    response.connectorPermissions.action == SyncFrontierStreamAction.UPTODATE,
            ),
        )
    val devicesCurrent =
        AtomicReference<Boolean?>(response.devices.action == SyncFrontierStreamAction.UPTODATE)
}

private fun SyncFrontierResponse.artifactDecision(): ArtifactSyncDecision {
    val snapshot = artifacts.takeIf { it.action == SyncFrontierStreamAction.SNAPSHOT }
    return ArtifactSyncDecision(
        artifactsCurrent = artifacts.action == SyncFrontierStreamAction.UPTODATE,
        favoritesCurrent = artifactFavorites.action == SyncFrontierStreamAction.UPTODATE,
        snapshotUrl = snapshot?.url,
        snapshotHasTail = snapshot?.hasTail,
    )
}

private fun <T> CoroutineScope.cachedCursor(read: suspend () -> T) = async {
    try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A missing local cursor lets the server choose the initial sync for this stream.
        null
    }
}

private suspend fun readCachedFrontierCursors(
    owner: WorkspaceSession,
    identity: WorkspaceIdentity,
    cache: ChatCacheStore.Lease,
    savedComputers: SavedComputers,
): SyncFrontierCursors = coroutineScope {
    val chatThreads = cachedCursor { cache.load()?.checkpoint?.cursor?.seqId }
    val projects = cachedCursor { cache.loadProjects()?.checkpoint?.cursor?.seqId }
    val artifacts = cachedCursor {
        owner.artifacts.cachedDirectoryCursors(
            identity.userId,
            identity.workspaceId,
            cache.artifactDirectory,
        )
    }
    val connectors = cachedCursor {
        owner.connectors?.cachedDirectoryCursors(
            identity.userId,
            identity.workspaceId,
            cache.connectorDirectory,
        )
    }
    val devices = cachedCursor { savedComputers.cachedCursor() }
    val artifactCursors = artifacts.await()
    val connectorCursors = connectors.await()
    SyncFrontierCursors(
        chatThreads = chatThreads.await(),
        projects = projects.await(),
        artifacts = artifactCursors?.first,
        artifactFavorites = artifactCursors?.second,
        connectorAccounts = connectorCursors?.first,
        connectorPermissions = connectorCursors?.second,
        devices = devices.await(),
    )
}
