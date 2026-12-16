package ai.okou.android.connectors

import kotlin.time.Instant

const val OTHER_CONNECTOR_ENDPOINTS = "__unknown__"

enum class PermissionDuration(val wireValue: String) {
    Hour("1h"),
    Day("24h"),
    Week("7d"),
    Always("always"),
}

enum class ConnectorFirewallPolicy {
    Allow,
    Deny,
    Ask,
}

enum class ConnectorFirewallChoice(
    val policy: ConnectorFirewallPolicy,
    val duration: PermissionDuration? = null,
) {
    AllowAlways(ConnectorFirewallPolicy.Allow, PermissionDuration.Always),
    AllowHour(ConnectorFirewallPolicy.Allow, PermissionDuration.Hour),
    AllowDay(ConnectorFirewallPolicy.Allow, PermissionDuration.Day),
    AllowWeek(ConnectorFirewallPolicy.Allow, PermissionDuration.Week),
    Deny(ConnectorFirewallPolicy.Deny),
}

data class ConnectorFirewallGroup(
    val category: String?,
    val permissions: List<ConnectorPermission>,
)

enum class ConnectorPermissionScope {
    Http,
    Tool,
}

data class ConnectorPermissionTarget(
    val slug: String,
    val scope: ConnectorPermissionScope,
)

class ConnectorPermissionCatalog(
    val target: ConnectorPermissionTarget,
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
        if (permission == OTHER_CONNECTOR_ENDPOINTS) target.scope == ConnectorPermissionScope.Http
        else permission in permissionsByName

    fun needsRefresh(grants: Set<String>): Boolean =
        target.scope == ConnectorPermissionScope.Tool && grants.any { !supports(it) }

    fun description(permission: String): String? = permissionsByName[permission]?.description

    fun defaultPolicy(permission: String): ConnectorFirewallPolicy =
        if (permission == OTHER_CONNECTOR_ENDPOINTS) unknownPolicy
        else overrides[permission] ?: permissionDefault
}

private fun permissionSuffixStart(name: String): Int =
    name.lastIndexOf(':').takeIf { it > 0 }
        ?: name.lastIndexOf('_').takeIf { it > 0 }
        ?: name.length

data class ConnectorPermissionGrant(
    val policy: ConnectorFirewallPolicy,
    val expiresAt: Instant?,
) {
    val allowed: Boolean
        get() = policy == ConnectorFirewallPolicy.Allow

    fun isActive(now: Instant): Boolean = expiresAt == null || expiresAt > now
}

data class ConnectorFirewallRule(
    val policy: ConnectorFirewallPolicy,
    val expiresAt: Instant? = null,
    val choice: ConnectorFirewallChoice? = null,
)

data class ConnectorFirewallSavePlan(
    val replace: Boolean,
    val grants: Map<String, ConnectorFirewallChoice>,
)

data class ConnectorFirewallDraft(
    val target: ConnectorPermissionTarget? = null,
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
        confirmed: Map<String, ConnectorPermissionGrant>?,
        now: Instant,
    ): Boolean =
        !resetPending && (confirmed == null || confirmed.values.any { it.isActive(now) }) ||
            edits.any { (permission, choice) ->
                catalog.supports(permission) &&
                    !choice.matches(catalog.defaultPolicy(permission), null)
            }

    fun prune(
        catalog: ConnectorPermissionCatalog,
        confirmed: Map<String, ConnectorPermissionGrant>?,
        now: Instant,
    ): ConnectorFirewallDraft {
        val plan = savePlan(catalog, confirmed, now) ?: return ConnectorFirewallDraft()
        return copy(edits = plan.grants)
    }

    fun savePlan(
        catalog: ConnectorPermissionCatalog,
        confirmed: Map<String, ConnectorPermissionGrant>?,
        now: Instant,
    ): ConnectorFirewallSavePlan? {
        // A draft can outlive its catalog cache when the editor is reopened.
        if (target != catalog.target) return null
        val active = confirmed?.filterValues { it.isActive(now) }
        val baseline = if (resetPending) emptyMap() else active
        val changes = edits.filter { (permission, choice) ->
            if (!catalog.supports(permission)) return@filter false
            // An unknown baseline cannot prove that the user's choice is already in effect.
            if (baseline == null) return@filter true
            val grant = baseline[permission]
            !choice.matches(grant?.policy ?: catalog.defaultPolicy(permission), grant?.expiresAt)
        }
        if (!resetPending) {
            return changes.takeIf { it.isNotEmpty() }?.let { ConnectorFirewallSavePlan(false, it) }
        }
        val sameGrants =
            active != null &&
                active.keys == changes.keys &&
                changes.all { (permission, choice) ->
                    val grant = active.getValue(permission)
                    choice.matches(grant.policy, grant.expiresAt)
                }
        return if (sameGrants) null else ConnectorFirewallSavePlan(true, changes)
    }
}

private fun ConnectorFirewallChoice.matches(
    policy: ConnectorFirewallPolicy,
    expiry: Instant?,
): Boolean =
    this.policy == policy &&
        (this == ConnectorFirewallChoice.Deny ||
            duration == PermissionDuration.Always && expiry == null)
