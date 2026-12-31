package ai.okou.android.connectors

import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissionsUpsertsItemAction
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The workspace owns one serial refresh loop. A write during a read wakes the next pass. */
class ConnectorDirectory
internal constructor(
    private val read: suspend (Long?, Long?) -> ConnectorSyncPage,
) {
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private var loadedRevision = 0L
    private var saved: ConnectorSyncPage? = null
    internal val current
        get() = saved?.takeIf { loadedRevision == revision.value }

    fun install(snapshot: ConnectorSyncPage?): Boolean {
        if (saved == snapshot) return false
        saved = snapshot
        return true
    }

    fun invalidate() {
        revision.update { it + 1 }
    }

    suspend fun refresh(userId: String, orgId: String): ConnectorSyncPage? {
        val base = saved
        val start = revision.value
        val result = read(base?.accounts?.throughSeq, base?.permissions?.throughSeq)
        require(result.userId == userId && result.orgId == orgId)
        val next = result.applyingTo(base)
        if (revision.value != start) return null
        loadedRevision = start
        saved = next
        return next.takeUnless { it == base }
    }

    internal fun policies(slug: String): Map<String, ConnectorMemberPolicy>? {
        val now = Clock.System.now()
        return current
            ?.accounts
            ?.upserts
            ?.filter { it.connectorSlug == slug }
            ?.associate {
                val expiry = it.chatAccessExpiresAt?.let(Instant::parse)
                val enabled = it.chatAccessAllowed && (expiry == null || expiry > now)
                it.id to ConnectorMemberPolicy(it.chatAccessAllowed, enabled, expiry)
            }
            ?.takeIf { it.isNotEmpty() }
    }

    internal fun grants(slug: String): Map<String, ConnectorPermissionGrant>? {
        val snapshot = current ?: return null
        if (snapshot.accounts.upserts.none { it.connectorSlug == slug }) return null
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
