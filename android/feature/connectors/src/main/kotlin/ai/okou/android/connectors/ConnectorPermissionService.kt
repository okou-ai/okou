package ai.okou.android.connectors

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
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
import ai.okou.android.api.generated.ConnectorPermissionPatchPermissionType
import ai.okou.android.api.generated.ConnectorPermissionPatchTargetVariant1
import ai.okou.android.api.generated.ConnectorPermissionPatchTargetVariant1Kind
import ai.okou.android.api.generated.ConnectorPermissionsPermissionsDefaultPolicyPermissionDefault
import ai.okou.android.api.generated.ConnectorPermissionsPermissionsDefaultPolicyUnknownPolicy
import ai.okou.android.api.generated.ConnectorPermissionsPermissionsPermissionType
import ai.okou.android.api.generated.connectorPermissionGrants
import kotlin.time.Instant

internal class ConnectorPermissionService(private val api: ApiClient) {
    suspend fun catalog(slug: String): ConnectorPermissionCatalog {
        val result = api.read { connectorPermissions(it, slug) }.permissions
        if (result.connectorSlug != slug) throw ApiFailure.IncompatibleResponse()
        val policy = result.defaultPolicy
        val overrides = buildMap {
            for ((rule, key) in overridePriority) {
                for (permission in policy.permissionOverrides?.get(key).orEmpty()) {
                    put(permission, rule)
                }
            }
        }
        return ConnectorPermissionCatalog(
            label = result.label,
            icon = brandIcon(result.icon.url, result.icon.invertInDarkMode, result.icon.scale),
            permissions = result.permissions.map { ConnectorPermission(it.name, it.description) },
            categories = result.categories?.categories,
            displayOrder = result.categories?.displayOrder.orEmpty(),
            permissionDefault =
                when (policy.permissionDefault) {
                    ConnectorPermissionsPermissionsDefaultPolicyPermissionDefault.ALLOW ->
                        ConnectorFirewallPolicy.Allow
                    ConnectorPermissionsPermissionsDefaultPolicyPermissionDefault.DENY ->
                        ConnectorFirewallPolicy.Deny
                    ConnectorPermissionsPermissionsDefaultPolicyPermissionDefault.ASK ->
                        ConnectorFirewallPolicy.Ask
                },
            unknownPolicy =
                when (policy.unknownPolicy) {
                    ConnectorPermissionsPermissionsDefaultPolicyUnknownPolicy.ALLOW ->
                        ConnectorFirewallPolicy.Allow
                    ConnectorPermissionsPermissionsDefaultPolicyUnknownPolicy.DENY ->
                        ConnectorFirewallPolicy.Deny
                    ConnectorPermissionsPermissionsDefaultPolicyUnknownPolicy.ASK ->
                        ConnectorFirewallPolicy.Ask
                },
            overrides = overrides,
            target =
                ConnectorPermissionTarget(
                    slug,
                    if (result.permissionType == ConnectorPermissionsPermissionsPermissionType.TOOL)
                        ConnectorPermissionScope.Tool
                    else ConnectorPermissionScope.Http,
                ),
        )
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
            .activeGrants(slug)

    suspend fun save(
        target: ConnectorPermissionTarget,
        plan: ConnectorFirewallSavePlan,
    ): Map<String, ConnectorPermissionGrant> {
        val slug = target.slug
        if (plan.replace || plan.grants.values.any { it != ConnectorFirewallChoice.Deny }) {
            api.reverify()
        }
        return api.write {
                patchConnectorPermissionGrants(
                    it,
                    ConnectorPermissionPatch(
                        ConnectorPermissionPatchTargetVariant1(
                            ConnectorPermissionPatchTargetVariant1Kind.BUILTIN,
                            slug,
                        ),
                        if (plan.replace) ConnectorPermissionPatchMode.REPLACE
                        else ConnectorPermissionPatchMode.PATCH,
                        plan.grants.map { (permission, choice) ->
                            when (choice) {
                                ConnectorFirewallChoice.Deny ->
                                    ConnectorPermissionPatchGrantsItemVariant2(
                                        permission,
                                        ConnectorPermissionPatchGrantsItemVariant2Action.DENY,
                                    )
                                else ->
                                    ConnectorPermissionPatchGrantsItemVariant1(
                                        permission,
                                        ConnectorPermissionPatchGrantsItemVariant1Action.ALLOW,
                                        checkNotNull(choice.duration).wireExpiry(),
                                    )
                            }
                        },
                        permissionType =
                            if (target.scope == ConnectorPermissionScope.Tool)
                                ConnectorPermissionPatchPermissionType.TOOL
                            else null,
                    ),
                )
            }
            .activeGrants(slug)
    }

    private fun ConnectorPermissionGrants.activeGrants(
        slug: String,
    ): Map<String, ConnectorPermissionGrant> {
        if ((target as? ConnectorPermissionGrantsTargetVariant1)?.connectorSlug != slug) {
            throw ApiFailure.IncompatibleResponse()
        }
        return grants.associate {
            val expiration =
                it.expiresAt?.let { value ->
                    try {
                        Instant.parse(value)
                    } catch (_: IllegalArgumentException) {
                        throw ApiFailure.IncompatibleResponse()
                    }
                }
            val policy =
                if (it.action == ConnectorPermissionGrantsGrantsItemAction.ALLOW)
                    ConnectorFirewallPolicy.Allow
                else ConnectorFirewallPolicy.Deny
            it.permission to ConnectorPermissionGrant(policy, expiration)
        }
    }
}

private val overridePriority =
    listOf(
        ConnectorFirewallPolicy.Allow to "allow",
        ConnectorFirewallPolicy.Deny to "deny",
        ConnectorFirewallPolicy.Ask to "ask",
    )

private fun PermissionDuration.wireExpiry() =
    when (this) {
        PermissionDuration.Hour -> ConnectorPermissionPatchGrantsItemVariant1ExpiresIn.VALUE_1H
        PermissionDuration.Day -> ConnectorPermissionPatchGrantsItemVariant1ExpiresIn.VALUE_24H
        PermissionDuration.Week -> ConnectorPermissionPatchGrantsItemVariant1ExpiresIn.VALUE_7D
        PermissionDuration.Always -> ConnectorPermissionPatchGrantsItemVariant1ExpiresIn.ALWAYS
    }
