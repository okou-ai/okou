package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import ai.okou.android.connectors.ConnectorDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

internal suspend fun observeConnectorDirectory(
    directory: ConnectorDirectory,
    identity: WorkspaceIdentity,
    cache: ChatCacheStore.Lease,
    features: WorkspaceFeatureSwitches,
    changes: Flow<ChatChanges>,
    foreground: StateFlow<Boolean>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    invalidate: () -> Unit,
) {
    val serializer = ConnectorSyncPage.serializer()
    val saved =
        cache.readConnectorDirectory(serializer)?.takeIf {
            it.accounts.reset &&
                it.permissions.reset &&
                it.userId == identity.userId &&
                it.orgId == identity.workspaceId
        }
    if (saved != null && authorized() && features.snapshot.value["connectorLocalSync"] != false) {
        directory.install(saved)
        invalidate()
    }
    // Join the workspace feature read on a cold start, including when the other
    // directory has already restored its own checkpoint.
    if (saved == null && features.snapshot.value["connectorLocalSync"] == null) {
        try {
            features.read()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            directory.failed(error)
            onFailure(error)
        }
    }
    features.snapshot
        .map { it["connectorLocalSync"] }
        .distinctUntilChanged()
        .collectLatest { enabled ->
            if (!authorized()) return@collectLatest
            if (enabled == false) {
                if (directory.install(null)) invalidate()
                cache.writeConnectorDirectory(serializer, null)
            } else if (enabled == true || saved != null) {
                if (enabled == true && saved == null) directory.beginRead()
                merge(
                        foreground.filter { it }.map { Unit },
                        changes
                            .filter {
                                it.resync ||
                                    it.connectorAccountAccess ||
                                    it.connectorPermissions ||
                                    it.connectorSlugs.isNotEmpty()
                            }
                            .map { Unit },
                        directory.changes.drop(1).map { Unit },
                    )
                    .conflate()
                    .collect {
                        if (!foreground.value || !authorized()) return@collect
                        try {
                            val snapshot = directory.refresh(identity.userId, identity.workspaceId)
                            if (snapshot != null && authorized()) {
                                invalidate()
                                cache.writeConnectorDirectory(serializer, snapshot)
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            if (error is ApiFailure.Http && error.status in setOf(401, 403, 404)) {
                                if (directory.install(null)) invalidate()
                                cache.writeConnectorDirectory(serializer, null)
                                if (error.status == 404) return@collect
                            } else {
                                directory.failed(error)
                            }
                            onFailure(error)
                        }
                    }
            }
        }
}
