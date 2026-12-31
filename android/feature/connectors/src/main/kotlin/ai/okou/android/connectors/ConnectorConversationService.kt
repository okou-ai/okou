package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.connectors.ApproveConnectorAccountRequest
import ai.okou.android.api.generated.connectors.ApproveConnectorAccountRequestExpiresIn
import ai.okou.android.api.generated.connectors.ApproveConnectorAccountRequestTargetVariant1
import ai.okou.android.api.generated.connectors.ApproveConnectorAccountRequestTargetVariant1Kind
import ai.okou.android.api.generated.connectors.ApproveConnectorAccountRequestTargetVariant2
import ai.okou.android.api.generated.connectors.ApproveConnectorAccountRequestTargetVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountConnectionStatus
import ai.okou.android.api.generated.connectors.ConnectorAccountPoliciesQueryVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountPoliciesQueryVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountPoliciesQueryVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountPoliciesQueryVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountQueryVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountQueryVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountQueryVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountQueryVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorsApi
import ai.okou.android.api.generated.connectors.connectorAccount
import ai.okou.android.api.generated.connectors.connectorAccountPolicies
import kotlin.time.Instant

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
    val expiresAt: Instant? = null,
)

class ConnectorPermissionReview(
    private val catalog: ConnectorPermissionCatalog,
    val grants: Map<String, ConnectorPermissionGrant>,
    internal val fromDirectory: Boolean,
) {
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
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<ConnectorsApi>,
    private val firewall: ConnectorPermissionService,
    private val reverify: suspend () -> Unit,
) {
    suspend fun memberApproval(action: ConnectorMemberApprovalTarget): MemberApprovalReview {
        val id = action.connectionId
        val connector = action.connector
        val account =
            transport.read(service) {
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
        val policies =
            transport.read(service) {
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
                account.connectionStatus == ConnectorAccountConnectionStatus.RECONNECT_REQUIRED ||
                    account.scopeMismatch == true,
            enabled = policy.enabled,
            expiresAt = memberPolicy(policy.allowed, policy.enabled, policy.expiresAt).expiresAt,
        )
    }

    suspend fun customConnectorBranding(id: String): CustomConnectorBranding? =
        readCustomConnectorByIdOrNull(transport, service, id)?.let {
            CustomConnectorBranding(it.id, it.displayName, it.iconDataUrl)
        }

    suspend fun approve(
        action: ConnectorMemberApprovalTarget,
        duration: PermissionDuration = PermissionDuration.Hour,
        beforeWrite: () -> Unit = {},
    ): ConnectorMemberPolicy {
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
        reverify()
        val result =
            transport.write(service) {
                beforeWrite()
                approveConnectorAccount(
                    it,
                    action.connectionId,
                    ApproveConnectorAccountRequest(
                        target,
                        when (duration) {
                            PermissionDuration.Hour -> null
                            PermissionDuration.Day ->
                                ApproveConnectorAccountRequestExpiresIn.VALUE_24H
                            PermissionDuration.Week ->
                                ApproveConnectorAccountRequestExpiresIn.VALUE_7D
                            PermissionDuration.Always ->
                                ApproveConnectorAccountRequestExpiresIn.ALWAYS
                        },
                    ),
                )
            }
        if (result.connectionId != action.connectionId || !result.enabled) {
            throw ApiFailure.IncompatibleResponse()
        }
        if (!action.custom) firewall.directory.invalidate()
        return memberPolicy(result.allowed, result.enabled, result.expiresAt)
    }

    suspend fun grants(slug: String): Map<String, ConnectorPermissionGrant> = firewall.grants(slug)

    suspend fun permissionReview(slug: String, live: Boolean): ConnectorPermissionReview? =
        try {
            val catalog = firewall.catalog(slug)
            val local = if (live) null else firewall.directory.grants(slug)
            ConnectorPermissionReview(catalog, local ?: firewall.liveGrants(slug), local != null)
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
        beforeWrite: () -> Unit = {},
    ): Map<String, ConnectorPermissionGrant> {
        val choice =
            if (allow) ConnectorFirewallChoice.entries.single { it.duration == duration }
            else ConnectorFirewallChoice.Deny
        return firewall.save(
            slug,
            ConnectorFirewallSavePlan(
                replace = false,
                grants = permissions.associateWith { choice },
            ),
            beforeWrite,
        )
    }
}
