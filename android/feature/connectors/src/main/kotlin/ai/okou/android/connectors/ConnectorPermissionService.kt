package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.connectors.ConnectorPermissionGrants
import ai.okou.android.api.generated.connectors.ConnectorPermissionGrantsGrantsItemAction
import ai.okou.android.api.generated.connectors.ConnectorPermissionGrantsQueryVariant1
import ai.okou.android.api.generated.connectors.ConnectorPermissionGrantsQueryVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorPermissionGrantsTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatch
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatchGrantsItemVariant1
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatchGrantsItemVariant1Action
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatchGrantsItemVariant1ExpiresIn
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatchGrantsItemVariant2
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatchGrantsItemVariant2Action
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatchMode
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatchTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorPermissionPatchTargetVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorPermissionsPermissionsDefaultPolicyPermissionDefault
import ai.okou.android.api.generated.connectors.ConnectorPermissionsPermissionsDefaultPolicyUnknownPolicy
import ai.okou.android.api.generated.connectors.ConnectorsApi
import ai.okou.android.api.generated.connectors.connectorPermissionGrants
import kotlin.time.Instant

internal class ConnectorPermissionService(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<ConnectorsApi>,
    private val reverify: suspend () -> Unit,
    val directory: ConnectorDirectory,
) {
    suspend fun catalog(slug: String): ConnectorPermissionCatalog {
        val result = transport.read(service) { connectorPermissions(it, slug) }.permissions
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
            supportsUnknownEndpoints = result.supportsUnknownEndpoints != false,
        )
    }

    suspend fun grants(slug: String): Map<String, ConnectorPermissionGrant> =
        directory.grants(slug) ?: liveGrants(slug)

    suspend fun liveGrants(slug: String): Map<String, ConnectorPermissionGrant> =
        transport
            .read(service) {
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
        slug: String,
        plan: ConnectorFirewallSavePlan,
        beforeWrite: () -> Unit = {},
    ): Map<String, ConnectorPermissionGrant> {
        if (plan.replace || plan.grants.values.any { it != ConnectorFirewallChoice.Deny }) {
            reverify()
        }
        return transport
            .write(service) {
                beforeWrite()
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
                    ),
                )
            }
            .also { directory.invalidate() }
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
