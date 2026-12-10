package ai.okou.android.connectors

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApproveConnectorAccountRequest
import ai.okou.android.api.generated.ApproveConnectorAccountRequestTargetVariant1
import ai.okou.android.api.generated.ApproveConnectorAccountRequestTargetVariant1Kind
import ai.okou.android.api.generated.ApproveConnectorAccountRequestTargetVariant2
import ai.okou.android.api.generated.ApproveConnectorAccountRequestTargetVariant2Kind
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
import ai.okou.android.api.generated.ConnectorPermissionGrants
import ai.okou.android.api.generated.ConnectorPermissionGrantsGrantsItemAction
import ai.okou.android.api.generated.ConnectorPermissionGrantsQueryVariant1
import ai.okou.android.api.generated.ConnectorPermissionGrantsQueryVariant1Kind
import ai.okou.android.api.generated.ConnectorPermissionGrantsTargetVariant1
import ai.okou.android.api.generated.ConnectorPermissionPatch
import ai.okou.android.api.generated.ConnectorPermissionPatchGrantsItemVariant1
import ai.okou.android.api.generated.ConnectorPermissionPatchGrantsItemVariant1Action
import ai.okou.android.api.generated.ConnectorPermissionPatchGrantsItemVariant1ExpiresIn
import ai.okou.android.api.generated.ConnectorPermissionPatchGrantsItemVariant2
import ai.okou.android.api.generated.ConnectorPermissionPatchGrantsItemVariant2Action
import ai.okou.android.api.generated.ConnectorPermissionPatchMode
import ai.okou.android.api.generated.ConnectorPermissionPatchTargetVariant1
import ai.okou.android.api.generated.ConnectorPermissionPatchTargetVariant1Kind
import ai.okou.android.api.generated.ConnectorPermissionsPermissions
import ai.okou.android.api.generated.connectorAccount
import ai.okou.android.api.generated.connectorAccountPolicies
import ai.okou.android.api.generated.connectorPermissionGrants
import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.chat.PermissionDuration
import java.util.Locale
import kotlin.time.Instant

internal data class MemberApprovalReview(val label: String, val enabled: Boolean)

internal data class ConnectorPermissionGrant(val allowed: Boolean, val expiresAt: Instant?)

internal class ConnectorPermissionReview(
    private val catalog: ConnectorPermissionsPermissions,
    val grants: Map<String, ConnectorPermissionGrant>,
) {
    val label: String
        get() = catalog.label

    val icon: ConnectorBrandIcon?
        get() = brandIcon(catalog.icon.url, catalog.icon.invertInDarkMode, catalog.icon.scale)

    fun supports(permission: String): Boolean =
        permission == "__unknown__" || catalog.permissions.any { it.name == permission }

    fun description(permission: String): String? =
        catalog.permissions.firstOrNull { it.name == permission }?.description

    fun defaultDecision(permission: String): Boolean? {
        val policy = catalog.defaultPolicy
        val rule =
            if (permission == "__unknown__") policy.unknownPolicy.name.lowercase(Locale.ROOT)
            else
                listOf("ask", "deny", "allow").firstOrNull {
                    policy.permissionOverrides?.get(it)?.contains(permission) == true
                } ?: policy.permissionDefault.name.lowercase(Locale.ROOT)
        return when (rule) {
            "allow" -> true
            "deny" -> false
            else -> null
        }
    }
}

internal class ConnectorConversationService(private val api: ApiClient) {
    suspend fun memberApproval(action: MemberApproval): MemberApprovalReview {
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
        val label = account.displayName ?: account.externalEmail ?: account.externalUsername
        return MemberApprovalReview(label ?: id, policy.enabled)
    }

    suspend fun approve(action: MemberApproval) {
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
        val result = api.write {
            approveConnectorAccount(it, action.connectionId, ApproveConnectorAccountRequest(target))
        }
        if (result.connectionId != action.connectionId || !result.enabled) {
            throw ApiFailure.IncompatibleResponse()
        }
    }

    suspend fun grants(slug: String): Map<String, ConnectorPermissionGrant> =
        api.read {
                connectorPermissionGrants(
                    it,
                    ConnectorPermissionGrantsQueryVariant1(
                        ConnectorPermissionGrantsQueryVariant1Kind.BUILTIN,
                        slug,
                    ),
                )
            }
            .grantsFor(slug)

    suspend fun permissionReview(slug: String): ConnectorPermissionReview {
        val metadata = api.read { connectorPermissions(it, slug) }.permissions
        if (metadata.connectorSlug != slug) throw ApiFailure.IncompatibleResponse()
        return ConnectorPermissionReview(metadata, grants(slug))
    }

    suspend fun patch(
        slug: String,
        permissions: List<String>,
        allow: Boolean,
        duration: PermissionDuration,
    ): Map<String, ConnectorPermissionGrant> {
        val expires =
            when (duration) {
                PermissionDuration.Hour ->
                    ConnectorPermissionPatchGrantsItemVariant1ExpiresIn.VALUE_1H
                PermissionDuration.Day ->
                    ConnectorPermissionPatchGrantsItemVariant1ExpiresIn.VALUE_24H
                PermissionDuration.Week ->
                    ConnectorPermissionPatchGrantsItemVariant1ExpiresIn.VALUE_7D
                PermissionDuration.Always ->
                    ConnectorPermissionPatchGrantsItemVariant1ExpiresIn.ALWAYS
            }
        return api.write {
                patchConnectorPermissionGrants(
                    it,
                    ConnectorPermissionPatch(
                        ConnectorPermissionPatchTargetVariant1(
                            ConnectorPermissionPatchTargetVariant1Kind.BUILTIN,
                            slug,
                        ),
                        ConnectorPermissionPatchMode.PATCH,
                        permissions.map { name ->
                            if (allow)
                                ConnectorPermissionPatchGrantsItemVariant1(
                                    name,
                                    ConnectorPermissionPatchGrantsItemVariant1Action.ALLOW,
                                    expires,
                                )
                            else
                                ConnectorPermissionPatchGrantsItemVariant2(
                                    name,
                                    ConnectorPermissionPatchGrantsItemVariant2Action.DENY,
                                )
                        },
                    ),
                )
            }
            .grantsFor(slug)
    }

    private fun ConnectorPermissionGrants.grantsFor(
        slug: String,
    ): Map<String, ConnectorPermissionGrant> {
        if ((target as? ConnectorPermissionGrantsTargetVariant1)?.connectorSlug != slug) {
            throw ApiFailure.IncompatibleResponse()
        }
        // Reads and writes return the server's active permission snapshot.
        return grants.associate { grant ->
            val expiry =
                grant.expiresAt?.let {
                    runCatching { Instant.parse(it) }
                        .getOrElse {
                            throw ApiFailure.IncompatibleResponse()
                        }
                }
            grant.permission to
                ConnectorPermissionGrant(
                    grant.action == ConnectorPermissionGrantsGrantsItemAction.ALLOW,
                    expiry,
                )
        }
    }
}
