package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.SyncFrontierStore
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.connectors.CompleteConnectorOauthRequest
import ai.okou.android.api.generated.connectors.ConnectorAccountConnectionStatus
import ai.okou.android.api.generated.connectors.ConnectorAccountImpactQueryVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountImpactQueryVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountImpactQueryVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountImpactQueryVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectQuery
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectQueryIncludeSetup
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionRequest
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionRequestSelectionsItem
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionRequestSelectionsItemTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionRequestSelectionsItemTargetVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionRequestSelectionsItemTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionRequestSelectionsItemTargetVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionResultsItemVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionResultsItemVariant1ConnectionStatus
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionResultsItemVariant1ReconnectReason
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionResultsItemVariant1TargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountInspectionResultsItemVariant1TargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountPoliciesQueryVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountPoliciesQueryVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountPolicyRequest
import ai.okou.android.api.generated.connectors.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.api.generated.connectors.ConnectorAccountPolicyRequestTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountPolicyRequestTargetVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountPolicyRequestTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountPolicyRequestTargetVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountQueryVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountQueryVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountQueryVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountQueryVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountRenameRequest
import ai.okou.android.api.generated.connectors.ConnectorAccountRenameRequestTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountRenameRequestTargetVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountRenameRequestTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountRenameRequestTargetVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetRequest
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetRequestTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetRequestTargetVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetRequestTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetRequestTargetVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountsConnectionsItemConnectionStatus
import ai.okou.android.api.generated.connectors.ConnectorAccountsConnectionsItemReconnectReason
import ai.okou.android.api.generated.connectors.ConnectorAccountsConnectionsItemTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountsConnectionsItemTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountsDefaultConnectionConnectionStatus
import ai.okou.android.api.generated.connectors.ConnectorAccountsDefaultConnectionTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountsDefaultConnectionTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountsQueryVariant1
import ai.okou.android.api.generated.connectors.ConnectorAccountsQueryVariant1IncludeScopeMismatch
import ai.okou.android.api.generated.connectors.ConnectorAccountsQueryVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorAccountsQueryVariant2
import ai.okou.android.api.generated.connectors.ConnectorAccountsQueryVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorAutomaticStartRequest
import ai.okou.android.api.generated.connectors.ConnectorAutomaticStartRequestAccountVariant1
import ai.okou.android.api.generated.connectors.ConnectorAutomaticStartRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.ConnectorAutomaticStartRequestAccountVariant2
import ai.okou.android.api.generated.connectors.ConnectorAutomaticStartRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.ConnectorAutomaticStartRequestNativeCallback
import ai.okou.android.api.generated.connectors.ConnectorAutomaticStartVariant1
import ai.okou.android.api.generated.connectors.ConnectorAutomaticStartVariant2
import ai.okou.android.api.generated.connectors.ConnectorDetailConnectorAuthMethodsItem
import ai.okou.android.api.generated.connectors.ConnectorDetailConnectorAuthMethodsItemGrantKind
import ai.okou.android.api.generated.connectors.ConnectorDetailConnectorAuthMethodsItemManualFieldsItemInputType
import ai.okou.android.api.generated.connectors.ConnectorDevicePollRequest
import ai.okou.android.api.generated.connectors.ConnectorDevicePollVariant1
import ai.okou.android.api.generated.connectors.ConnectorDevicePollVariant2
import ai.okou.android.api.generated.connectors.ConnectorDevicePollVariant3
import ai.okou.android.api.generated.connectors.ConnectorDevicePollVariant4
import ai.okou.android.api.generated.connectors.ConnectorDevicePollVariant5
import ai.okou.android.api.generated.connectors.ConnectorDeviceStartRequest
import ai.okou.android.api.generated.connectors.ConnectorDeviceStartRequestAccountVariant1
import ai.okou.android.api.generated.connectors.ConnectorDeviceStartRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.ConnectorDeviceStartRequestAccountVariant2
import ai.okou.android.api.generated.connectors.ConnectorDeviceStartRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.ConnectorDiscoveryConnectorsItem
import ai.okou.android.api.generated.connectors.ConnectorExternalCompleteRequest
import ai.okou.android.api.generated.connectors.ConnectorExternalStartRequest
import ai.okou.android.api.generated.connectors.ConnectorExternalStartRequestAccountVariant1
import ai.okou.android.api.generated.connectors.ConnectorExternalStartRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.ConnectorExternalStartRequestAccountVariant2
import ai.okou.android.api.generated.connectors.ConnectorExternalStartRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.ConnectorManualRequest
import ai.okou.android.api.generated.connectors.ConnectorManualRequestAccountVariant1
import ai.okou.android.api.generated.connectors.ConnectorManualRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.ConnectorManualRequestAccountVariant2
import ai.okou.android.api.generated.connectors.ConnectorManualRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.ConnectorNoAuthRequest
import ai.okou.android.api.generated.connectors.ConnectorNoAuthRequestAccountVariant1
import ai.okou.android.api.generated.connectors.ConnectorNoAuthRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.ConnectorNoAuthRequestAccountVariant2
import ai.okou.android.api.generated.connectors.ConnectorNoAuthRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.ConnectorOauthCallbackVariant1
import ai.okou.android.api.generated.connectors.ConnectorOauthCallbackVariant2
import ai.okou.android.api.generated.connectors.ConnectorOauthCompletionQueryVariant1
import ai.okou.android.api.generated.connectors.ConnectorOauthCompletionQueryVariant1Kind
import ai.okou.android.api.generated.connectors.ConnectorOauthCompletionQueryVariant2
import ai.okou.android.api.generated.connectors.ConnectorOauthCompletionQueryVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorOauthStart
import ai.okou.android.api.generated.connectors.ConnectorOauthStartNativeAppAuthorizationVariant1
import ai.okou.android.api.generated.connectors.ConnectorOauthStartNativeAppAuthorizationVariant1Provider
import ai.okou.android.api.generated.connectors.ConnectorOauthStartNativeAppAuthorizationVariant2
import ai.okou.android.api.generated.connectors.ConnectorOauthStartRequest
import ai.okou.android.api.generated.connectors.ConnectorOauthStartRequestAccountVariant1
import ai.okou.android.api.generated.connectors.ConnectorOauthStartRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.ConnectorOauthStartRequestAccountVariant2
import ai.okou.android.api.generated.connectors.ConnectorOauthStartRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.ConnectorOauthStartRequestNativeAppAuthorization
import ai.okou.android.api.generated.connectors.ConnectorOauthStartRequestNativeCallback
import ai.okou.android.api.generated.connectors.ConnectorOpenIdStartRequest
import ai.okou.android.api.generated.connectors.ConnectorOpenIdStartRequestAccountVariant1
import ai.okou.android.api.generated.connectors.ConnectorOpenIdStartRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.ConnectorOpenIdStartRequestAccountVariant2
import ai.okou.android.api.generated.connectors.ConnectorOpenIdStartRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.ConnectorOpenIdStartRequestNativeCallback
import ai.okou.android.api.generated.connectors.ConnectorOverviewItem
import ai.okou.android.api.generated.connectors.ConnectorOverviewItemTargetVariant1
import ai.okou.android.api.generated.connectors.ConnectorOverviewItemTargetVariant2
import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.api.generated.connectors.ConnectorSyncPageAccountsUpsertsItem
import ai.okou.android.api.generated.connectors.ConnectorsApi
import ai.okou.android.api.generated.connectors.CustomConnector
import ai.okou.android.api.generated.connectors.CustomConnectorAccessMode as WireCustomConnectorAccessMode
import ai.okou.android.api.generated.connectors.CustomConnectorAuthMode as WireCustomConnectorAuthMode
import ai.okou.android.api.generated.connectors.CustomConnectorAuthModeInput
import ai.okou.android.api.generated.connectors.CustomConnectorCreateRequest
import ai.okou.android.api.generated.connectors.CustomConnectorCreateRequestVariant1
import ai.okou.android.api.generated.connectors.CustomConnectorCreateRequestVariant1Kind
import ai.okou.android.api.generated.connectors.CustomConnectorCreateRequestVariant1Transport
import ai.okou.android.api.generated.connectors.CustomConnectorCreateRequestVariant2
import ai.okou.android.api.generated.connectors.CustomConnectorCreateRequestVariant2Kind
import ai.okou.android.api.generated.connectors.CustomConnectorFieldInput
import ai.okou.android.api.generated.connectors.CustomConnectorFieldInputKind
import ai.okou.android.api.generated.connectors.CustomConnectorFieldKind as WireCustomConnectorFieldKind
import ai.okou.android.api.generated.connectors.CustomConnectorHeaderInjectionInput
import ai.okou.android.api.generated.connectors.CustomConnectorKind as WireCustomConnectorKind
import ai.okou.android.api.generated.connectors.CustomConnectorOauthConfigInput
import ai.okou.android.api.generated.connectors.CustomConnectorOauthPkceMethod as WireCustomConnectorOauthPkceMethod
import ai.okou.android.api.generated.connectors.CustomConnectorOauthPkceMethodInput
import ai.okou.android.api.generated.connectors.CustomConnectorOauthProviderAdapter as WireCustomConnectorOauthProviderAdapter
import ai.okou.android.api.generated.connectors.CustomConnectorOauthProviderAdapterInput
import ai.okou.android.api.generated.connectors.CustomConnectorOauthStartRequest
import ai.okou.android.api.generated.connectors.CustomConnectorOauthStartRequestAccountVariant1
import ai.okou.android.api.generated.connectors.CustomConnectorOauthStartRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.CustomConnectorOauthStartRequestAccountVariant2
import ai.okou.android.api.generated.connectors.CustomConnectorOauthStartRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.CustomConnectorOauthStartVariant1
import ai.okou.android.api.generated.connectors.CustomConnectorOauthStartVariant2
import ai.okou.android.api.generated.connectors.CustomConnectorOauthTokenEndpointAuthMethod as WireCustomConnectorOauthTokenEndpointAuthMethod
import ai.okou.android.api.generated.connectors.CustomConnectorOauthTokenEndpointAuthMethodInput
import ai.okou.android.api.generated.connectors.CustomConnectorQueryInjectionInput
import ai.okou.android.api.generated.connectors.CustomConnectorShareRequest
import ai.okou.android.api.generated.connectors.CustomConnectorShareRequestMode
import ai.okou.android.api.generated.connectors.CustomConnectorUpdateRequest
import ai.okou.android.api.generated.connectors.CustomConnectorUpdateRequestVariant1
import ai.okou.android.api.generated.connectors.CustomConnectorUpdateRequestVariant1Kind
import ai.okou.android.api.generated.connectors.CustomConnectorUpdateRequestVariant1Transport
import ai.okou.android.api.generated.connectors.CustomConnectorUpdateRequestVariant2
import ai.okou.android.api.generated.connectors.CustomConnectorUpdateRequestVariant2Kind
import ai.okou.android.api.generated.connectors.CustomConnectorValuesRequest
import ai.okou.android.api.generated.connectors.CustomConnectorValuesRequestAccountVariant1
import ai.okou.android.api.generated.connectors.CustomConnectorValuesRequestAccountVariant1Intent
import ai.okou.android.api.generated.connectors.CustomConnectorValuesRequestAccountVariant2
import ai.okou.android.api.generated.connectors.CustomConnectorValuesRequestAccountVariant2Intent
import ai.okou.android.api.generated.connectors.CustomConnectorValuesRequestValuesItem
import ai.okou.android.api.generated.connectors.CustomConnectorValuesRequestValuesItemKind
import ai.okou.android.api.generated.connectors.connectorAccount
import ai.okou.android.api.generated.connectors.connectorAccountImpact
import ai.okou.android.api.generated.connectors.connectorAccountInspect
import ai.okou.android.api.generated.connectors.connectorAccountPolicies
import ai.okou.android.api.generated.connectors.connectorAccounts
import ai.okou.android.api.generated.connectors.connectorOauthCompletion
import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.cache.WorkspaceSnapshot
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl

enum class CustomConnectorKind {
    Http,
    Mcp,
}

enum class CustomConnectorAccessMode {
    Private,
    Viewer,
    Editor,
}

data class CustomConnectorAccess(
    val mode: CustomConnectorAccessMode,
    val owner: Boolean,
)

data class CustomConnectorHeaderInjection(
    val name: String,
    val valueTemplate: String,
)

data class CustomConnectorQueryInjection(
    val name: String,
    val valueTemplate: String,
)

enum class CustomConnectorOAuthProviderAdapter {
    Standard,
    Feishu,
    Teams,
}

enum class CustomConnectorOAuthTokenEndpointAuthMethod {
    None,
    ClientSecretBasic,
    ClientSecretPost,
}

enum class CustomConnectorOAuthPkceMethod {
    None,
    S256,
}

data class CustomConnectorOAuthConfig(
    val providerAdapter: CustomConnectorOAuthProviderAdapter =
        CustomConnectorOAuthProviderAdapter.Standard,
    val clientId: String,
    val authorizationUrl: String,
    val tokenUrl: String,
    val tokenEndpointAuthMethod: CustomConnectorOAuthTokenEndpointAuthMethod,
    val pkceMethod: CustomConnectorOAuthPkceMethod,
    val scopes: List<String> = emptyList(),
    val authorizationParams: Map<String, String> = emptyMap(),
)

internal sealed interface CustomConnectorIconUpdate {
    data object Unchanged : CustomConnectorIconUpdate

    data object Remove : CustomConnectorIconUpdate

    data class Set(val dataUrl: String) : CustomConnectorIconUpdate
}

internal data class CustomConnectorOAuthWriteInput(
    val providerAdapter: CustomConnectorOAuthProviderAdapter,
    val clientId: String,
    val authorizationUrl: String,
    val tokenUrl: String,
    val tokenEndpointAuthMethod: CustomConnectorOAuthTokenEndpointAuthMethod,
    val pkceMethod: CustomConnectorOAuthPkceMethod,
    val scopes: List<String>,
    val authorizationParams: Map<String, String>,
    val clientSecret: String? = null,
)

internal data class CustomConnectorWriteInput(
    val kind: CustomConnectorKind,
    val displayName: String,
    val iconUpdate: CustomConnectorIconUpdate,
    val prefixTemplates: List<String>,
    val endpoint: String?,
    val authMode: CustomConnectorAuthMode,
    val fields: List<CustomConnectorField>,
    val headerInjections: List<CustomConnectorHeaderInjection>,
    val queryInjections: List<CustomConnectorQueryInjection>,
    val oauthConfig: CustomConnectorOAuthWriteInput?,
)

sealed interface ConnectorVisual {
    data class Brand(val icon: ConnectorBrandIcon?) : ConnectorVisual

    data class Custom(
        val id: String,
        val displayName: String,
        val iconDataUrl: String?,
    ) : ConnectorVisual
}

data class ConnectorEntry(
    val slug: String,
    val name: String,
    val description: String,
    val category: String?,
    val rank: Long?,
    val icon: ConnectorBrandIcon?,
    val target: ConnectorTarget = ConnectorTarget.Builtin(slug),
    val customIconDataUrl: String? = null,
    val customKind: CustomConnectorKind? = null,
    val customTargets: List<String> = emptyList(),
    val customAccess: CustomConnectorAccess? = null,
) {
    val isCustom: Boolean
        get() = target is ConnectorTarget.Custom

    val visual: ConnectorVisual
        get() =
            when (val current = target) {
                is ConnectorTarget.Builtin -> ConnectorVisual.Brand(icon)
                is ConnectorTarget.Custom ->
                    ConnectorVisual.Custom(current.id, name, customIconDataUrl)
            }

    val primaryCustomTarget: String?
        get() = customTargets.firstOrNull()

    val additionalCustomTargetCount: Int
        get() = (customTargets.size - 1).coerceAtLeast(0)

    fun matches(query: String): Boolean =
        name.contains(query, ignoreCase = true) ||
            slug.contains(query, ignoreCase = true) ||
            customTargets.any { it.contains(query, ignoreCase = true) }
}

data class ConnectorBrandIcon(
    val url: HttpUrl,
    val invertInDarkMode: Boolean,
    val scale: Float,
)

enum class ConnectorAccountStatus {
    Connected,
    Reauthorize,
    UpdatePermissions,
    SetupIncomplete,
    SetupUnavailable,
    Unknown,
}

data class ConnectorSavedAccount(
    val id: String,
    val authMethod: String,
    val displayName: String?,
    private val identities: List<String>,
    val status: ConnectorAccountStatus,
    val policy: ConnectorMemberPolicy? = null,
    val missingRequiredFields: List<String> = emptyList(),
    val configuredFieldKeys: List<String> = emptyList(),
    val scopeMismatch: Boolean = status == ConnectorAccountStatus.UpdatePermissions,
) {
    val identity: String? = identities.firstOrNull()

    internal fun withDetails(previous: ConnectorSavedAccount): ConnectorSavedAccount =
        previous.copy(
            displayName = displayName,
            identities = identities,
            authMethod = authMethod,
            status = if (status == ConnectorAccountStatus.Unknown) previous.status else status,
        )

    internal val savedLabel: String?
        get() = displayName ?: identity

    fun matches(query: String): Boolean =
        displayName?.contains(query, ignoreCase = true) == true ||
            identities.any { it.contains(query, ignoreCase = true) }
}

enum class ConnectorAccountPolicyChoice {
    Deny,
    AllowAlways,
    AllowHour,
    AllowDay,
    AllowWeek,
}

enum class ConnectorAuthGrantKind {
    None,
    Automatic,
    Manual,
    AuthCode,
    OpenIdAuth,
    ExternalCode,
    DeviceAuth,
}

enum class ConnectorManualFieldInputType {
    Password,
    Text,
}

data class ConnectorManualField(
    val id: String,
    val label: String,
    val required: Boolean,
    val placeholder: String? = null,
    val inputType: ConnectorManualFieldInputType = ConnectorManualFieldInputType.Text,
)

data class ConnectorStartOptionChoice(
    val value: String,
    val label: String,
)

data class ConnectorStartOption(
    val id: String,
    val label: String,
    val required: Boolean,
    val defaultValue: String? = null,
    val options: List<ConnectorStartOptionChoice>,
)

data class ConnectorAuthMethod(
    val id: String,
    val label: String,
    val description: String? = null,
    val grantKind: ConnectorAuthGrantKind,
    val manualFields: List<ConnectorManualField> = emptyList(),
    val startOptions: List<ConnectorStartOption> = emptyList(),
)

enum class CustomConnectorAuthMode {
    None,
    Manual,
    OAuth,
    Automatic,
}

enum class CustomConnectorFieldKind {
    Secret,
    Variable,
}

data class CustomConnectorField(
    val key: String,
    val label: String,
    val kind: CustomConnectorFieldKind,
    val required: Boolean,
    val description: String? = null,
)

internal data class CustomConnectorFieldValue(
    val key: String,
    val kind: CustomConnectorFieldKind,
    val value: String,
)

data class ConnectorMemberPolicy(
    val allowed: Boolean,
    val enabled: Boolean,
    val expiresAt: Instant?,
)

data class ConnectedService(
    // Account sync carries no branding. Discovery or the member overview supplies it.
    val entry: ConnectorEntry?,
    val accounts: List<ConnectorSavedAccount>,
)

data class ConnectorBrowse(val entries: List<ConnectorEntry>, val categories: Set<String>)

data class ConnectorServiceDetail(
    val entry: ConnectorEntry,
    val methods: List<ConnectorAuthMethod>,
    val hasPermissions: Boolean,
    val customDefinition: CustomConnectorDefinition? = null,
    val showGoogleWarning: Boolean = false,
)

internal data class ConnectorScopeChanges(
    val added: List<String>,
    val removed: List<String>,
)

data class ConnectorConnectionReview(
    val id: String,
    val label: String?,
    val authMethod: String,
    val connected: Boolean,
    val identity: String? = null,
    val scopeMismatch: Boolean = false,
)

data class CustomConnectorManagedStatus(
    val connected: Boolean,
    val connectedAccountId: String?,
    val missingRequiredFields: List<String>,
    val configuredFieldKeys: List<String>,
)

data class CustomConnectorDefinition(
    val id: String,
    val slug: String,
    val displayName: String,
    val iconDataUrl: String?,
    val authMode: CustomConnectorAuthMode,
    val fields: List<CustomConnectorField>,
    val integrationManaged: Boolean,
    val managedStatus: CustomConnectorManagedStatus?,
    val updatedAt: Instant,
    val kind: CustomConnectorKind = CustomConnectorKind.Http,
    val endpoint: String? = null,
    val prefixTemplates: List<String> = emptyList(),
    val access: CustomConnectorAccess? = null,
    val headerInjections: List<CustomConnectorHeaderInjection> = emptyList(),
    val queryInjections: List<CustomConnectorQueryInjection> = emptyList(),
    val oauthConfig: CustomConnectorOAuthConfig? = null,
) {
    val target: ConnectorTarget.Custom
        get() = ConnectorTarget.Custom(id)

    val canEdit: Boolean
        get() = access?.let { it.owner || it.mode == CustomConnectorAccessMode.Editor } == true

    val customTargets: List<String>
        get() =
            when (kind) {
                CustomConnectorKind.Mcp -> listOfNotNull(endpoint?.takeIf(String::isNotBlank))
                CustomConnectorKind.Http -> prefixTemplates.filter(String::isNotBlank)
            }

    fun requireManagedStatus(): CustomConnectorManagedStatus =
        managedStatus ?: throw ApiFailure.IncompatibleResponse()
}

data class CustomConnectorAccountReview(
    val id: String,
    val label: String?,
    val connected: Boolean,
    val missingRequiredFields: List<String>,
    val configuredFieldKeys: List<String>,
    val identity: String? = null,
)

internal sealed interface CustomConnectorOAuthStartResult {
    data class Authorization(
        val url: HttpUrl,
        val attemptId: String,
        val connectionId: String?,
    ) : CustomConnectorOAuthStartResult

    data class Connected(
        val connectionId: String,
        val connector: CustomConnectorDefinition,
    ) : CustomConnectorOAuthStartResult
}

data class ConnectorPermission(val name: String, val description: String?)

data class ConnectorAccountTarget(val target: ConnectorTarget, val connectionId: String?) {
    val slug: String?
        get() = (target as? ConnectorTarget.Builtin)?.slug
}

sealed interface ConnectorAuthorization {
    data class Receipt(
        val connectionId: String,
        val externalCodeSessionId: String? = null,
        val fromBrowser: Boolean = false,
        val fromMethodForm: Boolean = false,
        val deviceCode: String? = null,
    ) : ConnectorAuthorization

    data class Browser(val url: HttpUrl, val attemptId: String) : ConnectorAuthorization

    sealed interface NativeApp : ConnectorAuthorization {
        val methodId: String
        val attemptId: String
    }

    data class GoogleNative(
        override val methodId: String,
        override val attemptId: String,
        val serverClientId: String,
        val scopes: List<String>,
        val state: String,
    ) : NativeApp

    data class StravaNative(
        override val methodId: String,
        val url: HttpUrl,
        override val attemptId: String,
    ) : NativeApp

    data class GoogleNativeVerification(val attemptId: String) : ConnectorAuthorization

    data class Device(
        val url: HttpUrl,
        val code: String,
        val sessionId: String,
        val sessionToken: String,
        val expiresIn: Duration,
        val interval: Duration,
    ) : ConnectorAuthorization

    data class DeviceVerification(val attempt: Device) : ConnectorAuthorization

    data class External(
        val url: HttpUrl,
        val sessionId: String,
        val sessionToken: String,
        val expiresIn: Duration,
    ) : ConnectorAuthorization
}

internal sealed interface ConnectorDeviceResult {
    data class Waiting(val interval: Duration) : ConnectorDeviceResult

    data class Complete(val connectionId: String) : ConnectorDeviceResult

    enum class Terminal : ConnectorDeviceResult {
        Denied,
        Expired,
        Failed,
    }
}

class ConnectorService(
    private val transport: ApiTransport,
    private val reverify: suspend () -> Unit,
    frontier: SyncFrontierStore?,
) {
    constructor(
        transport: ApiTransport,
        reverify: suspend () -> Unit,
    ) : this(transport, reverify, null)

    private val service = transport.createService<ConnectorsApi>()
    internal val directory =
        ConnectorDirectory(frontier) { accountsSince, permissionsSince ->
            transport.read(service) { syncConnectors(it, accountsSince, permissionsSince) }
        }
    internal val firewall = ConnectorPermissionService(transport, service, reverify, directory)

    suspend fun cachedDirectoryCursors(
        userId: String,
        workspaceId: String,
        cache: WorkspaceSnapshot,
    ): Pair<Long, Long>? =
        cache
            .read(ConnectorSyncPage.serializer())
            ?.takeIf {
                it.accounts.reset &&
                    it.permissions.reset &&
                    it.userId == userId &&
                    it.orgId == workspaceId
            }
            ?.let { it.accounts.throughSeq to it.permissions.throughSeq }

    suspend fun discover(keyword: String?, category: String?): ConnectorBrowse {
        val response = transport.read(service) { connectorDiscovery(it, keyword, category) }
        return ConnectorBrowse(
            response.connectors.map(ConnectorDiscoveryConnectorsItem::entry),
            response.categoryConnectorCounts?.keys
                ?: response.connectors.map { it.category }.toSet(),
        )
    }

    suspend fun connected(): Map<ConnectorTarget, ConnectedService> {
        val local = directory.requireAccountSnapshot().overview()
        val slugs =
            local.keys
                .filterIsInstance<ConnectorTarget.Builtin>()
                .map { it.slug }
                .sorted()
                .joinToString(",")
        val overview = transport.read(service) { memberConnectorOverview(it, slugs) }
        return overview
            .mapNotNull { entry ->
                val (key, directoryEntry) =
                    when (val target = entry.target) {
                        is ConnectorOverviewItemTargetVariant1 ->
                            ConnectorTarget.Builtin(target.connectorSlug) to
                                entry.directoryEntry(target.connectorSlug)
                        is ConnectorOverviewItemTargetVariant2 ->
                            ConnectorTarget.Custom(target.customConnectorId) to
                                entry.customDirectoryEntry(target.customConnectorId)
                    }
                if (key is ConnectorTarget.Builtin) {
                    val saved = local[key] ?: return@mapNotNull null
                    return@mapNotNull key to saved.copy(entry = directoryEntry)
                }
                if (entry.accounts.isEmpty()) return@mapNotNull null
                key to
                    ConnectedService(
                        directoryEntry,
                        entry.accounts.map { account ->
                            ConnectorSavedAccount(
                                account.connectionId,
                                account.authMethod,
                                account.displayName,
                                accountIdentities(
                                    account.externalEmail,
                                    account.externalUsername,
                                    account.externalId,
                                ),
                                ConnectorAccountStatus.Unknown,
                            )
                        },
                    )
            }
            .toMap()
    }

    suspend fun inspect(
        connected: Map<ConnectorTarget, ConnectedService>,
    ): Map<String, ConnectorAccountStatus> {
        val selections = connected.flatMap { (target, service) ->
            val wireTarget =
                when (target) {
                    is ConnectorTarget.Builtin ->
                        ConnectorAccountInspectionRequestSelectionsItemTargetVariant1(
                            ConnectorAccountInspectionRequestSelectionsItemTargetVariant1Kind
                                .BUILTIN,
                            target.slug,
                        )
                    is ConnectorTarget.Custom ->
                        ConnectorAccountInspectionRequestSelectionsItemTargetVariant2(
                            ConnectorAccountInspectionRequestSelectionsItemTargetVariant2Kind
                                .CUSTOM,
                            target.id,
                        )
                }
            service.accounts.map { account ->
                ConnectorAccountInspectionRequestSelectionsItem(account.id, wireTarget)
            }
        }
        val expectedTargets = buildMap {
            for ((target, service) in connected) {
                for (account in service.accounts) {
                    put(account.id, target)
                }
            }
        }
        return buildMap {
            for (batch in selections.chunked(256)) {
                val response =
                    transport.read(service) {
                        connectorAccountInspect(
                            it,
                            ConnectorAccountInspectionRequest(selections = batch),
                            ConnectorAccountInspectQuery(),
                        )
                    }
                for (item in
                    response.results.filterIsInstance<
                        ConnectorAccountInspectionResultsItemVariant1,
                    >()) {
                    val itemTarget =
                        when (val target = item.target) {
                            is ConnectorAccountInspectionResultsItemVariant1TargetVariant1 ->
                                ConnectorTarget.Builtin(target.connectorSlug)
                            is ConnectorAccountInspectionResultsItemVariant1TargetVariant2 ->
                                ConnectorTarget.Custom(target.customConnectorId)
                        }
                    if (itemTarget != expectedTargets[item.connectionId]) continue
                    put(
                        item.connectionId,
                        item.status(false),
                    )
                }
            }
        }
    }

    suspend fun permissionCatalog(slug: String): ConnectorPermissionCatalog = firewall.catalog(slug)

    /** The authenticated chat action already names the target. Never select a saved account. */
    suspend fun confirmationVisual(target: ConnectorTarget): ConnectorVisual? =
        when (target) {
            is ConnectorTarget.Builtin ->
                detail(target.slug).entry.icon?.let { ConnectorVisual.Brand(it) }
            is ConnectorTarget.Custom ->
                readCustomConnectorByIdOrNull(transport, service, target.id)
                    ?.takeIf { it.id == target.id }
                    ?.let {
                        ConnectorVisual.Custom(it.id, it.displayName, it.iconDataUrl)
                    }
        }

    suspend fun detail(target: ConnectorTarget): ConnectorServiceDetail =
        when (target) {
            is ConnectorTarget.Builtin -> detail(target.slug)
            is ConnectorTarget.Custom -> customDetail(target.id)
        }

    suspend fun detail(slug: String): ConnectorServiceDetail {
        val connector = transport.read(service) { connectorDetail(it, slug) }.connector
        if (connector.slug != slug) throw ApiFailure.IncompatibleResponse()
        return ConnectorServiceDetail(
            ConnectorEntry(
                slug,
                connector.label,
                connector.description,
                connector.category,
                connector.popularityRank,
                brandIcon(
                    connector.icon.url,
                    connector.icon.invertInDarkMode,
                    connector.icon.scale,
                ),
            ),
            connector.authMethods.mapNotNull(
                ConnectorDetailConnectorAuthMethodsItem::toDomainOrNull,
            ),
            connector.permissionSummary.hasPermissions,
            showGoogleWarning = connector.connectNotice != null,
        )
    }

    internal suspend fun scopeChanges(slug: String, id: String): ConnectorScopeChanges {
        val diff = transport.read(service) { connectorAccountScopeDiff(it, id, slug) }
        return ConnectorScopeChanges(diff.addedScopes, diff.removedScopes)
    }

    suspend fun customDetail(id: String): ConnectorServiceDetail {
        val definition = readCustomConnectorById(transport, service, id).toDefinition()
        if (definition.integrationManaged) {
            throw ApiFailure.Http(404, null, null, null)
        }
        return definition.toServiceDetail()
    }

    suspend fun accounts(
        slug: String,
        onPoliciesUnavailable: () -> Unit = {},
    ): List<ConnectorSavedAccount> =
        accounts(ConnectorTarget.Builtin(slug), onPoliciesUnavailable = onPoliciesUnavailable)

    suspend fun accounts(
        target: ConnectorTarget,
        onListStart: () -> Unit = {},
        onPoliciesUnavailable: () -> Unit = {},
    ): List<ConnectorSavedAccount> {
        if (target is ConnectorTarget.Builtin) {
            val local = directory.requireAccountSnapshot()
            val policies = directory.policies(local, target.slug)
            onListStart()
            return checkedAccounts(local, target, policies)
        }
        val policies =
            try {
                accountPolicies(target)
            } catch (error: ApiFailure.Http) {
                if (error.status !in 403..404) throw error
                currentCoroutineContext().ensureActive()
                onPoliciesUnavailable()
                emptyMap()
            }
        onListStart()
        return accounts(target, policies)
    }

    // Only an opened account manager needs current scope and configuration checks.
    private suspend fun checkedAccounts(
        local: ConnectorSyncPage,
        target: ConnectorTarget.Builtin,
        policies: Map<String, ConnectorMemberPolicy>,
    ): List<ConnectorSavedAccount> {
        val wireTarget =
            ConnectorAccountInspectionRequestSelectionsItemTargetVariant1(
                ConnectorAccountInspectionRequestSelectionsItemTargetVariant1Kind.BUILTIN,
                target.slug,
            )
        val rows =
            local.accounts.upserts
                .filter { it.connectorSlug == target.slug }
                .sortedWith(
                    compareByDescending<ConnectorSyncPageAccountsUpsertsItem> { it.createdAt }
                        .thenByDescending { it.id },
                )
        val checked = mutableListOf<ConnectorSavedAccount>()
        for (batch in rows.chunked(256)) {
            val selections = batch.map {
                ConnectorAccountInspectionRequestSelectionsItem(it.id, wireTarget)
            }
            val result =
                transport.read(service) {
                    connectorAccountInspect(
                        it,
                        ConnectorAccountInspectionRequest(selections = selections),
                        ConnectorAccountInspectQuery(
                            includeSetup = ConnectorAccountInspectQueryIncludeSetup.TRUE,
                        ),
                    )
                }
            if (result.results.size != batch.size) throw ApiFailure.IncompatibleResponse()
            for ((index, item) in result.results.withIndex()) {
                if (item !is ConnectorAccountInspectionResultsItemVariant1) continue
                val row = batch[index]
                val slug =
                    (item.target as? ConnectorAccountInspectionResultsItemVariant1TargetVariant1)
                        ?.connectorSlug
                if (slug != target.slug || row.id != item.connectionId)
                    throw ApiFailure.IncompatibleResponse()
                val setup = item.setup ?: throw ApiFailure.IncompatibleResponse()
                checked.add(
                    ConnectorSavedAccount(
                        row.id,
                        item.authMethod,
                        row.displayName,
                        accountIdentities(row.externalEmail, row.externalUsername, row.externalId),
                        item.status(setup.scopeMismatch == true),
                        policy = policies[row.id],
                        missingRequiredFields = item.missingRequiredFields,
                        configuredFieldKeys = item.configuredFieldKeys,
                        scopeMismatch = setup.scopeMismatch == true,
                    ),
                )
            }
        }
        return checked
    }

    private suspend fun accounts(
        target: ConnectorTarget,
        policies: Map<String, ConnectorMemberPolicy>,
    ): List<ConnectorSavedAccount> {
        return buildList {
            var cursor: String? = null
            val visited = mutableSetOf<String>()
            do {
                val query =
                    when (target) {
                        is ConnectorTarget.Builtin ->
                            ConnectorAccountsQueryVariant1(
                                ConnectorAccountsQueryVariant1Kind.BUILTIN,
                                target.slug,
                                ConnectorAccountsQueryVariant1IncludeScopeMismatch.TRUE,
                                cursor,
                                limit = 100,
                            )
                        is ConnectorTarget.Custom ->
                            ConnectorAccountsQueryVariant2(
                                ConnectorAccountsQueryVariant2Kind.CUSTOM,
                                target.id,
                                cursor,
                                limit = 100,
                            )
                    }
                val page = transport.read(service) { connectorAccounts(it, query) }
                for (account in page.connections) {
                    val itemTarget =
                        when (val wireTarget = account.target) {
                            is ConnectorAccountsConnectionsItemTargetVariant1 ->
                                ConnectorTarget.Builtin(wireTarget.connectorSlug)
                            is ConnectorAccountsConnectionsItemTargetVariant2 ->
                                ConnectorTarget.Custom(wireTarget.customConnectorId)
                        }
                    if (itemTarget != target) throw ApiFailure.IncompatibleResponse()
                    add(
                        ConnectorSavedAccount(
                            account.id,
                            account.authMethod,
                            account.displayName,
                            accountIdentities(
                                account.externalEmail,
                                account.externalUsername,
                                account.externalId,
                            ),
                            status(
                                reconnect =
                                    account.connectionStatus ==
                                        ConnectorAccountsConnectionsItemConnectionStatus
                                            .RECONNECT_REQUIRED,
                                scopeMismatch = account.scopeMismatch == true,
                                configurationIncomplete =
                                    account.reconnectReason ==
                                        ConnectorAccountsConnectionsItemReconnectReason
                                            .CONFIGURATION_INCOMPLETE,
                                configurationInvalid =
                                    account.reconnectReason ==
                                        ConnectorAccountsConnectionsItemReconnectReason
                                            .CONFIGURATION_INVALID,
                            ),
                            policy = policies[account.id],
                            missingRequiredFields = account.missingRequiredFields,
                            configuredFieldKeys = account.configuredFieldKeys,
                            scopeMismatch = account.scopeMismatch == true,
                        ),
                    )
                }
                cursor = page.nextCursor
                if (cursor != null && !visited.add(cursor)) throw ApiFailure.IncompatibleResponse()
            } while (cursor != null)
        }
    }

    internal suspend fun accountPolicies(
        target: ConnectorTarget,
    ): Map<String, ConnectorMemberPolicy> =
        when (target) {
            is ConnectorTarget.Builtin -> directory.policies(target.slug)
            is ConnectorTarget.Custom ->
                transport
                    .read(service) {
                        connectorAccountPolicies(
                            it,
                            ConnectorAccountPoliciesQueryVariant2(
                                ConnectorAccountPoliciesQueryVariant2Kind.CUSTOM,
                                target.id,
                            ),
                        )
                    }
                    .associate {
                        it.connectionId to memberPolicy(it.allowed, it.enabled, it.expiresAt)
                    }
        }

    suspend fun setAccountPolicy(
        slug: String,
        id: String,
        choice: ConnectorAccountPolicyChoice,
    ): ConnectorMemberPolicy = setAccountPolicy(ConnectorTarget.Builtin(slug), id, choice)

    suspend fun setAccountPolicy(
        target: ConnectorTarget,
        id: String,
        choice: ConnectorAccountPolicyChoice,
    ): ConnectorMemberPolicy {
        if (choice != ConnectorAccountPolicyChoice.Deny) reverify()
        val wireTarget =
            when (target) {
                is ConnectorTarget.Builtin ->
                    ConnectorAccountPolicyRequestTargetVariant1(
                        ConnectorAccountPolicyRequestTargetVariant1Kind.BUILTIN,
                        target.slug,
                    )
                is ConnectorTarget.Custom ->
                    ConnectorAccountPolicyRequestTargetVariant2(
                        ConnectorAccountPolicyRequestTargetVariant2Kind.CUSTOM,
                        target.id,
                    )
            }
        val result =
            transport.write(service) {
                connectorAccountPolicyUpdate(
                    it,
                    id,
                    ConnectorAccountPolicyRequest(wireTarget, choice.toWire()),
                )
            }
        if (result.connectionId != id) throw ApiFailure.IncompatibleResponse()
        if (target is ConnectorTarget.Builtin) directory.invalidate()
        return memberPolicy(result.allowed, result.enabled, result.expiresAt)
    }

    suspend fun connection(slug: String, id: String?): ConnectorConnectionReview? {
        if (id != null) {
            val account =
                transport.read(service) {
                    connectorAccount(
                        it,
                        id,
                        ConnectorAccountQueryVariant1(
                            ConnectorAccountQueryVariant1Kind.BUILTIN,
                            slug,
                        ),
                    )
                }
            if (
                account.id != id ||
                    (account.target as? ConnectorAccountTargetVariant1)?.connectorSlug != slug
            ) {
                throw ApiFailure.IncompatibleResponse()
            }
            val (label, identity) =
                accountLabelAndIdentity(
                    account.displayName,
                    account.externalEmail,
                    account.externalUsername,
                )
            return ConnectorConnectionReview(
                account.id,
                label,
                account.authMethod,
                account.connectionStatus == ConnectorAccountConnectionStatus.CONNECTED &&
                    account.scopeMismatch != true,
                identity = identity,
                scopeMismatch = account.scopeMismatch == true,
            )
        }
        val account =
            transport
                .read(service) {
                    connectorAccounts(
                        it,
                        ConnectorAccountsQueryVariant1(
                            ConnectorAccountsQueryVariant1Kind.BUILTIN,
                            slug,
                            ConnectorAccountsQueryVariant1IncludeScopeMismatch.TRUE,
                            limit = 1,
                        ),
                    )
                }
                .let { page ->
                    if (page.defaultConnection == null && page.connections.isNotEmpty()) {
                        throw ApiFailure.IncompatibleResponse()
                    }
                    page.defaultConnection
                } ?: return null
        if (
            (account.target as? ConnectorAccountsDefaultConnectionTargetVariant1)?.connectorSlug !=
                slug
        ) {
            throw ApiFailure.IncompatibleResponse()
        }
        val (label, identity) =
            accountLabelAndIdentity(
                account.displayName,
                account.externalEmail,
                account.externalUsername,
            )
        return ConnectorConnectionReview(
            account.id,
            label,
            account.authMethod,
            account.connectionStatus ==
                ConnectorAccountsDefaultConnectionConnectionStatus.CONNECTED &&
                account.scopeMismatch != true,
            identity = identity,
            scopeMismatch = account.scopeMismatch == true,
        )
    }

    internal suspend fun accountIsConnected(slug: String, id: String): Boolean =
        connection(slug, id)?.connected == true

    internal suspend fun impact(target: ConnectorTarget, id: String): Long {
        val response =
            transport.read(service) {
                connectorAccountImpact(
                    it,
                    id,
                    when (target) {
                        is ConnectorTarget.Builtin ->
                            ConnectorAccountImpactQueryVariant1(
                                ConnectorAccountImpactQueryVariant1Kind.BUILTIN,
                                target.slug,
                            )
                        is ConnectorTarget.Custom ->
                            ConnectorAccountImpactQueryVariant2(
                                ConnectorAccountImpactQueryVariant2Kind.CUSTOM,
                                target.id,
                            )
                    },
                )
            }
        if (response.connectionId != id) throw ApiFailure.IncompatibleResponse()
        return response.explicitSelectionCount
    }

    internal suspend fun rename(
        target: ConnectorTarget,
        id: String,
        label: String,
        beforeWrite: () -> Unit,
    ): String? {
        val wireTarget =
            when (target) {
                is ConnectorTarget.Builtin ->
                    ConnectorAccountRenameRequestTargetVariant1(
                        ConnectorAccountRenameRequestTargetVariant1Kind.BUILTIN,
                        target.slug,
                    )
                is ConnectorTarget.Custom ->
                    ConnectorAccountRenameRequestTargetVariant2(
                        ConnectorAccountRenameRequestTargetVariant2Kind.CUSTOM,
                        target.id,
                    )
            }
        val result =
            transport.write(service) {
                beforeWrite()
                connectorAccountRename(it, id, ConnectorAccountRenameRequest(wireTarget, label))
            }
        val responseTarget =
            when (val returnedTarget = result.target) {
                is ConnectorAccountTargetVariant1 ->
                    ConnectorTarget.Builtin(returnedTarget.connectorSlug)
                is ConnectorAccountTargetVariant2 ->
                    ConnectorTarget.Custom(returnedTarget.customConnectorId)
            }
        if (responseTarget != target || result.id != id) {
            throw ApiFailure.IncompatibleResponse()
        }
        if (target is ConnectorTarget.Builtin) directory.invalidate()
        return result.displayName
    }

    internal suspend fun disconnect(target: ConnectorTarget, id: String) {
        val wireTarget =
            when (target) {
                is ConnectorTarget.Builtin ->
                    ConnectorAccountTargetRequestTargetVariant1(
                        ConnectorAccountTargetRequestTargetVariant1Kind.BUILTIN,
                        target.slug,
                    )
                is ConnectorTarget.Custom ->
                    ConnectorAccountTargetRequestTargetVariant2(
                        ConnectorAccountTargetRequestTargetVariant2Kind.CUSTOM,
                        target.id,
                    )
            }
        val result =
            transport.write(service) {
                connectorAccountDelete(it, id, ConnectorAccountTargetRequest(wireTarget))
            }
        if (target is ConnectorTarget.Builtin) directory.invalidate()
        if (result.deletedConnectionId != id) throw ApiFailure.IncompatibleResponse()
    }

    internal suspend fun start(
        target: ConnectorAccountTarget,
        method: ConnectorAuthMethod,
        values: Map<String, String>,
        proof: ConnectorOAuthProof,
        allowNativeApp: Boolean = true,
    ): ConnectorAuthorization {
        reverify()
        val slug =
            target.slug ?: throw IllegalArgumentException("Built-in connector target required")
        val id = target.connectionId
        return when (method.grantKind) {
            ConnectorAuthGrantKind.AuthCode ->
                startAuthCode(slug, id, method.id, allowNativeApp, proof)
            ConnectorAuthGrantKind.OpenIdAuth -> {
                val account =
                    if (id == null)
                        ConnectorOpenIdStartRequestAccountVariant1(
                            ConnectorOpenIdStartRequestAccountVariant1Intent.ADD,
                        )
                    else
                        ConnectorOpenIdStartRequestAccountVariant2(
                            ConnectorOpenIdStartRequestAccountVariant2Intent.RECONNECT,
                            id,
                        )
                val response =
                    transport.write(service) {
                        connectorOpenIdStart(
                            it,
                            slug,
                            ConnectorOpenIdStartRequest(
                                method.id,
                                account,
                                nativeCallback =
                                    ConnectorOpenIdStartRequestNativeCallback.ANDROID_HTTPS,
                                completion = proof.binding,
                            ),
                        )
                    }
                ConnectorAuthorization.Browser(
                    authorizationUrl(response.authorizationUrl),
                    response.oauthAttemptId,
                )
            }
            ConnectorAuthGrantKind.Automatic -> {
                val account =
                    if (id == null)
                        ConnectorAutomaticStartRequestAccountVariant1(
                            ConnectorAutomaticStartRequestAccountVariant1Intent.ADD,
                        )
                    else
                        ConnectorAutomaticStartRequestAccountVariant2(
                            ConnectorAutomaticStartRequestAccountVariant2Intent.RECONNECT,
                            id,
                        )
                val response =
                    transport.write(service) {
                        connectorAutomaticStart(
                            it,
                            slug,
                            ConnectorAutomaticStartRequest(
                                method.id,
                                account,
                                nativeCallback =
                                    ConnectorAutomaticStartRequestNativeCallback.ANDROID_HTTPS,
                                completion = proof.binding,
                            ),
                        )
                    }
                when (response) {
                    is ConnectorAutomaticStartVariant1 ->
                        ConnectorAuthorization.Receipt(response.connectionId)
                    is ConnectorAutomaticStartVariant2 ->
                        ConnectorAuthorization.Browser(
                            authorizationUrl(response.authorizationUrl),
                            response.oauthAttemptId,
                        )
                }
            }
            ConnectorAuthGrantKind.None -> {
                val account =
                    if (id == null)
                        ConnectorNoAuthRequestAccountVariant1(
                            ConnectorNoAuthRequestAccountVariant1Intent.ADD,
                        )
                    else
                        ConnectorNoAuthRequestAccountVariant2(
                            ConnectorNoAuthRequestAccountVariant2Intent.RECONNECT,
                            id,
                        )
                val response =
                    transport.write(service) {
                        connectorNoAuth(it, slug, ConnectorNoAuthRequest(method.id, account))
                    }
                ConnectorAuthorization.Receipt(response.connectionId)
            }
            ConnectorAuthGrantKind.Manual -> {
                val account =
                    if (id == null)
                        ConnectorManualRequestAccountVariant1(
                            ConnectorManualRequestAccountVariant1Intent.ADD,
                        )
                    else
                        ConnectorManualRequestAccountVariant2(
                            ConnectorManualRequestAccountVariant2Intent.RECONNECT,
                            id,
                        )
                val response =
                    transport.write(service) {
                        connectorManual(
                            it,
                            slug,
                            ConnectorManualRequest(method.id, account, values),
                        )
                    }
                ConnectorAuthorization.Receipt(response.connectionId)
            }
            ConnectorAuthGrantKind.DeviceAuth -> {
                val account =
                    if (id == null)
                        ConnectorDeviceStartRequestAccountVariant1(
                            ConnectorDeviceStartRequestAccountVariant1Intent.ADD,
                        )
                    else
                        ConnectorDeviceStartRequestAccountVariant2(
                            ConnectorDeviceStartRequestAccountVariant2Intent.RECONNECT,
                            id,
                        )
                val response =
                    transport.write(service) {
                        connectorDeviceStart(
                            it,
                            slug,
                            ConnectorDeviceStartRequest(method.id, account, values),
                        )
                    }
                if (response.connectorSlug != slug) throw ApiFailure.IncompatibleResponse()
                ConnectorAuthorization.Device(
                    authorizationUrl(response.verificationUriComplete ?: response.verificationUri),
                    response.userCode,
                    response.sessionId,
                    response.sessionToken,
                    response.expiresIn.seconds,
                    response.interval.seconds,
                )
            }
            ConnectorAuthGrantKind.ExternalCode -> {
                val account =
                    if (id == null)
                        ConnectorExternalStartRequestAccountVariant1(
                            ConnectorExternalStartRequestAccountVariant1Intent.ADD,
                        )
                    else
                        ConnectorExternalStartRequestAccountVariant2(
                            ConnectorExternalStartRequestAccountVariant2Intent.RECONNECT,
                            id,
                        )
                val response =
                    transport.write(service) {
                        connectorExternalStart(
                            it,
                            slug,
                            ConnectorExternalStartRequest(method.id, account),
                        )
                    }
                if (response.connectorSlug != slug) throw ApiFailure.IncompatibleResponse()
                ConnectorAuthorization.External(
                    authorizationUrl(response.authorizationUrl),
                    response.sessionId,
                    response.sessionToken,
                    response.expiresIn.seconds,
                )
            }
        }
    }

    internal suspend fun startBrowserOAuthFallback(
        target: ConnectorAccountTarget,
        methodId: String,
        proof: ConnectorOAuthProof,
    ): ConnectorAuthorization.Browser {
        val slug =
            target.slug ?: throw IllegalArgumentException("Built-in connector target required")
        val response =
            requestOauthStart(slug, target.connectionId, methodId, nativeApp = null, proof = proof)
        return ConnectorAuthorization.Browser(
            authorizationUrl(response.authorizationUrl),
            response.oauthAttemptId,
        )
    }

    private suspend fun startAuthCode(
        slug: String,
        connectionId: String?,
        methodId: String,
        allowNativeApp: Boolean,
        proof: ConnectorOAuthProof,
    ): ConnectorAuthorization {
        val requestNative = allowNativeApp && methodId == "oauth"
        val requestStravaNative = requestNative && isStravaNativeConnector(slug)
        val requestGoogleNative = requestNative && !requestStravaNative
        val nativeApp =
            if (requestNative) {
                ConnectorOauthStartRequestNativeAppAuthorization.ANDROID
            } else {
                null
            }
        val response = requestOauthStart(slug, connectionId, methodId, nativeApp, proof)
        when (val native = response.nativeAppAuthorization) {
            null -> Unit
            is ConnectorOauthStartNativeAppAuthorizationVariant2 -> {
                if (!requestGoogleNative) throw ApiFailure.IncompatibleResponse()
                if (
                    native.serverClientId.isBlank() ||
                        native.state.isBlank() ||
                        native.scopes.isEmpty() ||
                        native.scopes.any(String::isBlank)
                ) {
                    throw ApiFailure.IncompatibleResponse()
                }
                return ConnectorAuthorization.GoogleNative(
                    methodId = methodId,
                    attemptId = response.oauthAttemptId,
                    serverClientId = native.serverClientId,
                    scopes = native.scopes,
                    state = native.state,
                )
            }
            is ConnectorOauthStartNativeAppAuthorizationVariant1 -> {
                if (
                    !requestStravaNative ||
                        native.provider !=
                            ConnectorOauthStartNativeAppAuthorizationVariant1Provider.STRAVA
                ) {
                    throw ApiFailure.IncompatibleResponse()
                }
                val url = authorizationUrl(response.authorizationUrl)
                if (!isValidStravaMobileAuthorizationUrl(url)) {
                    throw ApiFailure.IncompatibleResponse()
                }
                return ConnectorAuthorization.StravaNative(
                    methodId = methodId,
                    url = url,
                    attemptId = response.oauthAttemptId,
                )
            }
        }
        return ConnectorAuthorization.Browser(
            authorizationUrl(response.authorizationUrl),
            response.oauthAttemptId,
        )
    }

    private suspend fun requestOauthStart(
        slug: String,
        connectionId: String?,
        methodId: String,
        nativeApp: ConnectorOauthStartRequestNativeAppAuthorization?,
        proof: ConnectorOAuthProof,
    ): ConnectorOauthStart {
        val account =
            if (connectionId == null)
                ConnectorOauthStartRequestAccountVariant1(
                    ConnectorOauthStartRequestAccountVariant1Intent.ADD,
                )
            else
                ConnectorOauthStartRequestAccountVariant2(
                    ConnectorOauthStartRequestAccountVariant2Intent.RECONNECT,
                    connectionId,
                )
        return transport.write(service) {
            connectorOauthStart(
                it,
                slug,
                ConnectorOauthStartRequest(
                    methodId,
                    nativeCallback = ConnectorOauthStartRequestNativeCallback.ANDROID_HTTPS,
                    nativeAppAuthorization = nativeApp,
                    completion = proof.binding,
                    account = account,
                ),
            )
        }
    }

    internal suspend fun completeOAuth(request: CompleteConnectorOauthRequest) {
        when (val result = transport.write(service) { completeConnectorOauth(it, request) }) {
            is ConnectorOauthCallbackVariant1 -> Unit
            is ConnectorOauthCallbackVariant2 ->
                throw ApiFailure.Http(
                    status = 400,
                    code = null,
                    serverMessage = result.message,
                    retryAfterSeconds = null,
                )
        }
    }

    internal suspend fun oauthCompletion(slug: String, attemptId: String): String? =
        try {
            transport
                .read(service) {
                    connectorOauthCompletion(
                        it,
                        attemptId,
                        ConnectorOauthCompletionQueryVariant1(
                            ConnectorOauthCompletionQueryVariant1Kind.BUILTIN,
                            slug,
                        ),
                    )
                }
                .connectionId
        } catch (error: ApiFailure.Http) {
            if (error.status == 404) null else throw error
        }

    suspend fun customConnectors(): List<CustomConnectorDefinition> =
        transport
            .read(service) { customConnectors(it) }
            .connectors
            .map(CustomConnector::toDefinition)

    suspend fun customConnectorBySlug(slug: String): CustomConnectorDefinition? =
        customConnectors().firstOrNull { it.slug.equals(slug, ignoreCase = true) }

    suspend fun customConnectorById(id: String): CustomConnectorDefinition? =
        readCustomConnectorByIdOrNull(transport, service, id)?.toDefinition()

    suspend fun customConnection(
        customConnectorId: String,
        connectionId: String?,
    ): CustomConnectorAccountReview? {
        if (connectionId != null) {
            val account =
                transport.read(service) {
                    connectorAccount(
                        it,
                        connectionId,
                        ConnectorAccountQueryVariant2(
                            ConnectorAccountQueryVariant2Kind.CUSTOM,
                            customConnectorId,
                        ),
                    )
                }
            val target = account.target as? ConnectorAccountTargetVariant2
            if (
                !account.id.equals(connectionId, ignoreCase = true) ||
                    target?.customConnectorId?.equals(customConnectorId, ignoreCase = true) != true
            ) {
                throw ApiFailure.IncompatibleResponse()
            }
            val (label, identity) =
                accountLabelAndIdentity(
                    account.displayName,
                    account.externalEmail,
                    account.externalUsername,
                )
            return CustomConnectorAccountReview(
                id = account.id,
                label = label,
                connected =
                    account.connectionStatus == ConnectorAccountConnectionStatus.CONNECTED &&
                        account.scopeMismatch != true,
                missingRequiredFields = account.missingRequiredFields,
                configuredFieldKeys = account.configuredFieldKeys,
                identity = identity,
            )
        }
        val account =
            transport
                .read(service) {
                    connectorAccounts(
                        it,
                        ConnectorAccountsQueryVariant2(
                            ConnectorAccountsQueryVariant2Kind.CUSTOM,
                            customConnectorId,
                            limit = 1,
                        ),
                    )
                }
                .let { page ->
                    if (page.defaultConnection == null && page.connections.isNotEmpty()) {
                        throw ApiFailure.IncompatibleResponse()
                    }
                    page.defaultConnection
                } ?: return null
        val target = account.target as? ConnectorAccountsDefaultConnectionTargetVariant2
        if (target?.customConnectorId?.equals(customConnectorId, ignoreCase = true) != true) {
            throw ApiFailure.IncompatibleResponse()
        }
        val (label, identity) =
            accountLabelAndIdentity(
                account.displayName,
                account.externalEmail,
                account.externalUsername,
            )
        return CustomConnectorAccountReview(
            id = account.id,
            label = label,
            connected =
                account.connectionStatus ==
                    ConnectorAccountsDefaultConnectionConnectionStatus.CONNECTED &&
                    account.scopeMismatch != true,
            missingRequiredFields = account.missingRequiredFields,
            configuredFieldKeys = account.configuredFieldKeys,
            identity = identity,
        )
    }

    private fun accountLabelAndIdentity(
        displayName: String?,
        externalEmail: String?,
        externalUsername: String?,
    ): Pair<String?, String?> {
        val identities = listOfNotNull(externalEmail, externalUsername).filter(String::isNotBlank)
        val label = displayName?.takeIf(String::isNotBlank) ?: identities.firstOrNull()
        return label to identities.firstOrNull { it != label }
    }

    internal suspend fun customAccountIsConnected(
        customConnectorId: String,
        connectionId: String,
    ): Boolean = customConnection(customConnectorId, connectionId)?.connected == true

    internal suspend fun startCustomOAuth(
        customConnectorId: String,
        connectionId: String?,
        proof: ConnectorOAuthProof,
    ): CustomConnectorOAuthStartResult {
        reverify()
        val account =
            if (connectionId == null)
                CustomConnectorOauthStartRequestAccountVariant1(
                    CustomConnectorOauthStartRequestAccountVariant1Intent.ADD,
                )
            else
                CustomConnectorOauthStartRequestAccountVariant2(
                    CustomConnectorOauthStartRequestAccountVariant2Intent.RECONNECT,
                    connectionId,
                )
        return when (
            val response =
                transport.write(service) {
                    customConnectorOauthStart(
                        it,
                        customConnectorId,
                        CustomConnectorOauthStartRequest(account, completion = proof.binding),
                        headerXOkouNativeConnectorCallback =
                            ApiHeaders.NATIVE_CONNECTOR_CALLBACK_ANDROID,
                    )
                }
        ) {
            is CustomConnectorOauthStartVariant1 ->
                CustomConnectorOAuthStartResult.Authorization(
                    authorizationUrl(response.authorizationUrl),
                    response.oauthAttemptId,
                    response.connectionId,
                )
            is CustomConnectorOauthStartVariant2 -> {
                if (!response.connector.id.equals(customConnectorId, ignoreCase = true)) {
                    throw ApiFailure.IncompatibleResponse()
                }
                CustomConnectorOAuthStartResult.Connected(
                    response.connectionId,
                    response.connector.toDefinition(),
                )
            }
        }
    }

    internal suspend fun setCustomValues(
        customConnectorId: String,
        connectionId: String?,
        values: List<CustomConnectorFieldValue>,
    ): String {
        reverify()
        val account =
            if (connectionId == null)
                CustomConnectorValuesRequestAccountVariant1(
                    CustomConnectorValuesRequestAccountVariant1Intent.ADD,
                )
            else
                CustomConnectorValuesRequestAccountVariant2(
                    CustomConnectorValuesRequestAccountVariant2Intent.RECONNECT,
                    connectionId,
                )
        val wireValues = values.map { item ->
            CustomConnectorValuesRequestValuesItem(
                key = item.key,
                kind =
                    when (item.kind) {
                        CustomConnectorFieldKind.Secret ->
                            CustomConnectorValuesRequestValuesItemKind.SECRET
                        CustomConnectorFieldKind.Variable ->
                            CustomConnectorValuesRequestValuesItemKind.VARIABLE
                    },
                value = item.value,
            )
        }
        val response =
            transport.write(service) {
                customConnectorValuesSet(
                    it,
                    customConnectorId,
                    CustomConnectorValuesRequest(wireValues, account),
                )
            }
        if (!response.id.equals(customConnectorId, ignoreCase = true)) {
            throw ApiFailure.IncompatibleResponse()
        }
        return response.connectionId
    }

    internal suspend fun customOAuthCompletion(
        customConnectorId: String,
        attemptId: String,
    ): String? =
        try {
            transport
                .read(service) {
                    connectorOauthCompletion(
                        it,
                        attemptId,
                        ConnectorOauthCompletionQueryVariant2(
                            ConnectorOauthCompletionQueryVariant2Kind.CUSTOM,
                            customConnectorId,
                        ),
                    )
                }
                .connectionId
        } catch (error: ApiFailure.Http) {
            if (error.status == 404) null else throw error
        }

    internal suspend fun createCustomConnector(
        input: CustomConnectorWriteInput,
    ): CustomConnectorDefinition {
        val body = input.toCreateRequest()
        val definition =
            transport
                .write(service, success = 201) { customConnectorCreate(it, body) }
                .toDefinition()
        if (definition.integrationManaged) {
            throw ApiFailure.IncompatibleResponse()
        }
        return definition
    }

    internal suspend fun updateCustomConnector(
        id: String,
        input: CustomConnectorWriteInput,
        beforeWrite: () -> Unit,
    ): CustomConnectorDefinition {
        val body = input.toUpdateRequest()
        val definition =
            transport
                .write(service, success = 200) {
                    beforeWrite()
                    customConnectorUpdate(it, id, body)
                }
                .toDefinition()
        if (!definition.id.equals(id, ignoreCase = true) || definition.integrationManaged) {
            throw ApiFailure.IncompatibleResponse()
        }
        return definition
    }

    internal suspend fun shareCustomConnector(id: String, mode: CustomConnectorAccessMode) {
        val wireMode =
            when (mode) {
                CustomConnectorAccessMode.Private -> CustomConnectorShareRequestMode.PRIVATE
                CustomConnectorAccessMode.Viewer -> CustomConnectorShareRequestMode.VIEWER
                CustomConnectorAccessMode.Editor -> CustomConnectorShareRequestMode.EDITOR
            }
        transport.writeNoContent(service) {
            customConnectorShare(it, id, CustomConnectorShareRequest(wireMode))
        }
    }

    internal suspend fun deleteCustomConnector(id: String, beforeWrite: () -> Unit) {
        transport.writeNoContent(service) {
            beforeWrite()
            customConnectorDelete(it, id)
        }
    }

    internal suspend fun pollDevice(
        slug: String,
        step: ConnectorAuthorization.Device,
    ): ConnectorDeviceResult =
        when (
            val result =
                transport.write(service) {
                    connectorDevicePoll(
                        it,
                        slug,
                        step.sessionId,
                        ConnectorDevicePollRequest(step.sessionToken),
                    )
                }
        ) {
            is ConnectorDevicePollVariant1 -> ConnectorDeviceResult.Waiting(result.interval.seconds)
            is ConnectorDevicePollVariant2 -> ConnectorDeviceResult.Complete(result.connectionId)
            is ConnectorDevicePollVariant3 -> ConnectorDeviceResult.Terminal.Denied
            is ConnectorDevicePollVariant4 -> ConnectorDeviceResult.Terminal.Expired
            is ConnectorDevicePollVariant5 -> ConnectorDeviceResult.Terminal.Failed
        }

    internal suspend fun completeExternal(
        slug: String,
        step: ConnectorAuthorization.External,
        code: String,
    ): String =
        transport
            .write(service) {
                connectorExternalComplete(
                    it,
                    slug,
                    step.sessionId,
                    ConnectorExternalCompleteRequest(step.sessionToken, code),
                )
            }
            .connectionId
}

// A cached identity can render before live branding, custom entries and inspection arrive.
internal fun ConnectorSyncPage.overview(): Map<ConnectorTarget, ConnectedService> =
    accounts.upserts
        .groupBy { it.connectorSlug }
        .map { (slug, rows) ->
            ConnectorTarget.Builtin(slug) to
                ConnectedService(
                    null,
                    rows
                        .sortedWith(
                            compareByDescending<
                                    ConnectorSyncPageAccountsUpsertsItem,
                                > {
                                    it.isDefault
                                }
                                .thenBy { it.createdAt },
                        )
                        .map {
                            ConnectorSavedAccount(
                                it.id,
                                it.authMethod,
                                it.displayName,
                                accountIdentities(
                                    it.externalEmail,
                                    it.externalUsername,
                                    it.externalId,
                                ),
                                if (it.needsReconnect) ConnectorAccountStatus.Reauthorize
                                else ConnectorAccountStatus.Unknown,
                            )
                        },
                )
        }
        .toMap()

private fun ConnectorAccountInspectionResultsItemVariant1.status(mismatch: Boolean) =
    status(
        reconnect =
            connectionStatus ==
                ConnectorAccountInspectionResultsItemVariant1ConnectionStatus.RECONNECT_REQUIRED,
        scopeMismatch = mismatch,
        configurationIncomplete =
            reconnectReason ==
                ConnectorAccountInspectionResultsItemVariant1ReconnectReason
                    .CONFIGURATION_INCOMPLETE,
        configurationInvalid =
            reconnectReason ==
                ConnectorAccountInspectionResultsItemVariant1ReconnectReason.CONFIGURATION_INVALID,
    )

internal fun memberPolicy(
    allowed: Boolean,
    enabled: Boolean,
    expiresAt: String?,
): ConnectorMemberPolicy =
    try {
        ConnectorMemberPolicy(allowed, enabled, expiresAt?.let(Instant::parse))
    } catch (_: IllegalArgumentException) {
        throw ApiFailure.IncompatibleResponse()
    }

private fun ConnectorOverviewItem.directoryEntry(slug: String) =
    ConnectorEntry(
        slug,
        label,
        "",
        null,
        null,
        icon?.let { brandIcon(it.url, it.invertInDarkMode, it.scale) },
    )

private fun ConnectorOverviewItem.customDirectoryEntry(id: String) =
    ConnectorEntry(
        slug = id,
        name = label,
        description = "",
        category = null,
        rank = null,
        icon = null,
        target = ConnectorTarget.Custom(id),
    )

internal fun CustomConnectorDefinition.toServiceDetail() =
    ConnectorServiceDetail(
        entry = toConnectorEntry(),
        methods = emptyList(),
        hasPermissions = false,
        customDefinition = this,
    )

fun CustomConnectorDefinition.toConnectorEntry(): ConnectorEntry =
    ConnectorEntry(
        slug = slug,
        name = displayName,
        description = "",
        category = null,
        rank = null,
        icon = null,
        target = target,
        customIconDataUrl = iconDataUrl,
        customKind = kind,
        customTargets = customTargets,
        customAccess = access,
    )

private fun ConnectorDiscoveryConnectorsItem.entry() =
    ConnectorEntry(
        slug,
        label,
        description,
        category,
        popularityRank,
        brandIcon(icon.url, icon.invertInDarkMode, icon.scale),
    )

internal fun brandIcon(
    url: String,
    invertInDarkMode: Boolean,
    scale: Double?,
): ConnectorBrandIcon? =
    parseHttpsUrl(url)?.let { ConnectorBrandIcon(it, invertInDarkMode, scale?.toFloat() ?: 1f) }

private fun accountIdentities(vararg values: String?): List<String> =
    values.filterNotNull().filter(String::isNotBlank)

private fun status(
    reconnect: Boolean,
    scopeMismatch: Boolean,
    configurationIncomplete: Boolean = false,
    configurationInvalid: Boolean = false,
) =
    when {
        reconnect && configurationInvalid -> ConnectorAccountStatus.SetupUnavailable
        reconnect && configurationIncomplete -> ConnectorAccountStatus.SetupIncomplete
        reconnect -> ConnectorAccountStatus.Reauthorize
        scopeMismatch -> ConnectorAccountStatus.UpdatePermissions
        else -> ConnectorAccountStatus.Connected
    }

fun authorizationUrl(value: String): HttpUrl =
    parseHttpsUrl(value) ?: throw ApiFailure.IncompatibleResponse()

private fun ConnectorAccountPolicyChoice.toWire(): ConnectorAccountPolicyRequestPolicy =
    when (this) {
        ConnectorAccountPolicyChoice.Deny -> ConnectorAccountPolicyRequestPolicy.DENY
        ConnectorAccountPolicyChoice.AllowAlways -> ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS
        ConnectorAccountPolicyChoice.AllowHour -> ConnectorAccountPolicyRequestPolicy.ALLOW_1H
        ConnectorAccountPolicyChoice.AllowDay -> ConnectorAccountPolicyRequestPolicy.ALLOW_24H
        ConnectorAccountPolicyChoice.AllowWeek -> ConnectorAccountPolicyRequestPolicy.ALLOW_7D
    }

private fun ConnectorDetailConnectorAuthMethodsItem.toDomainOrNull(): ConnectorAuthMethod? {
    val grant =
        when (grantKind) {
            ConnectorDetailConnectorAuthMethodsItemGrantKind.NONE -> ConnectorAuthGrantKind.None
            ConnectorDetailConnectorAuthMethodsItemGrantKind.AUTOMATIC ->
                ConnectorAuthGrantKind.Automatic
            ConnectorDetailConnectorAuthMethodsItemGrantKind.MANUAL -> ConnectorAuthGrantKind.Manual
            ConnectorDetailConnectorAuthMethodsItemGrantKind.AUTH_CODE ->
                ConnectorAuthGrantKind.AuthCode
            ConnectorDetailConnectorAuthMethodsItemGrantKind.OPENID_AUTH ->
                ConnectorAuthGrantKind.OpenIdAuth
            ConnectorDetailConnectorAuthMethodsItemGrantKind.EXTERNAL_CODE ->
                ConnectorAuthGrantKind.ExternalCode
            ConnectorDetailConnectorAuthMethodsItemGrantKind.DEVICE_AUTH ->
                ConnectorAuthGrantKind.DeviceAuth
            ConnectorDetailConnectorAuthMethodsItemGrantKind.MANAGED -> return null
        }
    return ConnectorAuthMethod(
        id = id,
        label = label,
        description = description,
        grantKind = grant,
        manualFields =
            manualFields.map { field ->
                ConnectorManualField(
                    id = field.id,
                    label = field.label,
                    required = field.required,
                    placeholder = field.placeholder,
                    inputType =
                        when (field.inputType) {
                            ConnectorDetailConnectorAuthMethodsItemManualFieldsItemInputType
                                .PASSWORD -> ConnectorManualFieldInputType.Password
                            ConnectorDetailConnectorAuthMethodsItemManualFieldsItemInputType.TEXT ->
                                ConnectorManualFieldInputType.Text
                        },
                )
            },
        startOptions =
            startOptions.map { option ->
                ConnectorStartOption(
                    id = option.id,
                    label = option.label,
                    required = option.required,
                    defaultValue = option.defaultValue,
                    options =
                        option.options.map { choice ->
                            ConnectorStartOptionChoice(choice.value, choice.label)
                        },
                )
            },
    )
}

internal suspend fun readCustomConnectorById(
    transport: ApiTransport,
    service: ApiTransport.Service<ConnectorsApi>,
    id: String,
): CustomConnector {
    val connector = transport.read(service) { customConnectorGet(it, id) }
    if (!connector.id.equals(id, ignoreCase = true)) {
        throw ApiFailure.IncompatibleResponse()
    }
    return connector
}

internal suspend fun readCustomConnectorByIdOrNull(
    transport: ApiTransport,
    service: ApiTransport.Service<ConnectorsApi>,
    id: String,
): CustomConnector? =
    try {
        readCustomConnectorById(transport, service, id)
    } catch (error: ApiFailure.Http) {
        if (error.status == 404) null else throw error
    }

private fun CustomConnector.toDefinition(): CustomConnectorDefinition {
    val domainOAuthConfig = oauthConfig?.let { wire ->
        CustomConnectorOAuthConfig(
            providerAdapter =
                when (wire.providerAdapter) {
                    WireCustomConnectorOauthProviderAdapter.STANDARD ->
                        CustomConnectorOAuthProviderAdapter.Standard
                    WireCustomConnectorOauthProviderAdapter.FEISHU ->
                        CustomConnectorOAuthProviderAdapter.Feishu
                    WireCustomConnectorOauthProviderAdapter.TEAMS ->
                        CustomConnectorOAuthProviderAdapter.Teams
                },
            clientId = wire.clientId,
            authorizationUrl = wire.authorizationUrl,
            tokenUrl = wire.tokenUrl,
            tokenEndpointAuthMethod =
                when (wire.tokenEndpointAuthMethod) {
                    WireCustomConnectorOauthTokenEndpointAuthMethod.NONE ->
                        CustomConnectorOAuthTokenEndpointAuthMethod.None
                    WireCustomConnectorOauthTokenEndpointAuthMethod.CLIENT_SECRET_BASIC ->
                        CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretBasic
                    WireCustomConnectorOauthTokenEndpointAuthMethod.CLIENT_SECRET_POST ->
                        CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost
                },
            pkceMethod =
                when (wire.pkceMethod) {
                    WireCustomConnectorOauthPkceMethod.NONE -> CustomConnectorOAuthPkceMethod.None
                    WireCustomConnectorOauthPkceMethod.S256 -> CustomConnectorOAuthPkceMethod.S256
                },
            scopes = wire.scopes,
            authorizationParams = wire.authorizationParams,
        )
    }
    val integrationManaged =
        domainOAuthConfig?.providerAdapter == CustomConnectorOAuthProviderAdapter.Feishu ||
            domainOAuthConfig?.providerAdapter == CustomConnectorOAuthProviderAdapter.Teams
    val isConnected = connected
    val missing = missingRequiredFields
    val configured = configuredFieldKeys
    val managedStatus =
        if (integrationManaged && isConnected != null && missing != null && configured != null) {
            CustomConnectorManagedStatus(
                connected = isConnected,
                connectedAccountId = connectedAccountId,
                missingRequiredFields = missing,
                configuredFieldKeys = configured,
            )
        } else null
    return CustomConnectorDefinition(
        id = id,
        slug = slug,
        displayName = displayName,
        iconDataUrl = iconDataUrl,
        authMode =
            when (authMode) {
                WireCustomConnectorAuthMode.NONE -> CustomConnectorAuthMode.None
                WireCustomConnectorAuthMode.MANUAL -> CustomConnectorAuthMode.Manual
                WireCustomConnectorAuthMode.OAUTH -> CustomConnectorAuthMode.OAuth
                WireCustomConnectorAuthMode.AUTOMATIC -> CustomConnectorAuthMode.Automatic
            },
        fields =
            fields.map { field ->
                CustomConnectorField(
                    key = field.key,
                    label = field.label,
                    kind =
                        when (field.kind) {
                            WireCustomConnectorFieldKind.SECRET -> CustomConnectorFieldKind.Secret
                            WireCustomConnectorFieldKind.VARIABLE ->
                                CustomConnectorFieldKind.Variable
                        },
                    required = field.required,
                    description = field.description,
                )
            },
        integrationManaged = integrationManaged,
        managedStatus = managedStatus,
        updatedAt = Instant.parse(updatedAt),
        kind =
            when (kind) {
                WireCustomConnectorKind.HTTP -> CustomConnectorKind.Http
                WireCustomConnectorKind.MCP -> CustomConnectorKind.Mcp
            },
        endpoint = endpoint,
        prefixTemplates = prefixTemplates,
        access =
            access?.let { wireAccess ->
                CustomConnectorAccess(
                    mode =
                        when (wireAccess.mode) {
                            WireCustomConnectorAccessMode.PRIVATE ->
                                CustomConnectorAccessMode.Private
                            WireCustomConnectorAccessMode.VIEWER -> CustomConnectorAccessMode.Viewer
                            WireCustomConnectorAccessMode.EDITOR -> CustomConnectorAccessMode.Editor
                        },
                    owner = wireAccess.owner,
                )
            },
        headerInjections =
            headerInjections.map { injection ->
                CustomConnectorHeaderInjection(injection.name, injection.valueTemplate)
            },
        queryInjections =
            queryInjections.map { injection ->
                CustomConnectorQueryInjection(injection.name, injection.valueTemplate)
            },
        oauthConfig = domainOAuthConfig,
    )
}

private fun CustomConnectorWriteInput.toCreateRequest(): CustomConnectorCreateRequest {
    val wireIcon = iconUpdate.toWire()
    val wireFields = fields.map(CustomConnectorField::toWireInput)
    val wireHeaders = headerInjections.map(CustomConnectorHeaderInjection::toWireInput)
    val wireQueries = queryInjections.map(CustomConnectorQueryInjection::toWireInput)
    val wireAuthMode = authMode.toWireInput()
    val wireOAuth = oauthConfig?.toWireInput()
    return when (kind) {
        CustomConnectorKind.Mcp ->
            CustomConnectorCreateRequestVariant1(
                iconDataUrl = wireIcon,
                displayName = displayName,
                fields = wireFields,
                headerInjections = wireHeaders,
                queryInjections = wireQueries,
                authMode = wireAuthMode,
                oauthConfig = wireOAuth,
                storageVersion = 1L,
                kind = CustomConnectorCreateRequestVariant1Kind.MCP,
                endpoint = checkNotNull(endpoint),
                transport = CustomConnectorCreateRequestVariant1Transport.STREAMABLE_HTTP,
            )
        CustomConnectorKind.Http ->
            CustomConnectorCreateRequestVariant2(
                iconDataUrl = wireIcon,
                displayName = displayName,
                fields = wireFields,
                headerInjections = wireHeaders,
                queryInjections = wireQueries,
                authMode = wireAuthMode,
                oauthConfig = wireOAuth,
                storageVersion = 1L,
                kind = CustomConnectorCreateRequestVariant2Kind.HTTP,
                prefixTemplates = prefixTemplates,
            )
    }
}

private fun CustomConnectorWriteInput.toUpdateRequest(): CustomConnectorUpdateRequest {
    val wireIcon = iconUpdate.toWire()
    val wireFields = fields.map(CustomConnectorField::toWireInput)
    val wireHeaders = headerInjections.map(CustomConnectorHeaderInjection::toWireInput)
    val wireQueries = queryInjections.map(CustomConnectorQueryInjection::toWireInput)
    val wireAuthMode = authMode.toWireInput()
    val wireOAuth = oauthConfig?.toWireInput()
    return when (kind) {
        CustomConnectorKind.Mcp ->
            CustomConnectorUpdateRequestVariant1(
                iconDataUrl = wireIcon,
                displayName = displayName,
                fields = wireFields,
                headerInjections = wireHeaders,
                queryInjections = wireQueries,
                authMode = wireAuthMode,
                oauthConfig = wireOAuth,
                kind = CustomConnectorUpdateRequestVariant1Kind.MCP,
                endpoint = checkNotNull(endpoint),
                transport = CustomConnectorUpdateRequestVariant1Transport.STREAMABLE_HTTP,
            )
        CustomConnectorKind.Http ->
            CustomConnectorUpdateRequestVariant2(
                iconDataUrl = wireIcon,
                displayName = displayName,
                fields = wireFields,
                headerInjections = wireHeaders,
                queryInjections = wireQueries,
                authMode = wireAuthMode,
                oauthConfig = wireOAuth,
                kind = CustomConnectorUpdateRequestVariant2Kind.HTTP,
                prefixTemplates = prefixTemplates,
            )
    }
}

private fun CustomConnectorIconUpdate.toWire(): CanonicalOptional<String?> =
    when (this) {
        CustomConnectorIconUpdate.Unchanged -> CanonicalOptional.Absent
        CustomConnectorIconUpdate.Remove -> CanonicalOptional.Present(null)
        is CustomConnectorIconUpdate.Set -> CanonicalOptional.Present(dataUrl)
    }

private fun CustomConnectorAuthMode.toWireInput(): CustomConnectorAuthModeInput =
    when (this) {
        CustomConnectorAuthMode.None -> CustomConnectorAuthModeInput.NONE
        CustomConnectorAuthMode.Manual -> CustomConnectorAuthModeInput.MANUAL
        CustomConnectorAuthMode.OAuth -> CustomConnectorAuthModeInput.OAUTH
        CustomConnectorAuthMode.Automatic -> CustomConnectorAuthModeInput.AUTOMATIC
    }

private fun CustomConnectorField.toWireInput(): CustomConnectorFieldInput =
    CustomConnectorFieldInput(
        key = key,
        label = label,
        kind =
            when (kind) {
                CustomConnectorFieldKind.Secret -> CustomConnectorFieldInputKind.SECRET
                CustomConnectorFieldKind.Variable -> CustomConnectorFieldInputKind.VARIABLE
            },
        required = required,
        description = description,
    )

private fun CustomConnectorHeaderInjection.toWireInput(): CustomConnectorHeaderInjectionInput =
    CustomConnectorHeaderInjectionInput(name = name, valueTemplate = valueTemplate)

private fun CustomConnectorQueryInjection.toWireInput(): CustomConnectorQueryInjectionInput =
    CustomConnectorQueryInjectionInput(name = name, valueTemplate = valueTemplate)

private fun CustomConnectorOAuthWriteInput.toWireInput(): CustomConnectorOauthConfigInput =
    CustomConnectorOauthConfigInput(
        providerAdapter =
            when (providerAdapter) {
                CustomConnectorOAuthProviderAdapter.Standard ->
                    CustomConnectorOauthProviderAdapterInput.STANDARD
                CustomConnectorOAuthProviderAdapter.Feishu ->
                    CustomConnectorOauthProviderAdapterInput.FEISHU
                CustomConnectorOAuthProviderAdapter.Teams ->
                    CustomConnectorOauthProviderAdapterInput.TEAMS
            },
        clientId = clientId,
        authorizationUrl = authorizationUrl,
        tokenUrl = tokenUrl,
        tokenEndpointAuthMethod =
            when (tokenEndpointAuthMethod) {
                CustomConnectorOAuthTokenEndpointAuthMethod.None ->
                    CustomConnectorOauthTokenEndpointAuthMethodInput.NONE
                CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretBasic ->
                    CustomConnectorOauthTokenEndpointAuthMethodInput.CLIENT_SECRET_BASIC
                CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost ->
                    CustomConnectorOauthTokenEndpointAuthMethodInput.CLIENT_SECRET_POST
            },
        pkceMethod =
            when (pkceMethod) {
                CustomConnectorOAuthPkceMethod.None -> CustomConnectorOauthPkceMethodInput.NONE
                CustomConnectorOAuthPkceMethod.S256 -> CustomConnectorOauthPkceMethodInput.S256
            },
        scopes = scopes,
        authorizationParams = authorizationParams,
        clientSecret = clientSecret,
    )
