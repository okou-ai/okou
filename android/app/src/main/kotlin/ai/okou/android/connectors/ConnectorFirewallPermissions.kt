package ai.okou.android.connectors

import ai.okou.android.chat.PermissionDuration
import kotlin.time.Instant

internal const val OTHER_CONNECTOR_ENDPOINTS = "__unknown__"

internal enum class ConnectorFirewallPolicy {
    Allow,
    Deny,
    Ask,
}

internal enum class ConnectorFirewallChoice(
    val policy: ConnectorFirewallPolicy,
    val duration: PermissionDuration? = null,
) {
    AllowAlways(ConnectorFirewallPolicy.Allow, PermissionDuration.Always),
    AllowHour(ConnectorFirewallPolicy.Allow, PermissionDuration.Hour),
    AllowDay(ConnectorFirewallPolicy.Allow, PermissionDuration.Day),
    AllowWeek(ConnectorFirewallPolicy.Allow, PermissionDuration.Week),
    Deny(ConnectorFirewallPolicy.Deny),
}

internal data class ConnectorFirewallGroup(
    val category: String?,
    val permissions: List<ConnectorPermission>,
)

internal class ConnectorPermissionCatalog(
    val label: String,
    val icon: ConnectorBrandIcon?,
    permissions: List<ConnectorPermission>,
    categories: Map<String, String>?,
    displayOrder: List<String>,
    private val permissionDefault: ConnectorFirewallPolicy,
    private val unknownPolicy: ConnectorFirewallPolicy,
    private val overrides: Map<String, ConnectorFirewallPolicy>,
) {
    private val permissionsByName =
        permissions.filterNot { it.name == OTHER_CONNECTOR_ENDPOINTS }.associateBy { it.name }

    val permissions by lazy {
        permissionsByName.values.sortedWith(
            compareBy(
                { it.name.take(permissionSuffixStart(it.name)) },
                {
                    !it.name
                        .drop(permissionSuffixStart(it.name) + 1)
                        .equals("read", ignoreCase = true)
                },
                { it.name.drop(permissionSuffixStart(it.name) + 1) },
                { it.name },
            ),
        )
    }

    val groups: List<ConnectorFirewallGroup>? by lazy {
        categories?.let { mapping ->
            val grouped = this.permissions.groupBy { mapping[it.name] }
            val ordered = displayOrder.distinct()
            val orderedSet = ordered.toSet()
            buildList {
                for (category in ordered) {
                    grouped[category]?.let { add(ConnectorFirewallGroup(category, it)) }
                }
                val other =
                    this@ConnectorPermissionCatalog.permissions.filter {
                        mapping[it.name] !in orderedSet
                    }
                if (other.isNotEmpty()) add(ConnectorFirewallGroup(null, other))
            }
        }
    }

    fun supports(permission: String): Boolean =
        permission == OTHER_CONNECTOR_ENDPOINTS || permission in permissionsByName

    fun description(permission: String): String? = permissionsByName[permission]?.description

    fun defaultPolicy(permission: String): ConnectorFirewallPolicy =
        if (permission == OTHER_CONNECTOR_ENDPOINTS) unknownPolicy
        else overrides[permission] ?: permissionDefault
}

private fun permissionSuffixStart(name: String): Int =
    name.lastIndexOf(':').takeIf { it > 0 }
        ?: name.lastIndexOf('_').takeIf { it > 0 }
        ?: name.length

internal data class ConnectorPermissionGrant(
    val policy: ConnectorFirewallPolicy,
    val expiresAt: Instant?,
) {
    val allowed: Boolean
        get() = policy == ConnectorFirewallPolicy.Allow

    fun isActive(now: Instant): Boolean = expiresAt == null || expiresAt > now
}

internal data class ConnectorFirewallRule(
    val policy: ConnectorFirewallPolicy,
    val expiresAt: Instant? = null,
    val choice: ConnectorFirewallChoice? = null,
)

internal data class ConnectorFirewallSavePlan(
    val replace: Boolean,
    val grants: Map<String, ConnectorFirewallChoice>,
)

internal data class ConnectorFirewallDraft(
    val edits: Map<String, ConnectorFirewallChoice> = emptyMap(),
    val resetPending: Boolean = false,
) {
    fun stage(permissions: List<String>, choice: ConnectorFirewallChoice): ConnectorFirewallDraft =
        copy(edits = edits + permissions.associateWith { choice })

    fun rule(
        catalog: ConnectorPermissionCatalog,
        confirmed: Map<String, ConnectorPermissionGrant>,
        permission: String,
        now: Instant,
    ): ConnectorFirewallRule {
        edits[permission]?.let {
            return ConnectorFirewallRule(it.policy, choice = it)
        }
        val grant = confirmed[permission]?.takeIf { !resetPending && it.isActive(now) }
        return ConnectorFirewallRule(
            grant?.policy ?: catalog.defaultPolicy(permission),
            grant?.expiresAt,
        )
    }

    fun canReset(
        catalog: ConnectorPermissionCatalog,
        confirmed: Map<String, ConnectorPermissionGrant>,
        now: Instant,
    ): Boolean =
        !resetPending && confirmed.values.any { it.isActive(now) } ||
            edits.any { (permission, choice) ->
                catalog.supports(permission) &&
                    !choice.matches(catalog.defaultPolicy(permission), null)
            }

    fun prune(
        catalog: ConnectorPermissionCatalog,
        confirmed: Map<String, ConnectorPermissionGrant>,
        now: Instant,
    ): ConnectorFirewallDraft {
        val active = confirmed.filterValues { it.isActive(now) }
        val normalized = copy(edits = effectiveChanges(catalog, active))
        return if (normalized.savePlan(catalog, active) == null) ConnectorFirewallDraft()
        else normalized
    }

    fun savePlan(
        catalog: ConnectorPermissionCatalog,
        confirmed: Map<String, ConnectorPermissionGrant>,
        now: Instant,
    ): ConnectorFirewallSavePlan? = savePlan(catalog, confirmed.filterValues { it.isActive(now) })

    private fun savePlan(
        catalog: ConnectorPermissionCatalog,
        active: Map<String, ConnectorPermissionGrant>,
    ): ConnectorFirewallSavePlan? {
        val changes = effectiveChanges(catalog, active)
        if (!resetPending) {
            return changes.takeIf { it.isNotEmpty() }?.let { ConnectorFirewallSavePlan(false, it) }
        }
        val sameGrants =
            active.keys == changes.keys &&
                changes.all { (permission, choice) ->
                    val grant = active.getValue(permission)
                    choice.matches(grant.policy, grant.expiresAt)
                }
        return if (sameGrants) null else ConnectorFirewallSavePlan(true, changes)
    }

    private fun effectiveChanges(
        catalog: ConnectorPermissionCatalog,
        active: Map<String, ConnectorPermissionGrant>,
    ): Map<String, ConnectorFirewallChoice> = edits.filter { (permission, choice) ->
        if (!catalog.supports(permission)) return@filter false
        val grant = active[permission].takeUnless { resetPending }
        !choice.matches(grant?.policy ?: catalog.defaultPolicy(permission), grant?.expiresAt)
    }
}

private fun ConnectorFirewallChoice.matches(
    policy: ConnectorFirewallPolicy,
    expiry: Instant?,
): Boolean =
    this.policy == policy &&
        (this == ConnectorFirewallChoice.Deny ||
            duration == PermissionDuration.Always && expiry == null)
