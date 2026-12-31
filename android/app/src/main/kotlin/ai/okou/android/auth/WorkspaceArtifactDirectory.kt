package ai.okou.android.auth

import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.artifacts.ArtifactService
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

internal suspend fun observeArtifactDirectory(
    service: ArtifactService,
    identity: WorkspaceIdentity,
    cache: ChatCacheStore.Lease,
    changes: Flow<ChatChanges>,
    foreground: StateFlow<Boolean>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    invalidate: () -> Unit,
) {
    val serializer = ArtifactSyncPage.serializer()
    val saved =
        cache.readArtifactDirectory(serializer)?.takeIf {
            it.reset &&
                !it.more &&
                it.userId == identity.userId &&
                it.orgId == identity.workspaceId &&
                it.favorites?.let { favorites -> favorites.reset && !favorites.more } != false
        }
    if (saved != null && authorized()) {
        service.installDirectory(saved)
        invalidate()
    }
    merge(
            foreground.filter { it }.map { Unit },
            service.directoryChanges,
            changes.filter { it.resync || it.artifactDirectory }.map { Unit },
        )
        .conflate()
        .collect {
            if (!foreground.value || !authorized()) return@collect
            try {
                val snapshot = service.refreshDirectory(identity.userId, identity.workspaceId)
                if (snapshot != null && authorized()) {
                    invalidate()
                    cache.writeArtifactDirectory(serializer, snapshot)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                service.directoryFailed(error)
                onFailure(error)
            }
        }
}
