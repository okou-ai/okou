package ai.okou.android.connectors

import ai.okou.android.canAdoptConfirmedForm
import ai.okou.android.replaceTextPreservingSelection
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.structuralEqualityPolicy
import java.util.Locale
import java.util.UUID

internal const val CUSTOM_CONNECTOR_DISPLAY_NAME_LIMIT = 128
internal const val CUSTOM_CONNECTOR_MCP_ENDPOINT_LIMIT = 2048
internal const val CUSTOM_CONNECTOR_INJECTION_NAME_LIMIT = 128
internal const val CUSTOM_CONNECTOR_INJECTION_TEMPLATE_LIMIT = 2048
internal const val CUSTOM_CONNECTOR_OAUTH_CLIENT_ID_LIMIT = 255
internal const val CUSTOM_CONNECTOR_OAUTH_CLIENT_SECRET_LIMIT = 4096
internal const val CUSTOM_CONNECTOR_OAUTH_URL_LIMIT = 2048
internal const val CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT = 2048
internal const val CUSTOM_CONNECTOR_OAUTH_SCOPES_MAX_COUNT = 100
internal const val CUSTOM_CONNECTOR_OAUTH_SCOPE_MAX_LENGTH = 256

private const val DEFAULT_HEADER_NAME = "Authorization"
private const val DEFAULT_HEADER_TEMPLATE = "Bearer {{secret}}"
private const val DEFAULT_QUERY_NAME = "api_key"
private const val DEFAULT_QUERY_TEMPLATE = "{{secret}}"
private const val SECRET_SHORT_PLACEHOLDER = "{{secret}}"
private const val SECRET_FULL_PLACEHOLDER = "{{secrets.secret}}"

internal fun expandedInjectionTemplateLength(rawTemplate: String): Int =
    rawTemplate.replace(SECRET_SHORT_PLACEHOLDER, SECRET_FULL_PLACEHOLDER).length

private val SECRET_FIELD_TEMPLATE_REGEX = Regex("""\{\{\s*secrets\.secret\s*\}\}""")
private val WHITESPACE_SPLIT_REGEX = Regex("""\s+""")
private val KNOWN_OAUTH_PARAM_KEYS = setOf("access_type", "audience", "prompt", "resource")

private val DEFAULT_SECRET_FIELD =
    CustomConnectorField(
        key = "secret",
        label = "Secret",
        kind = CustomConnectorFieldKind.Secret,
        required = true,
        description = "API credential",
    )

private val DEFAULT_OAUTH_HEADER_INJECTION =
    CustomConnectorHeaderInjection(
        name = "Authorization",
        valueTemplate = "Bearer {{oauth.access_token}}",
    )

enum class CustomConnectorInjectionTarget {
    Header,
    Query,
}

enum class CustomConnectorSaveProblem {
    InvalidPrefix,
    Unavailable,
    Forbidden,
    Network,
    Failed,
    Unconfirmed,
}

class CustomConnectorInjectionRow(
    val id: String,
    target: CustomConnectorInjectionTarget,
    name: String,
    valueTemplate: String,
) {
    var target by mutableStateOf(target)
    val nameState = TextFieldState(name)
    val valueTemplateState = TextFieldState(valueTemplate)
}

internal fun CustomConnectorDefinition.hasEditableApiDefinition(): Boolean {
    if (authMode != CustomConnectorAuthMode.Manual || fields.size != 1) return false
    val field = fields[0]
    if (field.key != "secret" || field.kind != CustomConnectorFieldKind.Secret || !field.required) {
        return false
    }
    return (headerInjections.asSequence().map { it.valueTemplate } +
            queryInjections.asSequence().map { it.valueTemplate })
        .any { SECRET_FIELD_TEMPLATE_REGEX.containsMatchIn(it) }
}

internal val CustomConnectorDefinition.hasAdvancedApiDefinition: Boolean
    get() = authMode == CustomConnectorAuthMode.Manual && !hasEditableApiDefinition()

private data class InjectionSnapshot(
    val target: CustomConnectorInjectionTarget,
    val name: String,
    val valueTemplate: String,
)

private data class FormRawSnapshot(
    val kind: CustomConnectorKind,
    val displayName: String,
    val iconDataUrl: String?,
    val prefixesRaw: String,
    val mcpEndpoint: String,
    val authMode: CustomConnectorAuthMode?,
    val injections: List<InjectionSnapshot>,
    val oauthAuthorizationUrl: String,
    val oauthTokenUrl: String,
    val oauthClientId: String,
    val oauthClientSecret: String,
    val oauthScopesRaw: String,
    val oauthClientAuth: CustomConnectorOAuthTokenEndpointAuthMethod,
    val oauthPkce: CustomConnectorOAuthPkceMethod,
    val oauthResource: String,
    val oauthAudience: String,
    val oauthAccessType: String,
    val oauthPrompt: String,
)

private data class FormCanonicalSnapshot(
    val kind: CustomConnectorKind,
    val displayName: String,
    val iconDataUrl: String?,
    val prefixes: List<String>,
    val mcpEndpoint: String,
    val authMode: CustomConnectorAuthMode?,
    val injections: List<InjectionSnapshot>,
    val oauthAuthorizationUrl: String,
    val oauthTokenUrl: String,
    val oauthClientId: String,
    val oauthClientSecret: String,
    val oauthScopes: List<String>,
    val oauthClientAuth: CustomConnectorOAuthTokenEndpointAuthMethod,
    val oauthPkce: CustomConnectorOAuthPkceMethod,
    val oauthResource: String,
    val oauthAudience: String,
    val oauthAccessType: String,
    val oauthPrompt: String,
)

class CustomConnectorEditorSession
private constructor(
    val editingId: String?,
    initialBaseline: CustomConnectorDefinition?,
) {
    val isEditing: Boolean
        get() = editingId != null

    val isCreate: Boolean
        get() = editingId == null

    var baseline by mutableStateOf(initialBaseline)
        private set

    var kind by mutableStateOf(initialBaseline?.kind ?: CustomConnectorKind.Http)
        private set

    var iconDataUrl by mutableStateOf(initialBaseline?.iconDataUrl)
        private set

    var authMode by mutableStateOf(initialBaseline?.authMode)
        private set

    var oauthClientAuth by
        mutableStateOf(
            initialBaseline?.oauthConfig?.tokenEndpointAuthMethod
                ?: CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost,
        )
        private set

    var oauthPkce by
        mutableStateOf(
            initialBaseline?.oauthConfig?.pkceMethod ?: CustomConnectorOAuthPkceMethod.S256,
        )
        private set

    var oauthOptionsExpanded by mutableStateOf(false)

    val displayName = TextFieldState(initialBaseline?.displayName.orEmpty())
    val prefixesRaw =
        TextFieldState(
            if (initialBaseline?.kind == CustomConnectorKind.Http) {
                initialBaseline.prefixTemplates.joinToString("\n")
            } else "",
        )
    val mcpEndpoint =
        TextFieldState(
            if (initialBaseline?.kind == CustomConnectorKind.Mcp) {
                initialBaseline.endpoint.orEmpty()
            } else "",
        )
    val injections = mutableStateListOf<CustomConnectorInjectionRow>()

    val oauthAuthorizationUrl =
        TextFieldState(initialBaseline?.oauthConfig?.authorizationUrl.orEmpty())
    val oauthTokenUrl = TextFieldState(initialBaseline?.oauthConfig?.tokenUrl.orEmpty())
    val oauthClientId = TextFieldState(initialBaseline?.oauthConfig?.clientId.orEmpty())
    val oauthClientSecret = TextFieldState("")
    val oauthScopesRaw =
        TextFieldState(initialBaseline?.oauthConfig?.scopes?.joinToString("\n").orEmpty())
    val oauthResource =
        TextFieldState(initialBaseline?.oauthConfig?.authorizationParams?.get("resource").orEmpty())
    val oauthAudience =
        TextFieldState(initialBaseline?.oauthConfig?.authorizationParams?.get("audience").orEmpty())
    val oauthAccessType =
        TextFieldState(
            initialBaseline?.oauthConfig?.authorizationParams?.get("access_type").orEmpty(),
        )
    val oauthPrompt =
        TextFieldState(initialBaseline?.oauthConfig?.authorizationParams?.get("prompt").orEmpty())

    internal val prefixes by prefixesRaw.parsedList(::splitNonEmptyLines)
    internal val oauthScopes by oauthScopesRaw.parsedList(::splitWhitespaceTokens)

    private var initialRawSnapshot by mutableStateOf(rawSnapshotFrom(initialBaseline))
    private var baselineCanonicalSnapshot by mutableStateOf(canonicalSnapshotFrom(initialBaseline))

    init {
        injections.addAll(initialInjectionsFor(initialBaseline))
    }

    val advancedApiPreserved: Boolean
        get() =
            baseline?.hasAdvancedApiDefinition == true && authMode == CustomConnectorAuthMode.Manual

    val hasDuplicateInjections: Boolean by
        derivedStateOf(structuralEqualityPolicy()) {
            !advancedApiPreserved && hasDuplicateInjectionNames(injections)
        }

    val hasSecretPlaceholder: Boolean by
        derivedStateOf(structuralEqualityPolicy()) {
            advancedApiPreserved ||
                injections.any {
                    it.valueTemplateState.text.toString().contains(SECRET_SHORT_PLACEHOLDER)
                }
        }

    val canKeepStoredClientSecret: Boolean by
        derivedStateOf(structuralEqualityPolicy()) {
            val current = baseline?.oauthConfig ?: return@derivedStateOf false
            current.tokenEndpointAuthMethod != CustomConnectorOAuthTokenEndpointAuthMethod.None &&
                oauthClientAuth != CustomConnectorOAuthTokenEndpointAuthMethod.None &&
                current.clientId == oauthClientId.text.toString().trim() &&
                current.authorizationUrl == oauthAuthorizationUrl.text.toString().trim() &&
                current.tokenUrl == oauthTokenUrl.text.toString().trim() &&
                current.tokenEndpointAuthMethod == oauthClientAuth
        }

    val requiresClientSecretReentry: Boolean by
        derivedStateOf(structuralEqualityPolicy()) {
            val current = baseline?.oauthConfig ?: return@derivedStateOf false
            authMode == CustomConnectorAuthMode.OAuth &&
                oauthClientAuth != CustomConnectorOAuthTokenEndpointAuthMethod.None &&
                current.tokenEndpointAuthMethod !=
                    CustomConnectorOAuthTokenEndpointAuthMethod.None &&
                !canKeepStoredClientSecret &&
                oauthClientSecret.text.toString().trim().isEmpty()
        }

    val hasRawChanges: Boolean by
        derivedStateOf(structuralEqualityPolicy()) { currentRawSnapshot() != initialRawSnapshot }

    val hasSubmittableChanges: Boolean by
        derivedStateOf(structuralEqualityPolicy()) {
            !isEditing || currentCanonicalSnapshot() != baselineCanonicalSnapshot
        }

    val isDirty: Boolean
        get() = if (isEditing) hasSubmittableChanges else hasRawChanges

    val hasValidInput: Boolean by
        derivedStateOf(structuralEqualityPolicy()) {
            val connectorKind = baseline?.kind ?: kind
            val trimmedName = displayName.text.toString().trim()
            if (trimmedName.isEmpty() || trimmedName.length > CUSTOM_CONNECTOR_DISPLAY_NAME_LIMIT) {
                return@derivedStateOf false
            }
            when (connectorKind) {
                CustomConnectorKind.Http -> if (prefixes.isEmpty()) return@derivedStateOf false
                CustomConnectorKind.Mcp -> {
                    val trimmedEndpoint = mcpEndpoint.text.toString().trim()
                    if (
                        trimmedEndpoint.isEmpty() ||
                            trimmedEndpoint.length > CUSTOM_CONNECTOR_MCP_ENDPOINT_LIMIT
                    ) {
                        return@derivedStateOf false
                    }
                }
            }
            val mode = authMode ?: return@derivedStateOf false
            when (mode) {
                CustomConnectorAuthMode.None -> true
                CustomConnectorAuthMode.Automatic -> connectorKind == CustomConnectorKind.Mcp
                CustomConnectorAuthMode.Manual -> {
                    if (advancedApiPreserved) return@derivedStateOf true
                    if (injections.isEmpty()) return@derivedStateOf false
                    val rowsValid = injections.all { row ->
                        val trimmedKey = row.nameState.text.toString().trim()
                        val rawTemplate = row.valueTemplateState.text.toString()
                        trimmedKey.isNotEmpty() &&
                            trimmedKey.length <= CUSTOM_CONNECTOR_INJECTION_NAME_LIMIT &&
                            rawTemplate.trim().isNotEmpty() &&
                            expandedInjectionTemplateLength(rawTemplate) <=
                                CUSTOM_CONNECTOR_INJECTION_TEMPLATE_LIMIT
                    }
                    rowsValid && hasSecretPlaceholder && !hasDuplicateInjections
                }
                CustomConnectorAuthMode.OAuth -> {
                    val authUrl = oauthAuthorizationUrl.text.toString().trim()
                    val tokenUrl = oauthTokenUrl.text.toString().trim()
                    val clientId = oauthClientId.text.toString().trim()
                    val clientSecret = oauthClientSecret.text.toString()
                    val scopes = oauthScopes
                    val paramsValid =
                        oauthResource.text.toString().trim().length <=
                            CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT &&
                            oauthAudience.text.toString().trim().length <=
                                CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT &&
                            oauthAccessType.text.toString().trim().length <=
                                CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT &&
                            oauthPrompt.text.toString().trim().length <=
                                CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT
                    authUrl.isNotEmpty() &&
                        authUrl.length <= CUSTOM_CONNECTOR_OAUTH_URL_LIMIT &&
                        tokenUrl.isNotEmpty() &&
                        tokenUrl.length <= CUSTOM_CONNECTOR_OAUTH_URL_LIMIT &&
                        clientId.isNotEmpty() &&
                        clientId.length <= CUSTOM_CONNECTOR_OAUTH_CLIENT_ID_LIMIT &&
                        scopes.size <= CUSTOM_CONNECTOR_OAUTH_SCOPES_MAX_COUNT &&
                        scopes.all { it.length <= CUSTOM_CONNECTOR_OAUTH_SCOPE_MAX_LENGTH } &&
                        paramsValid &&
                        clientSecret.length <= CUSTOM_CONNECTOR_OAUTH_CLIENT_SECRET_LIMIT &&
                        (oauthClientAuth == CustomConnectorOAuthTokenEndpointAuthMethod.None ||
                            canKeepStoredClientSecret ||
                            clientSecret.trim().isNotEmpty())
                }
            }
        }

    val canSubmit: Boolean
        get() = hasValidInput && (!isEditing || hasSubmittableChanges)

    fun selectKind(nextKind: CustomConnectorKind) {
        if (isEditing || kind == nextKind) return
        kind = nextKind
        authMode =
            when {
                nextKind == CustomConnectorKind.Mcp && authMode == null ->
                    CustomConnectorAuthMode.Automatic
                nextKind == CustomConnectorKind.Http &&
                    authMode == CustomConnectorAuthMode.Automatic -> null
                else -> authMode
            }
    }

    fun selectAuthMode(nextMode: CustomConnectorAuthMode) {
        if (
            nextMode == CustomConnectorAuthMode.Automatic &&
                (baseline?.kind ?: kind) != CustomConnectorKind.Mcp
        ) {
            return
        }
        if (authMode != nextMode) {
            if (authMode == CustomConnectorAuthMode.OAuth) {
                clearSensitiveInput()
            }
            authMode = nextMode
        }
    }

    fun setIcon(dataUrl: String?) {
        iconDataUrl = dataUrl
    }

    fun clearSensitiveInput() {
        if (oauthClientSecret.text.isNotEmpty()) {
            oauthClientSecret.edit { replace(0, length, "") }
        }
    }

    fun selectOAuthClientAuth(nextMethod: CustomConnectorOAuthTokenEndpointAuthMethod) {
        oauthClientAuth = nextMethod
        if (nextMethod == CustomConnectorOAuthTokenEndpointAuthMethod.None) {
            oauthPkce = CustomConnectorOAuthPkceMethod.S256
            clearSensitiveInput()
        }
    }

    fun selectOAuthPkce(nextPkce: CustomConnectorOAuthPkceMethod) {
        if (oauthClientAuth == CustomConnectorOAuthTokenEndpointAuthMethod.None) {
            oauthPkce = CustomConnectorOAuthPkceMethod.S256
            return
        }
        oauthPkce = nextPkce
    }

    fun addInjection() {
        injections.add(
            CustomConnectorInjectionRow(
                id = UUID.randomUUID().toString(),
                target = CustomConnectorInjectionTarget.Header,
                name = "",
                valueTemplate = "",
            ),
        )
    }

    fun removeInjection(id: String) {
        if (injections.size <= 1) return
        injections.removeAll { it.id == id }
    }

    fun setInjectionTarget(id: String, nextTarget: CustomConnectorInjectionTarget) {
        val row = injections.find { it.id == id } ?: return
        if (row.target == nextTarget) return
        val currentName = row.nameState.text.toString()
        val currentTemplate = row.valueTemplateState.text.toString()
        row.target = nextTarget
        if (
            nextTarget == CustomConnectorInjectionTarget.Query &&
                currentName == DEFAULT_HEADER_NAME &&
                currentTemplate == DEFAULT_HEADER_TEMPLATE
        ) {
            row.nameState.replaceTextPreservingSelection(DEFAULT_QUERY_NAME)
            row.valueTemplateState.replaceTextPreservingSelection(DEFAULT_QUERY_TEMPLATE)
        } else if (
            nextTarget == CustomConnectorInjectionTarget.Header &&
                currentName == DEFAULT_QUERY_NAME &&
                currentTemplate == DEFAULT_QUERY_TEMPLATE
        ) {
            row.nameState.replaceTextPreservingSelection(DEFAULT_HEADER_NAME)
            row.valueTemplateState.replaceTextPreservingSelection(DEFAULT_HEADER_TEMPLATE)
        }
    }

    internal fun buildWriteInput(): CustomConnectorWriteInput {
        val connector = baseline
        val connectorKind = connector?.kind ?: kind
        val mode = authMode ?: CustomConnectorAuthMode.Manual
        val iconUpdate =
            when {
                iconDataUrl == connector?.iconDataUrl -> CustomConnectorIconUpdate.Unchanged
                iconDataUrl == null -> CustomConnectorIconUpdate.Remove
                else -> CustomConnectorIconUpdate.Set(checkNotNull(iconDataUrl))
            }
        val fields: List<CustomConnectorField>
        val headerInjections: List<CustomConnectorHeaderInjection>
        val queryInjections: List<CustomConnectorQueryInjection>
        when (mode) {
            CustomConnectorAuthMode.None -> {
                fields =
                    if (connector?.authMode == CustomConnectorAuthMode.None) connector.fields
                    else emptyList()
                headerInjections = emptyList()
                queryInjections = emptyList()
            }
            CustomConnectorAuthMode.Automatic -> {
                fields = emptyList()
                headerInjections = emptyList()
                queryInjections = emptyList()
            }
            CustomConnectorAuthMode.Manual -> {
                if (connector != null && connector.hasAdvancedApiDefinition) {
                    fields = connector.fields
                    headerInjections = connector.headerInjections
                    queryInjections = connector.queryInjections
                } else {
                    fields =
                        if (connector?.hasEditableApiDefinition() == true) connector.fields
                        else listOf(DEFAULT_SECRET_FIELD)
                    val builtHeaders = mutableListOf<CustomConnectorHeaderInjection>()
                    val builtQueries = mutableListOf<CustomConnectorQueryInjection>()
                    for (row in injections) {
                        val name = row.nameState.text.toString().trim()
                        val template =
                            row.valueTemplateState.text
                                .toString()
                                .replace(SECRET_SHORT_PLACEHOLDER, SECRET_FULL_PLACEHOLDER)
                        when (row.target) {
                            CustomConnectorInjectionTarget.Header ->
                                builtHeaders += CustomConnectorHeaderInjection(name, template)
                            CustomConnectorInjectionTarget.Query ->
                                builtQueries += CustomConnectorQueryInjection(name, template)
                        }
                    }
                    headerInjections = builtHeaders
                    queryInjections = builtQueries
                }
            }
            CustomConnectorAuthMode.OAuth -> {
                if (connector?.authMode == CustomConnectorAuthMode.OAuth) {
                    fields = connector.fields
                    headerInjections = connector.headerInjections
                    queryInjections = connector.queryInjections
                } else {
                    fields = emptyList()
                    headerInjections = listOf(DEFAULT_OAUTH_HEADER_INJECTION)
                    queryInjections = emptyList()
                }
            }
        }
        val oauthWrite =
            if (mode == CustomConnectorAuthMode.OAuth) {
                val secretValue =
                    oauthClientSecret.text.toString().takeIf {
                        oauthClientAuth != CustomConnectorOAuthTokenEndpointAuthMethod.None &&
                            it.trim().isNotEmpty()
                    }
                CustomConnectorOAuthWriteInput(
                    providerAdapter =
                        connector?.oauthConfig?.providerAdapter
                            ?: CustomConnectorOAuthProviderAdapter.Standard,
                    clientId = oauthClientId.text.toString().trim(),
                    authorizationUrl = oauthAuthorizationUrl.text.toString().trim(),
                    tokenUrl = oauthTokenUrl.text.toString().trim(),
                    tokenEndpointAuthMethod = oauthClientAuth,
                    pkceMethod =
                        if (oauthClientAuth == CustomConnectorOAuthTokenEndpointAuthMethod.None) {
                            CustomConnectorOAuthPkceMethod.S256
                        } else oauthPkce,
                    scopes = oauthScopes,
                    authorizationParams = buildOAuthAuthorizationParams(connector),
                    clientSecret = secretValue,
                )
            } else null
        return CustomConnectorWriteInput(
            kind = connectorKind,
            displayName = displayName.text.toString().trim(),
            iconUpdate = iconUpdate,
            prefixTemplates =
                if (connectorKind == CustomConnectorKind.Http) prefixes else emptyList(),
            endpoint =
                if (connectorKind == CustomConnectorKind.Mcp) {
                    mcpEndpoint.text.toString().trim()
                } else null,
            authMode = mode,
            fields = fields,
            headerInjections = headerInjections,
            queryInjections = queryInjections,
            oauthConfig = oauthWrite,
        )
    }

    internal fun disconnectsOAuthConnections(input: CustomConnectorWriteInput): Boolean {
        val connector = baseline ?: return false
        if (connector.authMode != CustomConnectorAuthMode.OAuth) return false
        val routingChanged =
            when (connector.kind) {
                CustomConnectorKind.Mcp ->
                    input.kind != CustomConnectorKind.Mcp || connector.endpoint != input.endpoint
                CustomConnectorKind.Http ->
                    input.kind == CustomConnectorKind.Mcp ||
                        connector.prefixTemplates != input.prefixTemplates
            }
        if (input.authMode != CustomConnectorAuthMode.OAuth || routingChanged) return true
        val current = connector.oauthConfig
        val next = input.oauthConfig
        return current == null ||
            next == null ||
            next.clientSecret != null ||
            current.providerAdapter != next.providerAdapter ||
            current.clientId != next.clientId ||
            current.authorizationUrl != next.authorizationUrl ||
            current.tokenUrl != next.tokenUrl ||
            current.tokenEndpointAuthMethod != next.tokenEndpointAuthMethod ||
            current.pkceMethod != next.pkceMethod ||
            current.scopes != next.scopes ||
            current.authorizationParams != next.authorizationParams
    }

    internal fun receiveConfirmed(latest: CustomConnectorDefinition): Boolean {
        if (!isEditing || !latest.id.equals(editingId, ignoreCase = true)) return false
        return Snapshot.withMutableSnapshot {
            val previousBaseline = baseline
            if (latest == previousBaseline) return@withMutableSnapshot true
            val allTextFields = buildList {
                add(displayName)
                add(prefixesRaw)
                add(mcpEndpoint)
                add(oauthAuthorizationUrl)
                add(oauthTokenUrl)
                add(oauthClientId)
                add(oauthClientSecret)
                add(oauthScopesRaw)
                add(oauthResource)
                add(oauthAudience)
                add(oauthAccessType)
                add(oauthPrompt)
                for (row in injections) {
                    add(row.nameState)
                    add(row.valueTemplateState)
                }
            }
            val adopt = canAdoptConfirmedForm(hasRawChanges, *allTextFields.toTypedArray())
            baseline = latest
            initialRawSnapshot = rawSnapshotFrom(latest)
            baselineCanonicalSnapshot = canonicalSnapshotFrom(latest)
            if (adopt) {
                kind = latest.kind
                iconDataUrl = latest.iconDataUrl
                authMode = latest.authMode
                displayName.replaceTextPreservingSelection(latest.displayName)
                prefixesRaw.replaceTextPreservingSelection(
                    if (latest.kind == CustomConnectorKind.Http) {
                        latest.prefixTemplates.joinToString("\n")
                    } else "",
                )
                mcpEndpoint.replaceTextPreservingSelection(
                    if (latest.kind == CustomConnectorKind.Mcp) latest.endpoint.orEmpty() else "",
                )
                val injectionsChanged =
                    previousBaseline == null ||
                        latest.authMode != previousBaseline.authMode ||
                        latest.headerInjections != previousBaseline.headerInjections ||
                        latest.queryInjections != previousBaseline.queryInjections
                if (injectionsChanged) {
                    injections.clear()
                    injections.addAll(initialInjectionsFor(latest))
                }
                val oauth = latest.oauthConfig
                oauthAuthorizationUrl.replaceTextPreservingSelection(
                    oauth?.authorizationUrl.orEmpty(),
                )
                oauthTokenUrl.replaceTextPreservingSelection(oauth?.tokenUrl.orEmpty())
                oauthClientId.replaceTextPreservingSelection(oauth?.clientId.orEmpty())
                oauthClientSecret.replaceTextPreservingSelection("")
                oauthScopesRaw.replaceTextPreservingSelection(
                    oauth?.scopes?.joinToString("\n").orEmpty(),
                )
                oauthClientAuth =
                    oauth?.tokenEndpointAuthMethod
                        ?: CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost
                oauthPkce = oauth?.pkceMethod ?: CustomConnectorOAuthPkceMethod.S256
                oauthResource.replaceTextPreservingSelection(
                    oauth?.authorizationParams?.get("resource").orEmpty(),
                )
                oauthAudience.replaceTextPreservingSelection(
                    oauth?.authorizationParams?.get("audience").orEmpty(),
                )
                oauthAccessType.replaceTextPreservingSelection(
                    oauth?.authorizationParams?.get("access_type").orEmpty(),
                )
                oauthPrompt.replaceTextPreservingSelection(
                    oauth?.authorizationParams?.get("prompt").orEmpty(),
                )
            }
            true
        }
    }

    private fun buildOAuthAuthorizationParams(
        connector: CustomConnectorDefinition?,
    ): Map<String, String> = buildMap {
        connector?.oauthConfig?.authorizationParams?.forEach { (key, value) ->
            if (key !in KNOWN_OAUTH_PARAM_KEYS) put(key, value)
        }
        oauthAccessType.text.toString().trim().takeIf(String::isNotEmpty)?.let {
            put("access_type", it)
        }
        oauthAudience.text.toString().trim().takeIf(String::isNotEmpty)?.let {
            put("audience", it)
        }
        oauthPrompt.text.toString().trim().takeIf(String::isNotEmpty)?.let { put("prompt", it) }
        oauthResource.text.toString().trim().takeIf(String::isNotEmpty)?.let {
            put("resource", it)
        }
    }

    private fun currentRawSnapshot(): FormRawSnapshot =
        FormRawSnapshot(
            kind = baseline?.kind ?: kind,
            displayName = displayName.text.toString(),
            iconDataUrl = iconDataUrl,
            prefixesRaw = prefixesRaw.text.toString(),
            mcpEndpoint = mcpEndpoint.text.toString(),
            authMode = authMode,
            injections =
                injections.map {
                    InjectionSnapshot(
                        it.target,
                        it.nameState.text.toString(),
                        it.valueTemplateState.text.toString(),
                    )
                },
            oauthAuthorizationUrl = oauthAuthorizationUrl.text.toString(),
            oauthTokenUrl = oauthTokenUrl.text.toString(),
            oauthClientId = oauthClientId.text.toString(),
            oauthClientSecret = oauthClientSecret.text.toString(),
            oauthScopesRaw = oauthScopesRaw.text.toString(),
            oauthClientAuth = oauthClientAuth,
            oauthPkce = oauthPkce,
            oauthResource = oauthResource.text.toString(),
            oauthAudience = oauthAudience.text.toString(),
            oauthAccessType = oauthAccessType.text.toString(),
            oauthPrompt = oauthPrompt.text.toString(),
        )

    private fun currentCanonicalSnapshot(): FormCanonicalSnapshot {
        val activeKind = baseline?.kind ?: kind
        val activeMode = authMode
        return FormCanonicalSnapshot(
            kind = activeKind,
            displayName = displayName.text.toString().trim(),
            iconDataUrl = iconDataUrl,
            prefixes = if (activeKind == CustomConnectorKind.Http) prefixes else emptyList(),
            mcpEndpoint =
                if (activeKind == CustomConnectorKind.Mcp) mcpEndpoint.text.toString().trim()
                else "",
            authMode = activeMode,
            injections =
                if (activeMode == CustomConnectorAuthMode.Manual && !advancedApiPreserved) {
                    val canonical = injections.map {
                        InjectionSnapshot(
                            it.target,
                            it.nameState.text.toString().trim(),
                            it.valueTemplateState.text
                                .toString()
                                .replace(SECRET_SHORT_PLACEHOLDER, SECRET_FULL_PLACEHOLDER),
                        )
                    }
                    canonical.filter { it.target == CustomConnectorInjectionTarget.Header } +
                        canonical.filter { it.target == CustomConnectorInjectionTarget.Query }
                } else emptyList(),
            oauthAuthorizationUrl =
                if (activeMode == CustomConnectorAuthMode.OAuth) {
                    oauthAuthorizationUrl.text.toString().trim()
                } else "",
            oauthTokenUrl =
                if (activeMode == CustomConnectorAuthMode.OAuth) {
                    oauthTokenUrl.text.toString().trim()
                } else "",
            oauthClientId =
                if (activeMode == CustomConnectorAuthMode.OAuth) {
                    oauthClientId.text.toString().trim()
                } else "",
            oauthClientSecret =
                if (
                    activeMode == CustomConnectorAuthMode.OAuth &&
                        oauthClientAuth != CustomConnectorOAuthTokenEndpointAuthMethod.None
                ) {
                    oauthClientSecret.text.toString().takeIf { it.trim().isNotEmpty() }.orEmpty()
                } else "",
            oauthScopes =
                if (activeMode == CustomConnectorAuthMode.OAuth) oauthScopes else emptyList(),
            oauthClientAuth =
                if (activeMode == CustomConnectorAuthMode.OAuth) oauthClientAuth
                else CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost,
            oauthPkce =
                if (activeMode == CustomConnectorAuthMode.OAuth) {
                    if (oauthClientAuth == CustomConnectorOAuthTokenEndpointAuthMethod.None) {
                        CustomConnectorOAuthPkceMethod.S256
                    } else oauthPkce
                } else CustomConnectorOAuthPkceMethod.S256,
            oauthResource =
                if (activeMode == CustomConnectorAuthMode.OAuth) {
                    oauthResource.text.toString().trim()
                } else "",
            oauthAudience =
                if (activeMode == CustomConnectorAuthMode.OAuth) {
                    oauthAudience.text.toString().trim()
                } else "",
            oauthAccessType =
                if (activeMode == CustomConnectorAuthMode.OAuth) {
                    oauthAccessType.text.toString().trim()
                } else "",
            oauthPrompt =
                if (activeMode == CustomConnectorAuthMode.OAuth) {
                    oauthPrompt.text.toString().trim()
                } else "",
        )
    }

    companion object {
        fun forCreate(): CustomConnectorEditorSession =
            CustomConnectorEditorSession(editingId = null, initialBaseline = null)

        fun forEdit(connector: CustomConnectorDefinition): CustomConnectorEditorSession =
            CustomConnectorEditorSession(editingId = connector.id, initialBaseline = connector)

        private fun initialInjectionsFor(
            connector: CustomConnectorDefinition?,
        ): List<CustomConnectorInjectionRow> {
            if (connector == null || connector.authMode != CustomConnectorAuthMode.Manual) {
                return listOf(defaultHeaderRow())
            }
            val headers =
                connector.headerInjections.mapIndexed { index, injection ->
                    CustomConnectorInjectionRow(
                        id = "header-$index",
                        target = CustomConnectorInjectionTarget.Header,
                        name = injection.name,
                        valueTemplate =
                            SECRET_FIELD_TEMPLATE_REGEX.replace(
                                injection.valueTemplate,
                                SECRET_SHORT_PLACEHOLDER,
                            ),
                    )
                }
            val queries =
                connector.queryInjections.mapIndexed { index, injection ->
                    CustomConnectorInjectionRow(
                        id = "query-$index",
                        target = CustomConnectorInjectionTarget.Query,
                        name = injection.name,
                        valueTemplate =
                            SECRET_FIELD_TEMPLATE_REGEX.replace(
                                injection.valueTemplate,
                                SECRET_SHORT_PLACEHOLDER,
                            ),
                    )
                }
            return (headers + queries).ifEmpty { listOf(defaultHeaderRow()) }
        }

        private fun defaultHeaderRow(): CustomConnectorInjectionRow =
            CustomConnectorInjectionRow(
                id = "injection-0",
                target = CustomConnectorInjectionTarget.Header,
                name = DEFAULT_HEADER_NAME,
                valueTemplate = DEFAULT_HEADER_TEMPLATE,
            )

        private fun rawSnapshotFrom(connector: CustomConnectorDefinition?): FormRawSnapshot {
            val oauth = connector?.oauthConfig
            val rows =
                initialInjectionsFor(connector).map {
                    InjectionSnapshot(
                        it.target,
                        it.nameState.text.toString(),
                        it.valueTemplateState.text.toString(),
                    )
                }
            return FormRawSnapshot(
                kind = connector?.kind ?: CustomConnectorKind.Http,
                displayName = connector?.displayName.orEmpty(),
                iconDataUrl = connector?.iconDataUrl,
                prefixesRaw =
                    if (connector?.kind == CustomConnectorKind.Http) {
                        connector.prefixTemplates.joinToString("\n")
                    } else "",
                mcpEndpoint =
                    if (connector?.kind == CustomConnectorKind.Mcp) {
                        connector.endpoint.orEmpty()
                    } else "",
                authMode = connector?.authMode,
                injections = rows,
                oauthAuthorizationUrl = oauth?.authorizationUrl.orEmpty(),
                oauthTokenUrl = oauth?.tokenUrl.orEmpty(),
                oauthClientId = oauth?.clientId.orEmpty(),
                oauthClientSecret = "",
                oauthScopesRaw = oauth?.scopes?.joinToString("\n").orEmpty(),
                oauthClientAuth =
                    oauth?.tokenEndpointAuthMethod
                        ?: CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost,
                oauthPkce = oauth?.pkceMethod ?: CustomConnectorOAuthPkceMethod.S256,
                oauthResource = oauth?.authorizationParams?.get("resource").orEmpty(),
                oauthAudience = oauth?.authorizationParams?.get("audience").orEmpty(),
                oauthAccessType = oauth?.authorizationParams?.get("access_type").orEmpty(),
                oauthPrompt = oauth?.authorizationParams?.get("prompt").orEmpty(),
            )
        }

        private fun canonicalSnapshotFrom(
            connector: CustomConnectorDefinition?,
        ): FormCanonicalSnapshot {
            val activeKind = connector?.kind ?: CustomConnectorKind.Http
            val activeMode = connector?.authMode
            val oauth = connector?.oauthConfig
            val injections =
                if (
                    connector != null &&
                        activeMode == CustomConnectorAuthMode.Manual &&
                        !connector.hasAdvancedApiDefinition
                ) {
                    connector.headerInjections.map {
                        InjectionSnapshot(
                            CustomConnectorInjectionTarget.Header,
                            it.name.trim(),
                            SECRET_FIELD_TEMPLATE_REGEX.replace(
                                it.valueTemplate,
                                SECRET_FULL_PLACEHOLDER,
                            ),
                        )
                    } +
                        connector.queryInjections.map {
                            InjectionSnapshot(
                                CustomConnectorInjectionTarget.Query,
                                it.name.trim(),
                                SECRET_FIELD_TEMPLATE_REGEX.replace(
                                    it.valueTemplate,
                                    SECRET_FULL_PLACEHOLDER,
                                ),
                            )
                        }
                } else emptyList()
            return FormCanonicalSnapshot(
                kind = activeKind,
                displayName = connector?.displayName?.trim().orEmpty(),
                iconDataUrl = connector?.iconDataUrl,
                prefixes =
                    if (activeKind == CustomConnectorKind.Http) {
                        connector
                            ?.prefixTemplates
                            .orEmpty()
                            .map(String::trim)
                            .filter(String::isNotEmpty)
                    } else emptyList(),
                mcpEndpoint =
                    if (activeKind == CustomConnectorKind.Mcp) {
                        connector?.endpoint?.trim().orEmpty()
                    } else "",
                authMode = activeMode,
                injections = injections,
                oauthAuthorizationUrl =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.authorizationUrl?.trim().orEmpty()
                    } else "",
                oauthTokenUrl =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.tokenUrl?.trim().orEmpty()
                    } else "",
                oauthClientId =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.clientId?.trim().orEmpty()
                    } else "",
                oauthClientSecret = "",
                oauthScopes =
                    if (activeMode == CustomConnectorAuthMode.OAuth) oauth?.scopes.orEmpty()
                    else emptyList(),
                oauthClientAuth =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.tokenEndpointAuthMethod
                            ?: CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost
                    } else CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost,
                oauthPkce =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.pkceMethod ?: CustomConnectorOAuthPkceMethod.S256
                    } else CustomConnectorOAuthPkceMethod.S256,
                oauthResource =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.authorizationParams?.get("resource")?.trim().orEmpty()
                    } else "",
                oauthAudience =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.authorizationParams?.get("audience")?.trim().orEmpty()
                    } else "",
                oauthAccessType =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.authorizationParams?.get("access_type")?.trim().orEmpty()
                    } else "",
                oauthPrompt =
                    if (activeMode == CustomConnectorAuthMode.OAuth) {
                        oauth?.authorizationParams?.get("prompt")?.trim().orEmpty()
                    } else "",
            )
        }
    }
}

private fun TextFieldState.parsedList(parse: (String) -> List<String>): State<List<String>> {
    // Selection and IME composition can change without changing the text.
    val raw by derivedStateOf(structuralEqualityPolicy()) { text.toString() }
    return derivedStateOf(structuralEqualityPolicy()) { parse(raw) }
}

private fun splitNonEmptyLines(raw: String): List<String> =
    raw.split('\n').map(String::trim).filter(String::isNotEmpty)

private fun splitWhitespaceTokens(raw: String): List<String> =
    raw.split(WHITESPACE_SPLIT_REGEX).map(String::trim).filter(String::isNotEmpty).distinct()

internal fun hasDuplicateInjectionNames(rows: List<CustomConnectorInjectionRow>): Boolean {
    val headers = mutableSetOf<String>()
    val queries = mutableSetOf<String>()
    for (row in rows) {
        val name = row.nameState.text.toString().trim()
        if (name.isEmpty()) continue
        when (row.target) {
            CustomConnectorInjectionTarget.Header ->
                if (!headers.add(name.lowercase(Locale.ROOT))) return true
            CustomConnectorInjectionTarget.Query -> if (!queries.add(name)) return true
        }
    }
    return false
}
