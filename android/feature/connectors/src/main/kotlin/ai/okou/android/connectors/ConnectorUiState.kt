package ai.okou.android.connectors

import java.util.Locale
import kotlin.time.Instant

internal const val CONNECTOR_ACCOUNT_NAME_LIMIT = 255
const val CONNECTOR_EXTERNAL_CODE_LIMIT = 4096

data class ConnectorBrowseFilter(val keyword: String?, val category: String?) {
    companion object {
        fun of(query: String, category: String?): ConnectorBrowseFilter? =
            when {
                category != null -> ConnectorBrowseFilter(null, category)
                query.isNotBlank() ->
                    ConnectorBrowseFilter(query.trim().lowercase(Locale.ROOT), null)
                else -> null
            }
    }
}

data class ConnectorMatches(
    val filter: ConnectorBrowseFilter,
    val entries: ConnectorRead<ConnectorBrowse> = ConnectorRead(),
)

enum class ConnectorProblem {
    Failed,
    Network,
    ConnectorUnavailable,
    BrowserUnavailable,
    AuthorizationIncomplete,
    DeviceAuthorizationDenied,
    DeviceCodeExpired,
    DeviceAuthorizationFailed,
    AuthorizationUnconfirmed,
    VerificationPending,
    VerificationNetwork,
    AutomaticOAuthAuthenticationResponseInvalid,
    AutomaticOAuthDiscoveryInvalid,
    AutomaticOAuthAuthorizationUnsupported,
    AutomaticOAuthClientRegistrationUnavailable,
    AutomaticOAuthClientRegistrationRejected,
    AutomaticOAuthClientRegistrationInvalid,
    AutomaticOAuthClientRegistrationConflict,
    AutomaticOAuthUnsafeUrl,
    AutomaticOAuthProviderUnavailable,
    AutomaticOAuthBindingChanged,
}

internal val ConnectorProblem.isError: Boolean
    get() =
        when (this) {
            ConnectorProblem.AuthorizationIncomplete,
            ConnectorProblem.AuthorizationUnconfirmed,
            ConnectorProblem.VerificationPending,
            ConnectorProblem.VerificationNetwork -> false
            ConnectorProblem.Failed,
            ConnectorProblem.Network,
            ConnectorProblem.ConnectorUnavailable,
            ConnectorProblem.BrowserUnavailable,
            ConnectorProblem.DeviceAuthorizationDenied,
            ConnectorProblem.DeviceCodeExpired,
            ConnectorProblem.DeviceAuthorizationFailed,
            ConnectorProblem.AutomaticOAuthAuthenticationResponseInvalid,
            ConnectorProblem.AutomaticOAuthDiscoveryInvalid,
            ConnectorProblem.AutomaticOAuthAuthorizationUnsupported,
            ConnectorProblem.AutomaticOAuthClientRegistrationUnavailable,
            ConnectorProblem.AutomaticOAuthClientRegistrationRejected,
            ConnectorProblem.AutomaticOAuthClientRegistrationInvalid,
            ConnectorProblem.AutomaticOAuthClientRegistrationConflict,
            ConnectorProblem.AutomaticOAuthUnsafeUrl,
            ConnectorProblem.AutomaticOAuthProviderUnavailable,
            ConnectorProblem.AutomaticOAuthBindingChanged -> true
        }

enum class ConnectorResult {
    Authorized,
    Renamed,
    Disconnected,
    CustomShared,
    CustomDeleted,
}

/** Remaining work that does not require showing the authorization form again. */
internal enum class PendingVerification {
    AwaitProvider,
    CheckAuthorization,
    CheckExternalReceipt,
}

data class ConnectorAction(
    val target: ConnectorAccountTarget,
    val busy: Boolean = false,
    val authorization: ConnectorAuthorization? = null,
    val browserOpened: Boolean = false,
    val googleNativeLaunched: Boolean = false,
    val problem: ConnectorProblem? = null,
    val result: ConnectorResult? = null,
    val startsAuthorization: Boolean = false,
    val addedAccount: Boolean = false,
) {
    val reconciling: Boolean
        get() = authorization is ConnectorAuthorization.Receipt

    internal val pendingVerification: PendingVerification?
        get() =
            when (authorization) {
                is ConnectorAuthorization.Browser,
                is ConnectorAuthorization.StravaNative ->
                    PendingVerification.CheckAuthorization.takeIf { browserOpened }
                is ConnectorAuthorization.Receipt,
                is ConnectorAuthorization.DeviceVerification,
                is ConnectorAuthorization.GoogleNativeVerification ->
                    PendingVerification.CheckAuthorization
                is ConnectorAuthorization.External ->
                    PendingVerification.CheckExternalReceipt.takeIf { awaitingExternalReceipt }
                is ConnectorAuthorization.Device ->
                    PendingVerification.AwaitProvider.takeIf { browserOpened }
                is ConnectorAuthorization.GoogleNative ->
                    PendingVerification.AwaitProvider.takeIf { googleNativeLaunched }
                null -> null
            }

    val blocksOtherActions: Boolean
        get() = busy || authorization != null

    val awaitingExternalReceipt: Boolean
        get() =
            authorization is ConnectorAuthorization.External &&
                (problem == ConnectorProblem.VerificationPending ||
                    problem == ConnectorProblem.VerificationNetwork)
}

sealed interface ConnectorImpact {
    val accountId: String

    data class Checking(override val accountId: String) : ConnectorImpact

    data class Failed(override val accountId: String, val failure: ConnectorReadFailure) :
        ConnectorImpact

    data class Confirmed(override val accountId: String, val count: Long) : ConnectorImpact
}

internal class PendingOAuthWrite(
    val baseline: CustomConnectorDefinition,
    val input: CustomConnectorWriteInput,
)

@ConsistentCopyVisibility
data class CustomConnectorEditorState
internal constructor(
    val session: CustomConnectorEditorSession,
    val saving: Boolean = false,
    val problem: CustomConnectorSaveProblem? = null,
    internal val pendingOAuthWrite: PendingOAuthWrite? = null,
    val iconLoading: Boolean = false,
    val iconError: CustomConnectorIconError? = null,
) {
    val oauthConfirmPending: Boolean
        get() = pendingOAuthWrite != null

    internal val editAccessLost: Boolean
        get() =
            session.baseline?.canEdit == false || problem == CustomConnectorSaveProblem.Unavailable

    internal val statusIsError: Boolean
        get() =
            when (problem) {
                CustomConnectorSaveProblem.Forbidden -> true
                CustomConnectorSaveProblem.Network,
                CustomConnectorSaveProblem.Failed -> !editAccessLost
                else -> false
            }

    val canExitWithoutConfirmation: Boolean
        get() = !saving && !session.isDirty
}

enum class ConnectorPermissionSave {
    Idle,
    Saving,
    Failed,
    CatalogChanged,
}

enum class ConnectorPermissionAccess {
    Pending,
    Editable,
    Unconnected,
    Denied,
}

// A rename or loss of ownership ends the review, even if the original values return.
class CustomConnectorDeleteTarget internal constructor(val id: String, val displayName: String)

data class ConnectorUiState(
    val browse: ConnectorRead<ConnectorBrowse> = ConnectorRead(),
    val connected: ConnectorRead<Map<ConnectorTarget, ConnectedService>> = ConnectorRead(),
    val customConnectors: ConnectorRead<List<CustomConnectorDefinition>> = ConnectorRead(),
    val matches: ConnectorMatches? = null,
    val target: ConnectorTarget? = null,
    val selectedPreview: ConnectorEntry? = null,
    val detail: ConnectorRead<ConnectorServiceDetail> = ConnectorRead(),
    val accounts: ConnectorRead<List<ConnectorSavedAccount>> = ConnectorRead(),
    val cachedAccounts: ConnectorRead<List<ConnectorSavedAccount>>? = null,
    val permissions: ConnectorRead<ConnectorPermissionCatalog> = ConnectorRead(),
    val permissionGrants: ConnectorRead<Map<String, ConnectorPermissionGrant>> = ConnectorRead(),
    val permissionDraft: ConnectorFirewallDraft = ConnectorFirewallDraft(),
    val permissionSave: ConnectorPermissionSave = ConnectorPermissionSave.Idle,
    val permissionsOpen: Boolean = false,
    val impact: ConnectorImpact? = null,
    val action: ConnectorAction? = null,
    val customEditor: CustomConnectorEditorState? = null,
    val createdCustomConnector: CustomConnectorDefinition? = null,
    internal val deleteTarget: CustomConnectorDeleteTarget? = null,
    // Losing access removes a service from the overview without confirming an empty account list.
    internal val unavailableAccountTargets: Set<ConnectorTarget> = emptySet(),
) {
    val slug: String?
        get() = (target as? ConnectorTarget.Builtin)?.slug

    val userCustomConnectors: List<CustomConnectorDefinition>?
        get() = customConnectors.data?.filterNot(CustomConnectorDefinition::integrationManaged)

    val userCustomByTarget: Map<ConnectorTarget.Custom, CustomConnectorDefinition>?
        get() = userCustomConnectors?.associateBy { it.target }

    internal val customDefinition: CustomConnectorDefinition?
        get() {
            val selected = target as? ConnectorTarget.Custom ?: return null
            return detail.data?.customDefinition
                ?: customConnectors.data?.lastOrNull {
                    !it.integrationManaged && it.target == selected
                }
        }

    val visibleConnected: Map<ConnectorTarget, ConnectedService>?
        get() {
            val raw = connected.data ?: return null
            val customByTarget = userCustomByTarget
            return buildMap {
                for ((key, service) in raw) {
                    when (key) {
                        is ConnectorTarget.Builtin -> put(key, service)
                        is ConnectorTarget.Custom -> {
                            val definition = customByTarget?.get(key) ?: continue
                            put(key, service.copy(entry = definition.toConnectorEntry()))
                        }
                    }
                }
            }
        }

    val canChangeAccounts: Boolean
        get() =
            accounts.data != null &&
                action?.blocksOtherActions != true &&
                customEditor?.saving != true

    val canChangeDefinition: Boolean
        get() = action?.blocksOtherActions != true && customEditor?.saving != true

    internal val canReadPermissionCatalog: Boolean
        get() =
            target is ConnectorTarget.Builtin &&
                detail.failure != ConnectorReadFailure.Unavailable &&
                detail.data?.hasPermissions != false

    // An overview denial applies until the open service has its own result or active read.
    internal val selectedAccountFailure: ConnectorReadFailure?
        get() =
            accounts.failure
                ?: connected.failure?.takeIf {
                    it == ConnectorReadFailure.Unavailable &&
                        accounts.data == null &&
                        accounts.startedAt == null
                }

    val permissionAccess: ConnectorPermissionAccess
        get() {
            if (
                !canReadPermissionCatalog ||
                    permissionGrants.failure == ConnectorReadFailure.Unavailable
            ) {
                return ConnectorPermissionAccess.Denied
            }
            val content = selectedAccountContent
            return when {
                content == null ->
                    if (selectedAccountFailure == ConnectorReadFailure.Unavailable)
                        ConnectorPermissionAccess.Denied
                    else ConnectorPermissionAccess.Pending
                content.isEmpty() -> ConnectorPermissionAccess.Unconnected
                else -> ConnectorPermissionAccess.Editable
            }
        }

    val canEditPermissions: Boolean
        get() = permissionAccess == ConnectorPermissionAccess.Editable

    val confirmedPermissionGrants: Map<String, ConnectorPermissionGrant>?
        get() = permissionGrants.data?.takeIf { permissionGrants.confirmedAt != null }

    fun permissionSavePlan(now: Instant): ConnectorFirewallSavePlan? {
        if (
            !canEditPermissions ||
                permissionGrants.data == null ||
                (permissionDraft.edits.isEmpty() && !permissionDraft.resetPending)
        ) {
            return null
        }
        val catalog = permissions.data ?: return null
        return permissionDraft.savePlan(catalog, confirmedPermissionGrants, now)
    }

    val selectedAccountContent: List<ConnectorSavedAccount>?
        get() {
            val selected = target ?: return null
            accounts.data?.let {
                return it
            }
            if (
                accounts.failure == ConnectorReadFailure.Unavailable ||
                    connected.failure == ConnectorReadFailure.Unavailable
            )
                return null
            val overview = connected.data
            overview?.get(selected)?.accounts?.let {
                return it
            }
            val cached = cachedAccounts?.data ?: return null
            if (overview == null) return cached
            // The saved built-in directory cannot confirm that a custom service is empty.
            if (selected is ConnectorTarget.Custom && connected.confirmedAt == null) return cached
            return emptyList()
        }

    fun accountsFor(target: ConnectorTarget): List<ConnectorSavedAccount> =
        if (this.target == target) selectedAccountContent.orEmpty()
        else connected.data?.get(target)?.accounts.orEmpty()

    fun accountsFor(slug: String): List<ConnectorSavedAccount> =
        accountsFor(ConnectorTarget.Builtin(slug))
}

internal fun ConnectorUiState.builtinCatalogEntry(
    target: ConnectorTarget.Builtin,
    filter: ConnectorBrowseFilter?,
): ConnectorEntry? {
    val filtered = matches?.takeIf { it.filter == filter }?.entries?.data
    return filtered?.entries?.find { it.target == target }
        ?: browse.data?.entries?.find { it.target == target }
}

internal fun ConnectorUiState.currentAccount(id: String): ConnectorAccountTarget? {
    val selected = target ?: return null
    return if (accounts.data.orEmpty().any { it.id == id }) ConnectorAccountTarget(selected, id)
    else null
}

internal data class ServiceReadSnapshot(
    val detail: ConnectorRead<ConnectorServiceDetail>,
    val accounts: ConnectorRead<List<ConnectorSavedAccount>>,
    val permissions: ConnectorRead<ConnectorPermissionCatalog>,
    val permissionGrants: ConnectorRead<Map<String, ConnectorPermissionGrant>>,
)

data class ConnectorRealtimeInvalidation(
    val targets: Set<ConnectorTarget> = emptySet(),
    val accountAccessChanged: Boolean = false,
    val resync: Boolean = false,
)

internal fun recommendedConnectors(entries: List<ConnectorEntry>): List<ConnectorEntry> =
    entries
        .asSequence()
        .filter { it.rank != null }
        .groupBy { it.category }
        .values
        .filter { it.size >= 4 }
        .mapNotNull {
            it.minWithOrNull(compareBy({ entry -> entry.rank }, { entry -> entry.name }))
        }
        .sortedWith(compareBy({ it.rank }, { it.name }))
        .take(6)
