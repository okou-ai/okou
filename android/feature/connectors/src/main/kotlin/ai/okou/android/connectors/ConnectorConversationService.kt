package ai.okou.android.connectors

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApproveConnectorAccountRequest
import ai.okou.android.api.generated.ApproveConnectorAccountRequestTargetVariant1
import ai.okou.android.api.generated.ApproveConnectorAccountRequestTargetVariant1Kind
import ai.okou.android.api.generated.ApproveConnectorAccountRequestTargetVariant2
import ai.okou.android.api.generated.ApproveConnectorAccountRequestTargetVariant2Kind
import ai.okou.android.api.generated.ConnectorAccountConnectionStatus
import ai.okou.android.api.generated.ConnectorAccountPoliciesQueryVariant1
import ai.okou.android.api.generated.ConnectorAccountPoliciesQueryVariant1Kind
import ai.okou.android.api.generated.ConnectorAccountPoliciesQueryVariant2
import ai.okou.android.api.generated.ConnectorAccountPoliciesQueryVariant2Kind
import ai.okou.android.api.generated.ConnectorAccountQueryVariant1
import ai.okou.android.api.generated.ConnectorAccountQueryVariant1Kind
import ai.okou.android.api.generated.ConnectorAccountQueryVariant2
import ai.okou.android.api.generated.ConnectorAccountQueryVariant2Kind
import ai.okou.android.api.generated.ConnectorAccountTargetVariant1
import ai.okou.android.api.generated.ConnectorAccountTargetVariant2
import ai.okou.android.api.generated.connectorAccount
import ai.okou.android.api.generated.connectorAccountPolicies

data class ConnectorMemberApprovalTarget(
    val connector: String,
    val custom: Boolean,
    val connectionId: String,
)

data class MemberApprovalReview(
    val label: String,
    val identity: String?,
    val reconnectRequired: Boolean,
    val enabled: Boolean,
)

class ConnectorPermissionReview(
    private val catalog: ConnectorPermissionCatalog,
    val grants: Map<String, ConnectorPermissionGrant>,
) {
    val toolRevision: String?
        get() = catalog.toolRevision

    val label: String
        get() = catalog.label

    val icon: ConnectorBrandIcon?
        get() = catalog.icon

    fun supports(permission: String): Boolean = catalog.supports(permission)

    fun description(permission: String): String? = catalog.description(permission)

    fun defaultDecision(permission: String): Boolean? =
        when (catalog.defaultPolicy(permission)) {
            ConnectorFirewallPolicy.Allow -> true
            ConnectorFirewallPolicy.Deny -> false
            ConnectorFirewallPolicy.Ask -> null
        }
}

class ConnectorConversationService
internal constructor(
    private val api: ApiClient,
    private val firewall: ConnectorPermissionService,
) {
    suspend fun memberApproval(action: ConnectorMemberApprovalTarget): MemberApprovalReview {
        val id = action.connectionId
        val connector = action.connector
        val account = api.read {
            val query =
                if (action.custom)
                    ConnectorAccountQueryVariant2(
                        ConnectorAccountQueryVariant2Kind.CUSTOM,
                        connector,
                    )
                else
                    ConnectorAccountQueryVariant1(
                        ConnectorAccountQueryVariant1Kind.BUILTIN,
                        connector,
                    )
            connectorAccount(it, id, query)
        }
        val belongsToTarget =
            when (val target = account.target) {
                is ConnectorAccountTargetVariant1 ->
                    !action.custom && target.connectorSlug == connector
                is ConnectorAccountTargetVariant2 ->
                    action.custom && target.customConnectorId == connector
            }
        if (account.id != id || !belongsToTarget) throw ApiFailure.IncompatibleResponse()
        val policies = api.read {
            val query =
                if (action.custom)
                    ConnectorAccountPoliciesQueryVariant2(
                        ConnectorAccountPoliciesQueryVariant2Kind.CUSTOM,
                        connector,
                    )
                else
                    ConnectorAccountPoliciesQueryVariant1(
                        ConnectorAccountPoliciesQueryVariant1Kind.BUILTIN,
                        connector,
                    )
            connectorAccountPolicies(it, query)
        }
        val policy =
            policies.singleOrNull { it.connectionId == id }
                ?: throw ApiFailure.IncompatibleResponse()
        val identities =
            listOfNotNull(account.externalEmail, account.externalUsername)
                .filter(String::isNotBlank)
        val label =
            account.displayName?.takeIf(String::isNotBlank) ?: identities.firstOrNull() ?: id
        return MemberApprovalReview(
            label,
            identities.firstOrNull { it != label },
            reconnectRequired =
                account.connectionStatus == ConnectorAccountConnectionStatus.RECONNECT_REQUIRED,
            enabled = policy.enabled,
        )
    }

    suspend fun customConnectorBranding(id: String): CustomConnectorBranding? =
        api.read { customConnectors(it) }
            .connectors
            .firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?.let { CustomConnectorBranding(it.id, it.displayName, it.iconDataUrl) }

    suspend fun approve(action: ConnectorMemberApprovalTarget) {
        val target =
            if (action.custom)
                ApproveConnectorAccountRequestTargetVariant2(
                    ApproveConnectorAccountRequestTargetVariant2Kind.CUSTOM,
                    action.connector,
                )
            else
                ApproveConnectorAccountRequestTargetVariant1(
                    ApproveConnectorAccountRequestTargetVariant1Kind.BUILTIN,
                    action.connector,
                )
        api.reverify()
        val result = api.write {
            approveConnectorAccount(it, action.connectionId, ApproveConnectorAccountRequest(target))
        }
        if (result.connectionId != action.connectionId || !result.enabled) {
            throw ApiFailure.IncompatibleResponse()
        }
    }

    suspend fun grants(slug: String): Map<String, ConnectorPermissionGrant> =
        firewall.grants(slug).rules

    suspend fun permissionReview(slug: String): ConnectorPermissionReview? =
        try {
            val catalog = firewall.catalog(slug)
            val snapshot = firewall.grants(slug)
            if (catalog.toolRevision != snapshot.toolRevision)
                throw ApiFailure.IncompatibleResponse()
            ConnectorPermissionReview(catalog, snapshot.rules)
        } catch (error: ApiFailure.Http) {
            // An empty grant list can still use catalog defaults. A missing target cannot.
            if (error.status != 404) throw error
            null
        }

    suspend fun patch(
        slug: String,
        permissions: List<String>,
        allow: Boolean,
        duration: PermissionDuration,
        toolRevision: String? = null,
    ): Map<String, ConnectorPermissionGrant> {
        val choice =
            if (allow) ConnectorFirewallChoice.entries.single { it.duration == duration }
            else ConnectorFirewallChoice.Deny
        return firewall
            .save(
                slug,
                ConnectorFirewallSavePlan(
                    replace = false,
                    grants = permissions.associateWith { choice },
                    toolRevision = toolRevision,
                ),
            )
            .rules
    }
}
