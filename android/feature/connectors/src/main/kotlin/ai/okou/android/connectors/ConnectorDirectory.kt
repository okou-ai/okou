package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SyncFrontierStore
import ai.okou.android.api.generated.SyncFrontierStreamAction
import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissionsUpsertsItemAction
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.chat.ChatChanges
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The workspace owns one serial refresh loop. A write during a read wakes the next pass. */
internal class ConnectorDirectory(
    private val frontier: SyncFrontierStore? = null,
    private val read: suspend (Long?, Long?) -> ConnectorSyncPage,
) {
    private val revision = MutableStateFlow(0L)
    private var loadedRevision = 0L
    private var saved: ConnectorSyncPage? = null
    val current
        get() = saved?.takeIf { loadedRevision == revision.value }

    // Directory slugs fetch branding only. A denied account read invalidates the
    // checkpoint for account display until a later sync confirms membership.
    private val accountRejection = MutableStateFlow<Any?>(null)
    val currentAccounts
        get() = current?.takeIf { accountRejection.value == null }

    fun rejectAccounts() {
        accountRejection.value = Any()
    }

    private var pending: CompletableDeferred<Unit>? = null

    fun startSync(
        scope: CoroutineScope,
        userId: String,
        workspaceId: String,
        cache: WorkspaceSnapshot,
        changes: Flow<ChatChanges>,
        foreground: StateFlow<Boolean>,
        authorized: () -> Boolean,
        onFailure: (Exception) -> Unit,
        onChanged: () -> Unit,
    ) {
        // A reader can run before the launch. It must wait for restore or the first response.
        beginRead()
        scope.launch {
            val serializer = ConnectorSyncPage.serializer()
            // Order refresh and eviction before switching to the disk dispatcher.
            val writes = Mutex()
            // A disk failure belongs to this checkpoint, never to a newer read barrier.
            suspend fun persist(snapshot: ConnectorSyncPage?) {
                try {
                    writes.withLock { cache.write(serializer, snapshot) }
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (authorized()) onFailure(error)
                }
            }

            val restored = cache.read(serializer)
            if (!authorized()) return@launch
            // An access rejection must retire the checkpoint even during a slow refresh.
            launch { accountRejection.filterNotNull().collect { persist(null) } }
            if (
                restored != null &&
                    restored.accounts.reset &&
                    restored.permissions.reset &&
                    restored.userId == userId &&
                    restored.orgId == workspaceId
            ) {
                install(restored)
                onChanged()
            }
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
                    revision.drop(1).map { Unit },
                )
                .conflate()
                .collect {
                    if (!foreground.value || !authorized()) return@collect
                    val readRevision = revision.value
                    fun isCurrentRead() = revision.value == readRevision

                    val snapshot: ConnectorSyncPage
                    try {
                        snapshot =
                            refresh(userId, workspaceId) { authorized() && isCurrentRead() }
                                ?: return@collect
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (!authorized()) return@collect
                        // Access loss applies even if a write superseded this read.
                        if (error is ApiFailure.Http && error.status in setOf(401, 403, 404)) {
                            // A direct account read can populate the UI without a checkpoint.
                            install(null)
                            onChanged()
                            persist(null)
                            if (error.status == 404 || !authorized()) return@collect
                        } else if (isCurrentRead()) {
                            pending?.completeExceptionally(error)
                        }
                        onFailure(error)
                        return@collect
                    }
                    onChanged()
                    if (accountRejection.value == null) persist(snapshot)
                }
        }
    }

    fun beginRead() {
        if (pending?.isActive != true) pending = CompletableDeferred()
    }

    suspend fun accountSnapshot(): ConnectorSyncPage? {
        pending?.await()
        return currentAccounts
    }

    suspend fun snapshot(): ConnectorSyncPage? {
        pending?.await()
        return current
    }

    suspend fun requireAccountSnapshot(): ConnectorSyncPage =
        accountSnapshot() ?: read(null, null).applyingTo(null)

    private suspend fun requireSnapshot(): ConnectorSyncPage =
        snapshot() ?: read(null, null).applyingTo(null)

    fun install(snapshot: ConnectorSyncPage?): Boolean {
        val changed = saved != snapshot
        saved = snapshot
        loadedRevision = revision.value
        pending?.complete(Unit)
        pending = null
        return changed
    }

    fun invalidate() {
        if (saved != null) beginRead()
        revision.update { it + 1 }
    }

    suspend fun refresh(
        userId: String,
        orgId: String,
        canInstall: () -> Boolean,
    ): ConnectorSyncPage? {
        val decision = frontier?.takeConnectors()
        val base = saved?.takeIf { it.userId == userId && it.orgId == orgId }
        val rejection = accountRejection.value
        if (
            rejection == null &&
                decision != null &&
                decision.first.action == SyncFrontierStreamAction.UPTODATE &&
                decision.second.action == SyncFrontierStreamAction.UPTODATE &&
                base != null &&
                loadedRevision == revision.value
        ) {
            if (canInstall()) install(base)
            return null
        }
        val result = read(base?.accounts?.throughSeq, base?.permissions?.throughSeq)
        currentCoroutineContext().ensureActive()
        if (!canInstall()) return null
        require(result.userId == userId && result.orgId == orgId)
        val next = result.applyingTo(base)
        // Recreate an evicted checkpoint even when the new read has no changes.
        val reauthorized = rejection != null && accountRejection.compareAndSet(rejection, null)
        return if (install(next) || reauthorized) next else null
    }

    suspend fun policies(slug: String): Map<String, ConnectorMemberPolicy> =
        policies(requireSnapshot(), slug)

    fun policies(
        snapshot: ConnectorSyncPage,
        slug: String,
    ): Map<String, ConnectorMemberPolicy> {
        val now = Clock.System.now()
        return snapshot.accounts.upserts
            .filter { it.connectorSlug == slug }
            .associate {
                val expiry = it.chatAccessExpiresAt?.let(Instant::parse)
                val enabled = it.chatAccessAllowed && (expiry == null || expiry > now)
                it.id to ConnectorMemberPolicy(it.chatAccessAllowed, enabled, expiry)
            }
    }

    suspend fun grants(slug: String): Map<String, ConnectorPermissionGrant> {
        val snapshot = requireSnapshot()
        if (snapshot.accounts.upserts.none { it.connectorSlug == slug }) {
            throw ApiFailure.Http(404, null, null, null)
        }
        val now = Clock.System.now()
        return snapshot.permissions.upserts
            .filter { it.connectorSlug == slug }
            .mapNotNull {
                val expiry = it.expiresAt?.let(Instant::parse)
                if (expiry != null && expiry <= now) return@mapNotNull null
                val policy =
                    if (it.action == ConnectorSyncPagePermissionsUpsertsItemAction.ALLOW)
                        ConnectorFirewallPolicy.Allow
                    else ConnectorFirewallPolicy.Deny
                it.permission to ConnectorPermissionGrant(policy, expiry)
            }
            .toMap()
    }
}

internal fun ConnectorSyncPage.applyingTo(base: ConnectorSyncPage?): ConnectorSyncPage {
    require(base == null || (userId == base.userId && orgId == base.orgId))
    fun <T> replay(
        previous: Long?,
        through: Long,
        reset: Boolean,
        rows: List<T>?,
        deletes: List<String>,
        upserts: List<T>,
        id: (T) -> String,
    ): List<T> {
        if (reset) return upserts
        require(previous != null && previous <= through)
        val data = requireNotNull(rows).associateByTo(linkedMapOf(), id)
        for (key in deletes) data.remove(key)
        for (row in upserts) data[id(row)] = row
        return data.values.toList()
    }
    return copy(
        accounts =
            accounts.run {
                copy(
                    reset = true,
                    deletes = emptyList(),
                    upserts =
                        replay(
                            base?.accounts?.throughSeq,
                            throughSeq,
                            reset,
                            base?.accounts?.upserts,
                            deletes,
                            upserts,
                        ) {
                            it.id
                        },
                )
            },
        permissions =
            permissions.run {
                copy(
                    reset = true,
                    deletes = emptyList(),
                    upserts =
                        replay(
                            base?.permissions?.throughSeq,
                            throughSeq,
                            reset,
                            base?.permissions?.upserts,
                            deletes,
                            upserts,
                        ) {
                            it.id
                        },
                )
            },
    )
}
