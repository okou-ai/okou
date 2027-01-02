package ai.okou.android

import ai.okou.android.FixtureCustomConnector as Connector
import ai.okou.android.FixtureCustomOAuthConfig as OAuthConfig
import ai.okou.android.api.*
import ai.okou.android.connectors.ConnectorService
import java.io.Closeable
import java.net.ConnectException
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.time.*
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*

const val CONNECTOR_CALENDAR = "google-calendar"
const val CONNECTOR_CALENDAR_PRIMARY = "10000000-0000-4000-8000-000000000001"
const val CONNECTOR_CALENDAR_SECONDARY = "10000000-0000-4000-8000-000000000002"
const val CONNECTOR_SLACK_ACCOUNT = "10000000-0000-4000-8000-000000000003"
const val CONNECTOR_GMAIL_ACCOUNT = "10000000-0000-4000-8000-000000000004"
const val CONNECTOR_OAUTH_ATTEMPT = "20000000-0000-4000-8000-000000000001"
const val CONNECTOR_FALLBACK_OAUTH_ATTEMPT = "20000000-0000-4000-8000-000000000002"
const val CONNECTOR_AUTHORIZATION_URL = "https://provider.example/authorize?fixture=one"
const val CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID =
    "fixture-google-web-client.apps.googleusercontent.com"
const val CONNECTOR_GOOGLE_NATIVE_STATE = "android-https-v1:fixture-google-state"
const val CONNECTOR_GOOGLE_NATIVE_CODE = "4/0FixtureGoogleNativeCode"
const val CONNECTOR_DEVICE_ACCOUNT = "10000000-0000-4000-8000-000000000006"
const val CONNECTOR_DEVICE_EXAMPLE = "device-example"
const val CONNECTOR_MANUAL_EXAMPLE = "manual-example"
const val CONNECTOR_EXTERNAL_EXAMPLE = "external-example"
const val CONNECTOR_EXTERNAL_ACCOUNT = "10000000-0000-4000-8000-000000000007"
const val CONNECTOR_STRAVA_ACCOUNT = "10000000-0000-4000-8000-000000000008"
const val CONNECTOR_EXTRA_GOOGLE_ACCOUNT = "10000000-0000-4000-8000-000000000009"
const val CONNECTOR_STRAVA_MOBILE_URL =
    "https://www.strava.com/oauth/mobile/authorize?client_id=strava-client&redirect_uri=https%3A%2F%2Fapp.okou.ai%2Fconnectors%2Fstrava%2Fcallback&response_type=code&scope=read%2Cactivity%3Aread_all%2Cprofile%3Aread_all&state=android-https-v1%3Afixture-strava-state"
const val CONNECTOR_EXAMPLE_EXTERNAL_CODE = "fixture-authorization-code"
const val CONNECTOR_EXAMPLE_DEVICE_CODE = "ABCD-1234"
const val VALID_CUSTOM_CONNECTOR_PNG_DATA_URL =
    "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAQAAAAEACAYAAABccqhmAAACYklEQVR42u3UMQEAAAQAQems+geQgwIauOEK/PBR2QP8FCKAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYABgACKAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYABgACKAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYABgAEKAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYADAZQFSnyUYBkQwewAAAABJRU5ErkJggg=="
private const val DEVICE_POLL_PATH =
    "/api/connectors/$CONNECTOR_DEVICE_EXAMPLE/oauth/device/sessions/$CONNECTOR_OAUTH_ATTEMPT/poll"
private const val EXTERNAL_START_PATH =
    "/api/connectors/$CONNECTOR_EXTERNAL_EXAMPLE/external-code/sessions"
private const val EXTERNAL_COMPLETE_PATH = "$EXTERNAL_START_PATH/$CONNECTOR_OAUTH_ATTEMPT/complete"
private const val MANUAL_GRANT_PATH = "/api/connectors/$CONNECTOR_MANUAL_EXAMPLE/manual-grant"
private const val MANUAL_ACCOUNT = "10000000-0000-4000-8000-000000000005"

data class FixtureConnectorIcon(
    val asset: String,
    val invertInDarkMode: Boolean = false,
    val scale: Double? = null,
)

data class FixtureCustomField(
    val key: String,
    val label: String,
    val kind: String = "secret",
    val required: Boolean = true,
    val description: String? = null,
)

data class FixtureCustomInjection(val name: String, val valueTemplate: String)

private fun List<FixtureCustomInjection>.toJson() = buildJsonArray {
    for (injection in this@toJson) addJsonObject {
        put("name", injection.name)
        put("valueTemplate", injection.valueTemplate)
    }
}

data class FixtureCustomOAuthConfig(
    val providerAdapter: String = "standard",
    val clientId: String = "fixture-client-id",
    val authorizationUrl: String = "https://auth.example.com/oauth/authorize",
    val tokenUrl: String = "https://auth.example.com/oauth/token",
    val tokenEndpointAuthMethod: String = "client_secret_post",
    val pkceMethod: String = "S256",
    val scopes: List<String> = listOf("read"),
    val authorizationParams: Map<String, String> = emptyMap(),
)

data class FixtureCustomConnector(
    val id: String,
    val slug: String,
    val displayName: String,
    val kind: String = "http",
    val endpoint: String? = null,
    val prefixTemplates: List<String> = listOf("https://api.example.com"),
    val authMode: String = "manual",
    val providerAdapter: String? = if (authMode == "oauth") "standard" else null,
    val iconDataUrl: String? = null,
    val accessMode: String? = "private",
    val accessOwner: Boolean = true,
    val fields: List<FixtureCustomField> =
        if (authMode == "manual") listOf(FixtureCustomField("api_key", "API Key")) else emptyList(),
    val headerInjections: List<FixtureCustomInjection> = emptyList(),
    val queryInjections: List<FixtureCustomInjection> = emptyList(),
    val oauthConfig: OAuthConfig? = providerAdapter?.let { OAuthConfig(providerAdapter = it) },
    val managedConnected: Boolean = false,
    val managedAccountId: String? = null,
    val updatedAt: Instant = Instant.parse("2026-12-14T00:00:00Z"),
) {
    fun toJson(
        extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("updatedAt", updatedAt.toString())
        put("slug", slug)
        put("displayName", displayName)
        put("kind", kind)
        endpoint?.let { put("endpoint", it) }
        put("prefixTemplates", JsonArray(prefixTemplates.map(::JsonPrimitive)))
        if (accessMode != null && providerAdapter != "feishu") {
            putJsonObject("access") {
                put("mode", accessMode)
                put("owner", accessOwner)
            }
        }
        if (iconDataUrl != null) put("iconDataUrl", iconDataUrl)
        put("authMode", authMode)
        putJsonArray("fields") {
            for (field in fields) addJsonObject {
                put("key", field.key)
                put("label", field.label)
                put("kind", field.kind)
                put("required", field.required)
                field.description?.let { put("description", it) }
            }
        }
        put("headerInjections", headerInjections.toJson())
        put("queryInjections", queryInjections.toJson())
        val effectiveOAuth =
            oauthConfig ?: providerAdapter?.let { OAuthConfig(providerAdapter = it) }
        if (effectiveOAuth != null)
            putJsonObject("oauthConfig") {
                put("providerAdapter", effectiveOAuth.providerAdapter)
                put("clientId", effectiveOAuth.clientId)
                put("authorizationUrl", effectiveOAuth.authorizationUrl)
                put("tokenUrl", effectiveOAuth.tokenUrl)
                put("tokenEndpointAuthMethod", effectiveOAuth.tokenEndpointAuthMethod)
                put("pkceMethod", effectiveOAuth.pkceMethod)
                put("scopes", JsonArray(effectiveOAuth.scopes.map(::JsonPrimitive)))
                putJsonObject("authorizationParams") {
                    for ((k, v) in effectiveOAuth.authorizationParams) put(k, v)
                }
            }
        if (providerAdapter == "feishu") {
            put("connected", managedConnected)
            managedAccountId?.let { put("connectedAccountId", it) }
            put("missingRequiredFields", JsonArray(emptyList()))
            put("configuredFieldKeys", JsonArray(emptyList()))
        }
        for ((k, v) in extra) put(k, v)
    }
}

fun billingConnector(id: String) =
    Connector(
        id,
        "_billing_api",
        "Billing API",
        prefixTemplates = listOf("https://billing.internal/v1"),
    )

fun docsMcpConnector(id: String) =
    Connector(
        id,
        "_docs_mcp",
        "Docs MCP",
        kind = "mcp",
        endpoint = "https://mcp.internal/sse",
        prefixTemplates = emptyList(),
        authMode = "none",
    )

fun automaticMcpConnector(id: String, slug: String, endpoint: String) =
    docsMcpConnector(id)
        .copy(slug = slug, displayName = "Auto MCP", endpoint = endpoint, authMode = "automatic")

class ConnectorApiFixture(
    includeGrantExamples: Boolean = false,
    private val requireDeviceEnvironment: Boolean = false,
    includeStravaExample: Boolean = false,
    private val extraGoogleNativeConnectors: Map<String, List<String>> = emptyMap(),
    transportDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {
    private val https = FixtureHttpsServer()
    private val transport: ApiTransport
    val service: ConnectorService
    @Volatile var icons: Map<String, FixtureConnectorIcon> = emptyMap()
    @Volatile var discoveryRequested = CountDownLatch(1)
    @Volatile var discoveryGate: CountDownLatch? = null
    @Volatile var keywordDiscoveryRequested: CountDownLatch? = null
    @Volatile var keywordDiscoveryGate: CountDownLatch? = null
    @Volatile var detailReplyGate: CountDownLatch? = null
    @Volatile var detailReplyStarted: CountDownLatch? = null
    @Volatile var omittedFromDefaultBrowse: Set<String> = emptySet()
    @Volatile var unavailableCatalogSlugs: Set<String> = emptySet()
    @Volatile var failDiscovery = false
    @Volatile var customConnectorsReplyGate: CountDownLatch? = null
    @Volatile var customConnectorsReplyStarted: CountDownLatch? = null
    @Volatile var rejectCustomConnectorsStatus: Int? = null
    @Volatile var customCreateStatus: Int? = null
    @Volatile var customUpdateStatus: Int? = null
    @Volatile var onCustomUpdateReply: (() -> Unit)? = null
    @Volatile var onCustomDetailReply: (() -> Unit)? = null
    @Volatile var onCustomDirectoryReply: (() -> Unit)? = null
    @Volatile var customOAuthStartError: Pair<Int, String?>? = null
    @Volatile var customShareStatus: Int? = null
    @Volatile var customDeleteStatus: Int? = null
    @Volatile var defaultCustomAccountDisplayName = true
    val customConnectorRequests = AtomicInteger()
    val defaultDiscoveryRequests = AtomicInteger()
    val keywordDiscoveryRequests = AtomicInteger()
    val customCreateWrites = CopyOnWriteArrayList<JsonObject>()
    val customUpdateWrites = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val customValuesWrites = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val customShareWrites = CopyOnWriteArrayList<Pair<String, String>>()
    val customDeleteRequests = CopyOnWriteArrayList<String>()
    private val customConnectors = linkedMapOf<String, Connector>()
    private val nextCustomConnectorSequence = AtomicInteger(1)
    private val nextCustomAccountSequence = AtomicInteger(100)
    @Volatile var discoveryRetryAfterSeconds: Long? = null
    @Volatile var failDiscoveryForKeyword: ((String?) -> Boolean)? = null
    @Volatile var discoveryStatusForKeyword: ((String?) -> Int?)? = null
    @Volatile var denyDefaultDiscovery = false
    @Volatile var denyCatalogDetail = false
    @Volatile var expiredExactAccountId: String? = null
    @Volatile var offerLiveDeviceEnvironment = true
    @Volatile var failAccountReads = false
    @Volatile var accountRetryAfterSeconds: Long? = null
    @Volatile var denyAccountReads = false
    @Volatile var failPermissionReads = false
    @Volatile var denyPermissionReads = false
    @Volatile var firewallPermissionCategories: JsonObject? = null
    @Volatile var firewallCatalogNamesForSlug: ((String) -> List<String>?)? = null
    @Volatile var firewallCatalogGate: CountDownLatch? = null
    @Volatile var firewallCatalogStarted: CountDownLatch? = null
    @Volatile var onPermissionReadReply: (() -> Unit)? = null
    @Volatile var firewallGrantReadStatus: Int? = null
    @Volatile var firewallWriteStatus: Int? = null
    @Volatile var loseFirewallReply = false
    @Volatile var firewallWriteRetryAfterSeconds: Long? = null
    @Volatile var firewallWriteStatusForSlug: ((String) -> Int?)? = null
    @Volatile var firewallWriteGate: CountDownLatch? = null
    val firewallWriteStarted = CountDownLatch(1)
    val firewallReads = CopyOnWriteArrayList<String>()
    val firewallWrites = CopyOnWriteArrayList<JsonObject>()
    private val firewallRules = mutableMapOf<String, MutableMap<String, JsonObject>>()
    @Volatile var denyPolicyReads = false
    @Volatile var rejectPolicyReadStatus: Int? = null
    @Volatile var rejectOverviewStatus: Int? = null
    @Volatile var unauthenticated = false
    @Volatile var onToken: (suspend () -> Unit)? = null
    @Volatile var onReverify: (suspend () -> Unit)? = null
    @Volatile var policyReadReplyGate: CountDownLatch? = null
    @Volatile var policyWriteReplyGate: CountDownLatch? = null
    @Volatile var onPolicyWriteReply: ((String) -> Unit)? = null
    @Volatile var rejectPolicyWrite: Int? = null
    @Volatile var policyWriteRetryAfterSeconds: Long? = null
    @Volatile var policyWriteHandler: ((String, String) -> MockResponse?)? = null
    @Volatile var losePolicyReply = false
    val policyWriteReplyStarted = CountDownLatch(1)
    val policyWriteChoices = CopyOnWriteArrayList<Pair<String, String>>()
    @Volatile var loseMemberApprovalReply = false
    val memberApprovals = CopyOnWriteArrayList<String>()
    val memberApprovalDurations = CopyOnWriteArrayList<Pair<String, String?>>()
    @Volatile var overviewReplyGate: CountDownLatch? = null
    @Volatile var overviewReplyStarted: CountDownLatch? = null
    val overviewRequests = AtomicInteger()
    @Volatile var syncPage: String? = null
    @Volatile var syncUserId = "user-a"
    @Volatile var syncOrgId = "org-a"
    @Volatile var syncReplyGate: CountDownLatch? = null
    @Volatile var syncReplyStarted: CountDownLatch? = null
    val syncReads = CopyOnWriteArrayList<Pair<String?, String?>>()
    val setupInspectionReads = CopyOnWriteArrayList<String>()
    @Volatile var accountsReplyGate: CountDownLatch? = null
    @Volatile var onAccountListReply: (() -> Unit)? = null
    @Volatile var accountListHandler: (() -> MockResponse?)? = null
    @Volatile var inspectionReplyGate: CountDownLatch? = null
    @Volatile var failChatOverview = false
    val chatConnectorReads = CopyOnWriteArrayList<Pair<String, String?>>()
    @Volatile var devicePollStatus = "pending"
    @Volatile var devicePollInterval = 5
    @Volatile var deviceExpiresIn = 900
    @Volatile var loseFirstDevicePollReply = false
    @Volatile var devicePollHandler: ((Int) -> MockResponse?)? = null
    val devicePollReplyStarted = CountDownLatch(1)
    @Volatile var devicePollReplyGate: CountDownLatch? = null
    val deviceAccountReadStarted = CountDownLatch(1)
    @Volatile var deviceAccountReplyGate: CountDownLatch? = null
    val devicePollRequests = AtomicInteger()
    val deviceStartRequests = AtomicInteger()
    val externalCodeRequests = AtomicInteger()
    val externalAccountReadStarted = CountDownLatch(1)
    @Volatile var externalCodeReplyGate: CountDownLatch? = null
    @Volatile var externalAccountReplyGate: CountDownLatch? = null
    @Volatile var loseFirstExternalCodeReply = false
    @Volatile var externalCodeStillCompleting = false
    @Volatile var externalCodeHandler: (() -> MockResponse?)? = null
    @Volatile var loseRenameReply = false
    @Volatile var loseDisconnectReply = false
    @Volatile var rejectRename = false
    @Volatile var renameHandler: ((String?) -> MockResponse?)? = null
    @Volatile var renameReplyGate: CountDownLatch? = null
    @Volatile var impactCount = 2L
    @Volatile var failImpactReads = false
    @Volatile var onImpactReply: (() -> Unit)? = null
    @Volatile var disconnectStatus: Int? = null
    @Volatile var disconnectReplyGate: CountDownLatch? = null
    private val memberPolicies = mutableMapOf<String, Pair<Boolean, String?>>()
    @Volatile var expectedCalendarReconnectId: String? = CONNECTOR_CALENDAR_SECONDARY
    @Volatile var expectedGmailReconnectId: String? = null
    val oauthStartRequests = AtomicInteger()
    val oauthCompletionRequests = AtomicInteger()
    @Volatile var enableAndroidGoogleNative = false
    @Volatile var enableAndroidStravaNative = false
    @Volatile var stravaNativeAuthorizationUrlOverride: String? = null
    @Volatile var stravaNativeProviderOverride: String? = null
    @Volatile var googleNativeCallbackErrorMessage: String? = null
    @Volatile var loseFirstGoogleNativeCallbackReply = false
    @Volatile var googleNativeCallbackStarted: CountDownLatch? = null
    @Volatile var googleNativeCallbackReplyGate: CountDownLatch? = null
    val oauthStartNativeAuthorizations = CopyOnWriteArrayList<Pair<String, String?>>()
    val oauthProofHashes = CopyOnWriteArrayList<String>()
    val oauthReturnTickets = CopyOnWriteArrayList<String>()
    @Volatile var denyBrowserReturn = false
    val googleNativeCallbackRequests = CopyOnWriteArrayList<Pair<String, Map<String, String?>>>()
    @Volatile private var latestOauthAttemptId = CONNECTOR_OAUTH_ATTEMPT
    @Volatile var failOauthCompletion = false
    @Volatile var oauthCompletionHandler: (() -> MockResponse?)? = null
    val nextOauthCompletionRetryAfter = AtomicReference<Long?>()
    @Volatile var oauthCompletion: String? = null
    @Volatile var oauthCompletionReplyStarted: CountDownLatch? = null
    @Volatile var oauthCompletionReplyGate: CountDownLatch? = null
    @Volatile var oauthCompletionReplyGateAttempt = 1
    val calendarReadbackStarted = CountDownLatch(1)
    @Volatile var calendarReadbackReplyGate: CountDownLatch? = null
    @Volatile var rejectConnection = false
    @Volatile var loseManualReply = false
    val manualReplyStarted = CountDownLatch(1)
    @Volatile var manualReplyGate: CountDownLatch? = null
    val manualAccountReadStarted = CountDownLatch(1)
    @Volatile var manualAccountReplyGate: CountDownLatch? = null
    val renameRequests = AtomicInteger()
    val disconnectRequests = AtomicInteger()
    val manualRequests = AtomicInteger()
    private val entries = buildList {
        add(
            CatalogEntry(
                CONNECTOR_CALENDAR,
                "Google Calendar",
                "查看日程、查找空闲时间和创建会议。",
                "meetings-scheduling",
                0,
            ),
        )
        if (includeGrantExamples) {
            fun sample(slug: String, name: String, description: String, grant: String) {
                add(
                    CatalogEntry(
                        slug,
                        name,
                        description,
                        "engineering-team-execution",
                        grantKind = grant,
                    ),
                )
            }
            sample(
                CONNECTOR_DEVICE_EXAMPLE,
                "Device authorization sample",
                "Connect using a code supplied by the service.",
                "device-auth",
            )
            sample(
                CONNECTOR_MANUAL_EXAMPLE,
                "Manual setup sample",
                "Set up a sample workspace account.",
                "manual",
            )
            sample(
                CONNECTOR_EXTERNAL_EXAMPLE,
                "External code sample",
                "Connect with an authorization code from the provider.",
                "external-code",
            )
        }
        add(CatalogEntry("gmail", "Gmail", "查找邮件、整理往来记录和起草回复。", "email", 1))
        add(CatalogEntry("slack", "Slack", "查找团队消息、读取频道并起草更新。", "communication-collaboration", 2))
        if (includeStravaExample)
            add(
                CatalogEntry(
                    "strava",
                    "Strava",
                    "Sync workouts and athlete profile data.",
                    "health-fitness",
                ),
            )
        for (slug in extraGoogleNativeConnectors.keys) {
            add(CatalogEntry(slug, slug, "Google OAuth fixture.", "docs-files-knowledge"))
        }
        add(
            CatalogEntry(
                "google-drive",
                "Google Drive",
                "找到文件并阅读已有资料。",
                "docs-files-knowledge",
            ),
        )
        listOf("meetings-scheduling", "email", "communication-collaboration").forEachIndexed {
            categoryIndex,
            category ->
            repeat(3) { rank ->
                add(
                    CatalogEntry(
                        "$category-$rank",
                        "Service $categoryIndex–$rank",
                        "A related service.",
                        category,
                        10 + categoryIndex * 3 + rank,
                    ),
                )
            }
        }
    }
    private val accounts =
        linkedMapOf(
            CONNECTOR_CALENDAR_PRIMARY to
                FixtureAccount(
                    CONNECTOR_CALENDAR,
                    "工作日历",
                    "calendar@example.com",
                    enabled = true,
                    isDefault = true,
                    username = "schedule-owner",
                ),
            CONNECTOR_CALENDAR_SECONDARY to
                FixtureAccount(
                    CONNECTOR_CALENDAR,
                    "协作日历",
                    "team@example.com",
                    scopeMismatch = true,
                ),
            CONNECTOR_SLACK_ACCOUNT to
                FixtureAccount(
                    "slack",
                    "示例团队",
                    "Example workspace",
                    expired = true,
                    isDefault = true,
                ),
        )

    init {
        https.server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = checkNotNull(request.requestUrl)
                    val path = url.encodedPath
                    val parts = url.pathSegments
                    if (path.startsWith("/fixture-icons/")) return rejected(404)
                    if (request.getHeader("Authorization") != "Bearer connector-test")
                        return rejected(401)
                    when (path) {
                        "/api/connector-account-access" ->
                            chatConnectorReads.add(
                                path to
                                    (url.queryParameter("directorySlugs")
                                        ?: url.queryParameter("threadId")),
                            )
                        "/api/connector-accounts/connections",
                        "/api/connector-account-access/policies" ->
                            chatConnectorReads.add(
                                path to url.queryParameter("connectorSlug"),
                            )
                    }
                    if (path == "/api/connector-accounts/connections") accountsReplyGate?.await()
                    if (path == "/api/connector-sync") {
                        val gate = syncReplyGate
                        syncReplyStarted?.countDown()
                        gate?.await()
                    }
                    if (
                        path == "/api/connector-accounts/inspect" &&
                            url.queryParameter("includeSetup") == "true"
                    ) {
                        accountsReplyGate?.await()
                    }
                    if (path == "/api/custom-connectors" && request.method == "GET") {
                        customConnectorRequests.incrementAndGet()
                        val gate = customConnectorsReplyGate
                        customConnectorsReplyStarted?.countDown()
                        gate?.await()
                        rejectCustomConnectorsStatus?.let {
                            return rejected(it)
                        }
                    }
                    val readsPermissionCatalog =
                        request.method == "GET" &&
                            parts.getOrNull(1) == "connector-catalog" &&
                            parts.getOrNull(3) == "permissions"
                    if (readsPermissionCatalog) {
                        val gate = firewallCatalogGate
                        firewallCatalogStarted?.countDown()
                        gate?.await()
                    }
                    if (request.method == "PUT" && path == "/api/connector-permissions") {
                        val gate = firewallWriteGate
                        firewallWriteStarted.countDown()
                        gate?.await()
                    }
                    if (path == "/api/connector-catalog/discovery") {
                        val keyword = url.queryParameter("keyword")
                        val category = url.queryParameter("category")
                        if (keyword == null && category == null) {
                            defaultDiscoveryRequests.incrementAndGet()
                        } else if (keyword != null) keywordDiscoveryRequests.incrementAndGet()
                        val gate =
                            if (keyword != null) keywordDiscoveryGate ?: discoveryGate
                            else discoveryGate
                        if (keyword != null) keywordDiscoveryRequested?.countDown()
                        discoveryRequested.countDown()
                        gate?.await()
                        discoveryStatusForKeyword?.invoke(keyword)?.let {
                            return rejected(it)
                        }
                        if (failDiscovery || failDiscoveryForKeyword?.invoke(keyword) == true) {
                            val response = rejected(503)
                            discoveryRetryAfterSeconds?.let {
                                response.setHeader("Retry-After", it)
                            }
                            return response
                        }
                        if (denyDefaultDiscovery && keyword == null && category == null)
                            return rejected(403)
                        val unavailable = unavailableCatalogSlugs
                        val available = entries.filterNot { it.slug in unavailable }
                        val matched = available.filter {
                            (category == null || it.category == category) &&
                                (keyword == null ||
                                    it.name.contains(keyword, true) ||
                                    it.slug.contains(keyword, true)) &&
                                (keyword != null ||
                                    category != null ||
                                    it.slug !in omittedFromDefaultBrowse)
                        }
                        return json {
                            put("connectors", JsonArray(matched.map { it.body(icon(it.slug)) }))
                            put("totalConnectorCount", available.size)
                            putJsonObject("categoryConnectorCounts") {
                                for ((key, entry) in available.groupBy { it.category }) put(
                                    key,
                                    entry.size,
                                )
                            }
                        }
                    }
                    if (request.method == "GET") {
                        when (path) {
                            "/api/connector-accounts/$CONNECTOR_EXTERNAL_ACCOUNT" -> {
                                externalAccountReadStarted.countDown()
                                externalAccountReplyGate?.await()
                            }
                            "/api/connector-accounts/$CONNECTOR_CALENDAR_SECONDARY" -> {
                                calendarReadbackStarted.countDown()
                                calendarReadbackReplyGate?.await()
                            }
                            "/api/connector-accounts/$MANUAL_ACCOUNT" -> {
                                manualAccountReadStarted.countDown()
                                manualAccountReplyGate?.await()
                            }
                            "/api/connector-accounts/$CONNECTOR_DEVICE_ACCOUNT" -> {
                                deviceAccountReadStarted.countDown()
                                deviceAccountReplyGate?.await()
                            }
                        }
                    }
                    val response = synchronized(accounts) { respond(request) }
                    if (
                        readsPermissionCatalog ||
                            (request.method == "GET" &&
                                (path == "/api/connector-permissions" ||
                                    path == "/api/connector-sync"))
                    ) {
                        onPermissionReadReply?.invoke()
                    }
                    if (path == "/api/custom-connectors" && request.method == "GET") {
                        onCustomDirectoryReply?.invoke()
                    }
                    if (parts.size == 3 && parts[1] == "custom-connectors") {
                        when (request.method) {
                            "PUT" -> onCustomUpdateReply?.invoke()
                            "GET" -> onCustomDetailReply?.invoke()
                        }
                    }
                    if (
                        path == "/api/connector-accounts/connections" ||
                            (path == "/api/connector-accounts/inspect" &&
                                url.queryParameter("includeSetup") == "true")
                    ) {
                        onAccountListReply?.invoke()
                    }
                    if (path == "/api/connector-account-access") {
                        overviewRequests.incrementAndGet()
                        val gate = overviewReplyGate
                        overviewReplyStarted?.countDown()
                        gate?.await()
                    }
                    if (parts.getOrNull(2) == "oauth-completions") {
                        val attempt = oauthCompletionRequests.incrementAndGet()
                        val gate = oauthCompletionReplyGate
                        oauthCompletionReplyStarted?.countDown()
                        if (attempt >= oauthCompletionReplyGateAttempt) gate?.await()
                    }
                    if (path == "/api/connector-accounts/inspect") inspectionReplyGate?.await()
                    if (path == "/api/connector-account-access/policies")
                        policyReadReplyGate?.await()
                    if (parts.size == 3 && parts[1] == "connector-catalog") {
                        val gate = detailReplyGate
                        detailReplyStarted?.countDown()
                        gate?.await()
                    }
                    if (request.method == "POST" && path == DEVICE_POLL_PATH) {
                        devicePollReplyStarted.countDown()
                        devicePollReplyGate?.await()
                    }
                    if (request.method == "POST" && path == EXTERNAL_COMPLETE_PATH)
                        externalCodeReplyGate?.await()
                    if (request.method == "POST" && path == "/api/connector-oauth/complete") {
                        googleNativeCallbackStarted?.countDown()
                        googleNativeCallbackReplyGate?.await()
                    }
                    if (request.method == "POST" && path == MANUAL_GRANT_PATH) {
                        manualReplyStarted.countDown()
                        manualReplyGate?.await()
                    }
                    if (request.method == "PATCH" && parts.getOrNull(1) == "connector-accounts")
                        renameReplyGate?.await()
                    if (parts.last() == "deletion-impact") onImpactReply?.invoke()
                    if (request.method == "DELETE" && parts.getOrNull(1) == "connector-accounts")
                        disconnectReplyGate?.await()
                    if (
                        request.method == "PUT" &&
                            parts.getOrNull(1) == "connector-account-access" &&
                            parts.last() == "policy"
                    ) {
                        val id = parts[2]
                        policyWriteReplyStarted.countDown()
                        policyWriteReplyGate?.await()
                        onPolicyWriteReply?.invoke(id)
                    }
                    return response
                }
            }
        transport =
            ApiTransport(
                https.server.url("/"),
                {
                    onToken?.invoke()
                    if (rejectConnection)
                        throw ApiFailure.Network(ConnectException("Fixture connection refused"))
                    if (unauthenticated) null else "connector-test"
                },
                version = "0.1.0",
                dispatcher = transportDispatcher,
            )
        service = ConnectorService(transport) { onReverify?.invoke() }
    }

    fun authorizeGmail(displayName: String? = null): Unit =
        synchronized(accounts) {
            accounts[CONNECTOR_GMAIL_ACCOUNT] =
                FixtureAccount("gmail", displayName, "gmail@example.com")
            oauthCompletion = CONNECTOR_GMAIL_ACCOUNT
        }

    fun authorizeStrava(displayName: String? = null): Unit =
        synchronized(accounts) {
            val existing = accounts[CONNECTOR_STRAVA_ACCOUNT]
            accounts[CONNECTOR_STRAVA_ACCOUNT] =
                if (existing != null) existing.copy(expired = false, scopeMismatch = false)
                else FixtureAccount("strava", displayName, "ada@strava.example")
            oauthCompletion = CONNECTOR_STRAVA_ACCOUNT
        }

    private fun authorizeExtraGoogle(slug: String) {
        val id = CONNECTOR_EXTRA_GOOGLE_ACCOUNT
        accounts[id] = FixtureAccount(slug, null, "$slug@example.com")
        oauthCompletion = id
    }

    private fun isOAuthStartPath(path: String): Boolean =
        path == "/api/connectors/gmail/oauth/start" ||
            path == "/api/connectors/$CONNECTOR_CALENDAR/oauth/start" ||
            path == "/api/connectors/slack/oauth/start" ||
            path == "/api/connectors/strava/oauth/start" ||
            extraGoogleNativeConnectors.keys.any { path == "/api/connectors/$it/oauth/start" }

    private fun isGoogleOAuthSlug(slug: String): Boolean =
        slug == "gmail" || slug == CONNECTOR_CALENDAR || slug in extraGoogleNativeConnectors

    fun reauthorizeCalendar(): Unit =
        synchronized(accounts) {
            val id = CONNECTOR_CALENDAR_SECONDARY
            accounts[id] = accounts.getValue(id).copy(scopeMismatch = false)
            oauthCompletion = id
        }

    fun connectCalendarSecondary(): Unit =
        synchronized(accounts) {
            accounts[CONNECTOR_CALENDAR_SECONDARY] =
                FixtureAccount(CONNECTOR_CALENDAR, "协作日历", "team@example.com")
        }

    fun selectDefaultAccount(id: String): Unit =
        synchronized(accounts) {
            val slug = accounts.getValue(id).slug
            accounts.replaceAll { candidate, account ->
                if (account.slug == slug) account.copy(isDefault = candidate == id) else account
            }
        }

    fun addAccount(slug: String, id: String, name: String = slug): Unit =
        synchronized(accounts) {
            accounts[id] = FixtureAccount(slug, name, "$slug@example.com", enabled = true)
        }

    fun removeAccount(id: String): Unit = synchronized(accounts) { accounts.remove(id) }

    fun clearAccounts(): Unit = synchronized(accounts) { accounts.clear() }

    fun setFirewallGrant(
        slug: String,
        permission: String,
        action: String,
        expiresAt: Instant? = null,
    ): Unit =
        synchronized(firewallRules) {
            firewallRules.getOrPut(slug, ::mutableMapOf)[permission] =
                firewallRule(permission, action, expiresAt)
        }

    private fun firewallRule(permission: String, action: String, expiresAt: Instant?): JsonObject =
        buildJsonObject {
            put("permission", permission)
            put("action", action)
            put("expiresAt", expiresAt?.toString())
        }

    private fun firewallGrants(request: RecordedRequest, slug: String?): MockResponse {
        val write = request.method == "PUT"
        val payload = if (write) body(request) else null
        val targetSlug =
            if (payload == null) slug
            else payload["target"]?.jsonObject?.textOrNull("connectorSlug")
        if (targetSlug == null) return rejected(400)
        if (payload != null && payload["target"] != target(targetSlug)) return rejected(400)
        if (!write) {
            firewallReads += targetSlug
            firewallGrantReadStatus?.let {
                return rejected(it)
            }
        }
        if (accounts.values.none { it.slug == targetSlug }) return rejected(404)
        if (payload != null) {
            firewallWrites += payload
            (firewallWriteStatusForSlug?.invoke(targetSlug) ?: firewallWriteStatus)?.let {
                val response = rejected(it)
                firewallWriteRetryAfterSeconds?.let { response.setHeader("Retry-After", it) }
                return response
            }
        }
        return synchronized(firewallRules) {
            val now = Clock.System.now()
            val grants = firewallRules.getOrPut(targetSlug, ::mutableMapOf)
            grants.values.removeAll { rule ->
                rule.textOrNull("expiresAt")?.let(Instant::parse)?.let {
                    it <= now
                } == true
            }
            if (payload != null) {
                if (payload["mode"] == JsonPrimitive("replace")) grants.clear()
                for (item in payload.getValue("grants").jsonArray) {
                    val rule = item.jsonObject
                    val name = rule.getValue("permission").jsonPrimitive.content
                    val action = rule.getValue("action").jsonPrimitive.content
                    val expiresAt =
                        when (rule.textOrNull("expiresIn")) {
                            "1h" -> now + 1.hours
                            "24h" -> now + 24.hours
                            "7d" -> now + 168.hours
                            null ->
                                grants[name]?.textOrNull("expiresAt")?.let(Instant::parse).takeIf {
                                    action == "allow"
                                }
                            else -> null
                        }
                    grants[name] = firewallRule(name, action, expiresAt)
                }
                if (loseFirewallReply) return rejected(503)
            }
            json {
                put("target", target(targetSlug))
                put("grants", JsonArray(grants.values.toList()))
            }
        }
    }

    fun setAccountName(id: String, name: String): Unit =
        synchronized(accounts) { accounts.getValue(id).name = name }

    fun addCustomConnector(connector: Connector): Unit =
        synchronized(accounts) { customConnectors[connector.id] = connector }

    fun updateCustomConnector(id: String, update: (Connector) -> Connector): Unit =
        synchronized(accounts) {
            customConnectors[id]?.let {
                customConnectors[id] = update(it).copy(updatedAt = it.updatedAt + 1.seconds)
            }
        }

    fun removeCustomConnector(id: String): Unit =
        synchronized(accounts) {
            customConnectors.remove(id)
            accounts.values.removeAll { it.customConnectorId == id }
        }

    fun addCustomAccount(
        connectionId: String,
        customConnectorId: String,
        name: String? = "Custom account",
        email: String = "custom@example.com",
        enabled: Boolean = true,
        reconnectReason: String? = null,
        missingRequiredFields: List<String> = emptyList(),
        configuredFieldKeys: List<String> = emptyList(),
        authMethod: String = "manual",
        isDefault: Boolean = true,
    ): Unit =
        synchronized(accounts) {
            accounts[connectionId] =
                FixtureAccount(
                    slug = customConnectorId,
                    name = name,
                    email = email,
                    enabled = enabled,
                    authMethod = authMethod,
                    isDefault = isDefault,
                    customConnectorId = customConnectorId,
                    reconnectReason = reconnectReason,
                    missingRequiredFields = missingRequiredFields,
                    configuredFieldKeys = configuredFieldKeys,
                )
        }

    private fun Connector.createAccount(
        name: String? = null,
        configuredKeys: List<String> = emptyList(),
        isDefault: Boolean = true,
    ): String {
        val connectionId =
            "30000000-0000-4000-8000-%012d".format(nextCustomAccountSequence.incrementAndGet())
        addCustomAccount(
            connectionId,
            id,
            name = name ?: displayName.takeIf { defaultCustomAccountDisplayName },
            email = "",
            authMethod = authMode,
            isDefault = isDefault,
            configuredFieldKeys = configuredKeys,
        )
        return connectionId
    }

    private fun icon(slug: String): JsonObject {
        val artwork = icons[slug]
        return buildJsonObject {
            put("url", https.server.url("/fixture-icons/${artwork?.asset ?: slug}.svg").toString())
            put("invertInDarkMode", artwork?.invertInDarkMode ?: false)
            artwork?.scale?.let { put("scale", it) }
        }
    }

    private fun policy(id: String): JsonObject {
        val (allowed, expiresAt) = memberPolicies[id] ?: (accounts.getValue(id).enabled to null)
        return buildJsonObject {
            put("connectionId", id)
            put("allowed", allowed)
            put("enabled", allowed)
            put("expiresAt", expiresAt)
        }
    }

    private fun saveCustomConnector(requestBody: JsonObject, existing: Connector?): MockResponse {
        val kind = requestBody.textOrNull("kind") ?: existing?.kind ?: "http"
        val displayName = requestBody.textOrNull("displayName")?.trim().orEmpty()
        if (displayName.isEmpty()) return rejected(400)
        val prefixes =
            requestBody["prefixTemplates"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        if (kind == "http") {
            val badPrefix = prefixes.firstOrNull { !it.startsWith("https://") }
            if (badPrefix != null)
                return rejectedWithError(400, "BAD_REQUEST", "Invalid prefix URL: $badPrefix")
        }
        val iconDataUrl =
            when {
                existing != null && "iconDataUrl" !in requestBody -> existing.iconDataUrl
                requestBody["iconDataUrl"] is JsonNull -> null
                else -> requestBody.textOrNull("iconDataUrl")
            }
        val oauth = parseFixtureOAuthConfig(requestBody)
        val base =
            existing
                ?: run {
                    val seq = nextCustomConnectorSequence.getAndIncrement()
                    Connector(
                        "60000000-0000-4000-8000-%012d".format(seq),
                        "_custom_$seq",
                        displayName,
                    )
                }
        val updated =
            base.copy(
                updatedAt = base.updatedAt + 1.seconds,
                displayName = displayName,
                kind = kind,
                endpoint = requestBody.textOrNull("endpoint"),
                prefixTemplates = if (kind == "http") prefixes else emptyList(),
                authMode = requestBody.textOrNull("authMode") ?: existing?.authMode ?: "none",
                iconDataUrl = iconDataUrl,
                fields = parseFixtureFields(requestBody),
                headerInjections = requestBody.injections("headerInjections"),
                queryInjections = requestBody.injections("queryInjections"),
                providerAdapter = oauth?.providerAdapter,
                oauthConfig = oauth,
            )
        if (existing == null) {
            customConnectors[updated.id] = updated
            return json(updated.toJson()).setResponseCode(201)
        }
        val clientSecretRotated =
            requestBody["oauthConfig"]
                ?.takeUnless { it is JsonNull }
                ?.jsonObject
                ?.textOrNull("clientSecret")
                ?.isNotBlank() == true
        val disconnectedOAuth =
            existing.authMode == "oauth" &&
                (updated.authMode != "oauth" ||
                    existing.kind != updated.kind ||
                    existing.endpoint != updated.endpoint ||
                    existing.prefixTemplates != updated.prefixTemplates ||
                    existing.oauthConfig != updated.oauthConfig ||
                    clientSecretRotated)
        val disconnectedAutomatic =
            existing.authMode == "automatic" &&
                (updated.authMode != "automatic" || existing.endpoint != updated.endpoint)
        customConnectors[existing.id] = updated
        if (disconnectedOAuth || disconnectedAutomatic)
            accounts.values.removeAll { it.customConnectorId == existing.id }
        return json(updated.toJson())
    }

    private fun respond(request: RecordedRequest): MockResponse {
        val url = checkNotNull(request.requestUrl)
        val path = url.encodedPath
        val parts = url.pathSegments
        val queryKind = url.queryParameter("kind")
        val querySlug = url.queryParameter("connectorSlug")
        val queryCustomId = url.queryParameter("customConnectorId")
        val customPath = parts.getOrNull(0) == "api" && parts.getOrNull(1) == "custom-connectors"
        fun matchesTarget(account: FixtureAccount) =
            if (queryKind == "custom")
                account.customConnectorId?.equals(queryCustomId, ignoreCase = true) == true
            else account.customConnectorId == null && account.slug == querySlug

        return when {
            path == "/api/connector-sync" -> {
                syncReads +=
                    url.queryParameter("accountsSince") to url.queryParameter("permissionsSince")
                firewallGrantReadStatus?.let {
                    return rejected(it)
                }
                if (denyAccountReads) return rejected(403)
                syncPage?.toJsonResponse() ?: defaultConnectorSyncPage()
            }
            path == "/api/feature-switches/enabled" -> """{"enabled":[]}""".toJsonResponse()
            path == "/api/custom-connectors" && request.method == "GET" -> {
                val snapshot = customConnectors.values.toList()
                json { put("connectors", JsonArray(snapshot.map { it.toJson() })) }
            }
            path == "/api/custom-connectors" && request.method == "POST" -> {
                val requestBody = body(request)
                customCreateWrites += requestBody
                customCreateStatus?.let {
                    return rejected(it)
                }
                saveCustomConnector(requestBody, existing = null)
            }
            customPath && parts.size == 3 && request.method == "PUT" -> {
                val id = parts[2]
                val requestBody = body(request)
                customUpdateWrites += id to requestBody
                customUpdateStatus?.let {
                    return rejected(it)
                }
                val existing = customConnectors[id] ?: return rejected(404)
                if (
                    existing.providerAdapter == "feishu" ||
                        (!existing.accessOwner && existing.accessMode != "editor")
                )
                    return rejected(403)
                saveCustomConnector(requestBody, existing)
            }
            customPath && parts.size == 3 && request.method == "GET" -> {
                val connector = customConnectors[parts[2]] ?: return rejected(404)
                json(connector.toJson())
            }
            customPath && parts.size == 4 && parts[3] == "access" && request.method == "PUT" -> {
                val id = parts[2]
                val requestBody = body(request)
                val mode = requestBody.textOrNull("mode") ?: return rejected(400)
                if (mode !in setOf("private", "viewer", "editor")) return rejected(400)
                customShareWrites += id to mode
                customShareStatus?.let {
                    return rejected(it)
                }
                val connector = customConnectors[id] ?: return rejected(404)
                if (connector.providerAdapter == "feishu" || !connector.accessOwner)
                    return rejected(403)
                updateCustomConnector(id) { it.copy(accessMode = mode) }
                MockResponse().setResponseCode(204)
            }
            customPath && parts.size == 3 && request.method == "DELETE" -> {
                val id = parts[2]
                customDeleteRequests += id
                customDeleteStatus?.let {
                    return rejected(it)
                }
                val connector = customConnectors[id] ?: return rejected(404)
                if (connector.providerAdapter == "feishu" || !connector.accessOwner)
                    return rejected(403)
                customConnectors.remove(id)
                accounts.values.removeAll { it.customConnectorId == id }
                MockResponse().setResponseCode(204)
            }
            customPath && parts.size == 4 && parts[3] == "values" && request.method == "PUT" -> {
                val connector = customConnectors[parts[2]] ?: return rejected(404)
                val requestBody = body(request)
                customValuesWrites += connector.id to requestBody
                val accountSpec = requestBody["account"]?.jsonObject ?: return rejected(400)
                val intent = accountSpec.textOrNull("intent")
                val submittedKeys =
                    requestBody["values"]?.jsonArray.orEmpty().mapNotNull {
                        it.jsonObject.textOrNull("key")
                    }
                val connectionId =
                    if (intent == "reconnect") {
                        val existingId =
                            accountSpec.textOrNull("connectionId") ?: return rejected(400)
                        val existing = accounts[existingId] ?: return rejected(404)
                        accounts[existingId] =
                            existing.copy(
                                expired = false,
                                reconnectReason = null,
                                missingRequiredFields = emptyList(),
                                configuredFieldKeys =
                                    (existing.configuredFieldKeys + submittedKeys).distinct(),
                            )
                        existingId
                    } else {
                        connector.createAccount(
                            name = accountSpec.textOrNull("displayName"),
                            configuredKeys = submittedKeys,
                            isDefault =
                                accounts.values.none {
                                    it.customConnectorId == connector.id && it.isDefault
                                },
                        )
                    }
                json(connector.toJson(mapOf("connectionId" to JsonPrimitive(connectionId))))
            }
            customPath &&
                parts.size == 5 &&
                parts[3] == "oauth2" &&
                parts[4] == "start" &&
                request.method == "POST" -> {
                val connector = customConnectors[parts[2]] ?: return rejected(404)
                if (request.getHeader("x-okou-native-connector-callback") != "android-https")
                    return rejected(400)
                oauthStartRequests.incrementAndGet()
                customOAuthStartError?.let { (status, code) ->
                    return if (code != null)
                        rejectedWithError(status, code, "Automatic OAuth failure")
                    else rejected(status)
                }
                val accountSpec = body(request)["account"]?.jsonObject ?: return rejected(400)
                val intent = accountSpec.textOrNull("intent")
                val existingId = accountSpec.textOrNull("connectionId")
                if (connector.authMode == "automatic") {
                    val connectionId =
                        if (intent == "reconnect" && existingId != null) {
                            val existing = accounts[existingId] ?: return rejected(404)
                            accounts[existingId] =
                                existing.copy(expired = false, reconnectReason = null)
                            existingId
                        } else connector.createAccount()
                    json {
                        put("result", "connected")
                        put("connector", connector.toJson())
                        put("connectionId", connectionId)
                    }
                } else {
                    json {
                        put("result", "authorization")
                        put("authorizationUrl", CONNECTOR_AUTHORIZATION_URL)
                        existingId?.let { put("connectionId", it) }
                        put("oauthAttemptId", CONNECTOR_OAUTH_ATTEMPT)
                    }
                }
            }
            path == "/api/connector-account-access" -> {
                rejectOverviewStatus?.let {
                    return rejected(it)
                }
                if (failChatOverview) return rejected(503).setHeader("Retry-After", 0)
                val groups =
                    accounts.entries.groupBy { it.value.customConnectorId to it.value.slug }
                json(
                    buildJsonArray {
                        for ((key, rows) in groups) addJsonObject {
                            val (customId, slug) = key
                            put("target", rows.first().value.targetJson())
                            if (customId != null) {
                                put("label", customConnectors[customId]?.displayName ?: customId)
                                put("icon", JsonNull)
                            } else {
                                put("label", entries.first { it.slug == slug }.name)
                                put("icon", icon(slug))
                            }
                            put("hasPermissions", customId == null)
                            putJsonArray("accounts") {
                                if (
                                    customId == null && url.queryParameter("directorySlugs") != null
                                )
                                    return@putJsonArray
                                // The API returns overview rows in the opposite order to account
                                // pages.
                                for ((id, account) in rows.asReversed()) {
                                    val enabled = memberPolicies[id]?.first ?: account.enabled
                                    add(account.overview(id, enabled))
                                }
                            }
                        }
                    },
                )
            }
            parts.getOrNull(1) == "connector-catalog" -> {
                val slug = parts.getOrNull(2)
                if (slug in unavailableCatalogSlugs) return rejected(404)
                val entry = entries.find { it.slug == slug } ?: return rejected(404)
                if (parts.getOrNull(3) == "permissions") {
                    if (denyPermissionReads) return rejected(403)
                    if (failPermissionReads) return rejected(503).setHeader("Retry-After", 0)
                    val customNames = firewallCatalogNamesForSlug?.invoke(entry.slug)
                    val items =
                        if (customNames != null) {
                            customNames.joinToString(",") {
                                """{"name":"$it","description":"Permission $it"}"""
                            }
                        } else {
                            val (read, write) =
                                if (slug == "gmail") "读取邮件" to "起草与发送邮件" else "读取日历与日程" to "创建和更新日程"
                            """{"name":"$read","description":"Read saved items"},{"name":"$write","description":"Manage saved items"}"""
                        }
                    val count = customNames?.size ?: 2
                    val categories = firewallPermissionCategories ?: JsonNull
                    """{"permissions":{"connectorSlug":"$slug","label":"${entry.name}","icon":${icon(entry.slug)},"permissionCount":$count,"permissions":[$items],"categories":$categories,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"deny"}}}"""
                        .toJsonResponse()
                } else if (denyCatalogDetail) rejected(403)
                else {
                    val startOptions =
                        if (slug == CONNECTOR_DEVICE_EXAMPLE && requireDeviceEnvironment) {
                            val choices = buildList {
                                add("""{"value":"test","label":"Test workspace"}""")
                                if (offerLiveDeviceEnvironment)
                                    add("""{"value":"live","label":"Live workspace"}""")
                            }
                                .joinToString(",")
                            """[{"id":"environment","kind":"select","label":"Environment","required":true,"defaultValue":null,"options":[$choices]}]"""
                        } else "[]"
                    json {
                        put("connector", entry.body(icon(entry.slug), startOptions))
                    }
                }
            }
            path == "/api/connector-permissions" -> firewallGrants(request, querySlug)
            path == "/api/connector-accounts/$CONNECTOR_CALENDAR_SECONDARY/scope-diff" &&
                request.method == "GET" &&
                querySlug == CONNECTOR_CALENDAR ->
                json {
                    putJsonArray("addedScopes") { add("calendar.events") }
                    putJsonArray("removedScopes") { add("calendar.readonly") }
                    putJsonArray("currentScopes") { add("calendar.events") }
                    putJsonArray("storedScopes") { add("calendar.readonly") }
                }
            path == "/api/connector-accounts/inspect" -> {
                val selected = body(request).getValue("selections").jsonArray
                if (url.queryParameter("includeSetup") == "true") {
                    selected
                        .firstOrNull()
                        ?.jsonObject
                        ?.get("target")
                        ?.jsonObject
                        ?.get("connectorSlug")
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?.let { setupInspectionReads += it }
                    if (denyAccountReads) return rejected(403)
                    if (failAccountReads) {
                        val response = rejected(503)
                        accountRetryAfterSeconds?.let { response.setHeader("Retry-After", it) }
                        return response
                    }
                }
                json {
                    putJsonArray("results") {
                        for (item in selected) {
                            val selection = item.jsonObject
                            val id = selection.getValue("connectionId").jsonPrimitive.content
                            val account = accounts[id] ?: continue
                            if (selection["target"] == account.targetJson())
                                add(
                                    account.inspection(
                                        id,
                                        url.queryParameter("includeSetup") == "true",
                                    ),
                                )
                        }
                    }
                }
            }
            path == "/api/connector-accounts/connections" -> {
                accountListHandler?.invoke()?.let {
                    return it
                }
                if (denyAccountReads) return rejected(403)
                if (failAccountReads) {
                    val response = rejected(503)
                    accountRetryAfterSeconds?.let { response.setHeader("Retry-After", it) }
                    return response
                }
                val limit = url.queryParameter("limit")?.toIntOrNull()
                if (limit == null || limit !in 1..100) return rejected(400)
                when (queryKind) {
                    "builtin" ->
                        if (
                            querySlug == null ||
                                url.queryParameter("includeScopeMismatch") != "true"
                        )
                            return rejected(400)
                    "custom" -> if (queryCustomId == null) return rejected(400)
                    else -> return rejected(400)
                }
                val matching =
                    accounts.filterValues(::matchesTarget).map { (id, account) -> account.row(id) }
                json {
                    put("connections", JsonArray(matching.take(limit)))
                    put("nextCursor", JsonNull)
                    put(
                        "defaultConnection",
                        matching.firstOrNull { it["isDefault"] == JsonPrimitive(true) } ?: JsonNull,
                    )
                }
            }
            path == "/api/connector-account-access/policies" -> {
                rejectPolicyReadStatus?.let {
                    return rejected(it)
                }
                if (denyPolicyReads) return rejected(403)
                if (queryKind != "custom" && queryKind != "builtin") return rejected(403)
                val ids = accounts.filterValues(::matchesTarget).keys
                json(JsonArray(ids.map(::policy)))
            }
            parts.getOrNull(1) == "connector-account-access" && parts.getOrNull(3) == "approve" -> {
                val id = parts[2]
                val account = accounts[id] ?: return rejected(404)
                val requestBody = body(request)
                if (request.method != "POST" || requestBody["target"] != account.targetJson())
                    return rejected(403)
                memberApprovals += id
                memberApprovalDurations += id to requestBody.textOrNull("expiresIn")
                memberPolicies[id] = true to (Clock.System.now() + 1.hours).toString()
                if (loseMemberApprovalReply) rejected(503) else json(policy(id))
            }
            parts.getOrNull(1) == "connector-account-access" && parts.getOrNull(3) == "policy" -> {
                val id = parts[2]
                val account = accounts[id] ?: return rejected(404)
                val requestBody = body(request)
                if (request.method != "PUT" || requestBody["target"] != account.targetJson())
                    return rejected(403)
                val choice = requestBody.textOrNull("policy")
                if (choice != null) policyWriteChoices.add(id to choice)
                policyWriteHandler?.invoke(id, choice.orEmpty())?.let {
                    return it
                }
                rejectPolicyWrite?.let {
                    val response = rejected(it)
                    policyWriteRetryAfterSeconds?.let { response.setHeader("Retry-After", it) }
                    return response
                }
                val hours =
                    when (choice) {
                        "deny",
                        "allow-always" -> null
                        "allow-1h" -> 1
                        "allow-24h" -> 24
                        "allow-7d" -> 168
                        else -> return rejected(400)
                    }
                val expiresAt = hours?.let { (Clock.System.now() + it.hours).toString() }
                memberPolicies[id] = (choice != "deny") to expiresAt
                if (losePolicyReply) rejected(503) else json(policy(id))
            }
            parts.getOrNull(1) == "connector-accounts" &&
                parts.getOrNull(2) == "oauth-completions" -> {
                oauthCompletionHandler?.invoke()?.let {
                    return it
                }
                nextOauthCompletionRetryAfter.getAndSet(null)?.let {
                    return rejected(429).setHeader("Retry-After", it)
                }
                if (failOauthCompletion) return rejected(503)
                val id = oauthCompletion ?: return rejected(404)
                val account = accounts[id] ?: return rejected(404)
                if (parts.last() != latestOauthAttemptId || !matchesTarget(account))
                    return rejected(404)
                """{"connectionId":"$id"}""".toJsonResponse()
            }
            request.method == "POST" && isOAuthStartPath(path) -> {
                oauthStartRequests.incrementAndGet()
                val slug = parts[2]
                val requestBody = body(request)
                val account = requestBody["account"]?.jsonObject ?: return rejected(400)
                val reconnectAccountId =
                    when (slug) {
                        CONNECTOR_CALENDAR -> expectedCalendarReconnectId
                        "gmail" -> expectedGmailReconnectId
                        "strava" ->
                            synchronized(accounts) {
                                accounts[CONNECTOR_STRAVA_ACCOUNT]?.let { CONNECTOR_STRAVA_ACCOUNT }
                            }
                        else -> null
                    }
                val reconnect = reconnectAccountId != null
                val intent = if (reconnect) "reconnect" else "add"
                val nativeAppAuthorization = requestBody.textOrNull("nativeAppAuthorization")
                val binding = requestBody["completion"]?.jsonObject ?: return rejected(400)
                if (binding.textOrNull("mode") != "native") return rejected(400)
                oauthProofHashes += binding.textOrNull("proofHash") ?: return rejected(400)
                oauthStartNativeAuthorizations += slug to nativeAppAuthorization
                if (
                    requestBody.textOrNull("authMethod") != "oauth" ||
                        requestBody.textOrNull("nativeCallback") != "android-https" ||
                        (nativeAppAuthorization != null && nativeAppAuthorization != "android") ||
                        account.textOrNull("intent") != intent ||
                        reconnect && account.textOrNull("connectionId") != reconnectAccountId
                )
                    return rejected(400)
                val scopes =
                    when {
                        slug in extraGoogleNativeConnectors ->
                            extraGoogleNativeConnectors.getValue(slug)
                        slug == CONNECTOR_CALENDAR ->
                            listOf(
                                "https://www.googleapis.com/auth/calendar",
                                "https://www.googleapis.com/auth/userinfo.email",
                            )
                        else ->
                            listOf(
                                "https://www.googleapis.com/auth/gmail.modify",
                                "openid",
                                "email",
                                "profile",
                            )
                    }
                val isGoogleSlug = isGoogleOAuthSlug(slug)
                val useGoogleNative =
                    enableAndroidGoogleNative && isGoogleSlug && nativeAppAuthorization == "android"
                val useStravaNative =
                    enableAndroidStravaNative &&
                        slug == "strava" &&
                        nativeAppAuthorization == "android"
                val isFallbackAttempt =
                    (enableAndroidGoogleNative && isGoogleSlug && !useGoogleNative) ||
                        (enableAndroidStravaNative && slug == "strava" && !useStravaNative)
                val attemptId =
                    if (isFallbackAttempt) CONNECTOR_FALLBACK_OAUTH_ATTEMPT
                    else CONNECTOR_OAUTH_ATTEMPT
                latestOauthAttemptId = attemptId
                json {
                    put(
                        "authorizationUrl",
                        if (useStravaNative)
                            stravaNativeAuthorizationUrlOverride ?: CONNECTOR_STRAVA_MOBILE_URL
                        else CONNECTOR_AUTHORIZATION_URL,
                    )
                    put("oauthAttemptId", attemptId)
                    if (useGoogleNative) {
                        putJsonObject("nativeAppAuthorization") {
                            put("provider", "google")
                            put("serverClientId", CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID)
                            put("scopes", JsonArray(scopes.map(::JsonPrimitive)))
                            put("state", CONNECTOR_GOOGLE_NATIVE_STATE)
                        }
                    } else if (useStravaNative) {
                        putJsonObject("nativeAppAuthorization") {
                            put("provider", stravaNativeProviderOverride ?: "strava")
                        }
                    }
                }
            }
            request.method == "POST" && path == "/api/connector-oauth/complete" -> {
                val payload = body(request)
                val proof = payload.textOrNull("proof") ?: return rejected(400)
                if (
                    payload.textOrNull("attemptId") != latestOauthAttemptId ||
                        !proof.matches(Regex("[A-Za-z0-9_-]{43}")) ||
                        java.security.MessageDigest.getInstance("SHA-256")
                            .digest(proof.toByteArray())
                            .toHexString() != oauthProofHashes.lastOrNull()
                )
                    return rejected(400)
                val slug = oauthStartNativeAuthorizations.last().first
                if (payload.textOrNull("kind") == "return") {
                    oauthReturnTickets += payload.textOrNull("ticket") ?: return rejected(400)
                    if (denyBrowserReturn) {
                        return json {
                            put("status", "error")
                            put("message", "Connector authorization cancelled")
                        }
                    }
                    when {
                        slug == "strava" -> authorizeStrava()
                        slug in extraGoogleNativeConnectors -> authorizeExtraGoogle(slug)
                        else -> authorizeGmail()
                    }
                    return json {
                        put("status", "success")
                        put("username", "member@example.com")
                    }
                }
                if (payload.textOrNull("kind") != "sdk") return rejected(400)
                val query = payload["query"]?.jsonObject ?: return rejected(400)
                val code = query.textOrNull("code")
                val state = query.textOrNull("state")
                googleNativeCallbackRequests +=
                    slug to query.mapValues { it.value.jsonPrimitive.content }
                if (state != CONNECTOR_GOOGLE_NATIVE_STATE || code.isNullOrBlank())
                    return rejected(400)
                googleNativeCallbackErrorMessage?.let { message ->
                    return json {
                        put("status", "error")
                        put("message", message)
                    }
                }
                when {
                    slug == CONNECTOR_CALENDAR -> reauthorizeCalendar()
                    slug in extraGoogleNativeConnectors -> authorizeExtraGoogle(slug)
                    else -> authorizeGmail()
                }
                if (loseFirstGoogleNativeCallbackReply && googleNativeCallbackRequests.size == 1)
                    rejected(503)
                else
                    json {
                        put("status", "success")
                        put("username", "member@example.com")
                        putJsonObject("nativeAppReturn") {
                            put("platform", "android")
                            put("attemptId", CONNECTOR_OAUTH_ATTEMPT)
                        }
                    }
            }
            path == "/api/connectors/$CONNECTOR_DEVICE_EXAMPLE/oauth/device/sessions" &&
                request.method == "POST" -> {
                val input = body(request)
                if (
                    input["authMethod"]?.jsonPrimitive?.content != "device-auth" ||
                        requireDeviceEnvironment &&
                            input["options"]?.jsonObject?.textOrNull("environment").let { value ->
                                value != "test" && !(value == "live" && offerLiveDeviceEnvironment)
                            }
                )
                    return rejected(400)
                deviceStartRequests.incrementAndGet()
                """{"sessionId":"$CONNECTOR_OAUTH_ATTEMPT","sessionToken":"fixture-only","connectorSlug":"$CONNECTOR_DEVICE_EXAMPLE","status":"pending","userCode":"$CONNECTOR_EXAMPLE_DEVICE_CODE","verificationUri":"$CONNECTOR_AUTHORIZATION_URL","expiresIn":$deviceExpiresIn,"interval":$devicePollInterval}"""
                    .toJsonResponse()
            }
            path == DEVICE_POLL_PATH && request.method == "POST" -> {
                if (body(request)["sessionToken"]?.jsonPrimitive?.content != "fixture-only")
                    return rejected(400)
                val attempt = devicePollRequests.incrementAndGet()
                devicePollHandler?.invoke(attempt)?.let {
                    return it
                }
                val response =
                    when (val status = devicePollStatus) {
                        "pending" ->
                            """{"status":"pending","interval":$devicePollInterval}"""
                                .toJsonResponse()
                        "complete" -> {
                            accounts[CONNECTOR_DEVICE_ACCOUNT] =
                                FixtureAccount(
                                    CONNECTOR_DEVICE_EXAMPLE,
                                    "Device account",
                                    "device@example.com",
                                    authMethod = "device-auth",
                                )
                            """{"status":"complete","connectionId":"$CONNECTOR_DEVICE_ACCOUNT"}"""
                                .toJsonResponse()
                        }
                        else -> """{"status":"$status"}""".toJsonResponse()
                    }
                if (attempt == 1 && loseFirstDevicePollReply) rejected(503) else response
            }
            path == EXTERNAL_START_PATH && request.method == "POST" -> {
                val input = body(request)
                if (
                    input["authMethod"]?.jsonPrimitive?.content != "external-code" ||
                        input["account"]?.jsonObject?.get("intent")?.jsonPrimitive?.content != "add"
                )
                    return rejected(400)
                """{"sessionId":"$CONNECTOR_OAUTH_ATTEMPT","sessionToken":"fixture-only","connectorSlug":"$CONNECTOR_EXTERNAL_EXAMPLE","status":"pending","authorizationUrl":"$CONNECTOR_AUTHORIZATION_URL","expiresIn":600}"""
                    .toJsonResponse()
            }
            path == EXTERNAL_COMPLETE_PATH && request.method == "POST" -> {
                externalCodeRequests.incrementAndGet()
                externalCodeHandler?.invoke()?.let {
                    return it
                }
                val input = body(request)
                if (
                    input["sessionToken"]?.jsonPrimitive?.content != "fixture-only" ||
                        input["code"]?.jsonPrimitive?.content != CONNECTOR_EXAMPLE_EXTERNAL_CODE
                )
                    return rejected(400)
                val firstCompletion = CONNECTOR_EXTERNAL_ACCOUNT !in accounts
                if (!firstCompletion && externalCodeStillCompleting) return rejected(400)
                accounts[CONNECTOR_EXTERNAL_ACCOUNT] =
                    FixtureAccount(
                        CONNECTOR_EXTERNAL_EXAMPLE,
                        "Verified account",
                        "external@example.com",
                        authMethod = "external-code",
                    )
                if (firstCompletion && loseFirstExternalCodeReply) rejected(503)
                else
                    """{"status":"complete","connectionId":"$CONNECTOR_EXTERNAL_ACCOUNT"}"""
                        .toJsonResponse()
            }
            path == MANUAL_GRANT_PATH && request.method == "POST" -> {
                val requestBody = body(request)
                if (
                    requestBody["authMethod"]?.jsonPrimitive?.content != "manual" ||
                        requestBody["values"]?.jsonObject?.textOrNull("workspace").isNullOrBlank()
                )
                    return rejected(400)
                manualRequests.incrementAndGet()
                val id = MANUAL_ACCOUNT
                accounts[id] =
                    FixtureAccount(
                        CONNECTOR_MANUAL_EXAMPLE,
                        "Example workspace",
                        "example@sample.test",
                        authMethod = "manual",
                        isDefault =
                            accounts.values.none {
                                it.slug == CONNECTOR_MANUAL_EXAMPLE && it.isDefault
                            },
                    )
                if (loseManualReply) rejected(503)
                else """{"connectionId":"$id"}""".toJsonResponse()
            }
            parts.getOrNull(1) == "connector-accounts" && parts.size >= 3 -> {
                val id = parts[2]
                val account = accounts[id]
                if (account == null) {
                    if (request.method == "PATCH") renameRequests.incrementAndGet()
                    return rejected(404)
                }
                when (request.method) {
                    "GET" -> {
                        if (!matchesTarget(account)) return rejected(404)
                        if (parts.last() == "deletion-impact") {
                            if (failImpactReads) return rejected(500).setHeader("Retry-After", 0)
                            """{"connectionId":"$id","explicitSelectionCount":$impactCount,"hasSibling":true}"""
                                .toJsonResponse()
                        } else {
                            val exact =
                                if (id == expiredExactAccountId) account.copy(expired = true)
                                else account
                            json(exact.row(id))
                        }
                    }
                    "PATCH" -> {
                        val requestBody = body(request)
                        if (requestBody["target"] != account.targetJson()) return rejected(400)
                        renameRequests.incrementAndGet()
                        if (rejectRename) return rejected(503)
                        val name = requestBody.textOrNull("displayName")
                        renameHandler?.invoke(name)?.let {
                            return it
                        }
                        account.name = name
                        if (loseRenameReply) rejected(503) else json(account.row(id))
                    }
                    "DELETE" -> {
                        if (body(request)["target"] != account.targetJson()) return rejected(400)
                        disconnectRequests.incrementAndGet()
                        disconnectStatus?.let {
                            return rejected(it)
                        }
                        accounts.remove(id)
                        if (loseDisconnectReply) return rejected(503)
                        """{"deletedConnectionId":"$id","resolvedSelectionCount":$impactCount,"promotedDefaultConnectionId":null}"""
                            .toJsonResponse()
                    }
                    else -> rejected(405)
                }
            }
            else -> rejected(404)
        }
    }

    private fun defaultConnectorSyncPage(): MockResponse {
        val accountRows =
            accounts.entries
                .filter { (_, account) -> account.customConnectorId == null }
                .mapIndexed { index, (id, account) ->
                    val currentPolicy = policy(id)
                    val allowed =
                        currentPolicy["allowed"]?.jsonPrimitive?.booleanOrNull ?: account.enabled
                    val expiresAt = currentPolicy["expiresAt"]?.jsonPrimitive?.contentOrNull
                    buildJsonObject {
                        put("id", id)
                        put("connectorSlug", account.slug)
                        put("displayName", account.name)
                        put("externalEmail", account.email)
                        put("externalUsername", account.username)
                        put("externalId", JsonNull)
                        put("authMethod", account.authMethod)
                        put("isDefault", account.isDefault)
                        put("chatAccessAllowed", allowed)
                        put("chatAccessExpiresAt", expiresAt)
                        put("needsReconnect", account.expired || account.reconnectReason != null)
                        put(
                            "reconnectReason",
                            account.reconnectReason
                                ?: if (account.expired) "authorization_expired_or_revoked"
                                else null,
                        )
                        val day = (28 - index).coerceAtLeast(1).toString().padStart(2, '0')
                        put("createdAt", "2026-01-${day}T00:00:00Z")
                        put("updatedAt", "2026-01-${day}T00:00:00Z")
                    }
                }
        val grantRows = buildList {
            for ((slug, rules) in firewallRules) {
                for ((permission, rule) in rules) {
                    add(
                        buildJsonObject {
                            put("id", "$slug:$permission")
                            put("connectorSlug", slug)
                            put("permission", permission)
                            put("action", rule.getValue("action"))
                            put("expiresAt", rule["expiresAt"] ?: JsonNull)
                        },
                    )
                }
            }
        }
        return json {
            put("userId", syncUserId)
            put("orgId", syncOrgId)
            putJsonObject("accounts") {
                put("throughSeq", accountRows.size)
                put("reset", true)
                put("deletes", JsonArray(emptyList()))
                put("upserts", JsonArray(accountRows))
            }
            putJsonObject("permissions") {
                put("throughSeq", grantRows.size)
                put("reset", true)
                put("deletes", JsonArray(emptyList()))
                put("upserts", JsonArray(grantRows))
            }
        }
    }

    override fun close() {
        firewallCatalogGate?.countDown()
        firewallWriteGate?.countDown()
        discoveryGate?.countDown()
        keywordDiscoveryGate?.countDown()
        customConnectorsReplyGate?.countDown()
        detailReplyGate?.countDown()
        overviewReplyGate?.countDown()
        syncReplyGate?.countDown()
        accountsReplyGate?.countDown()
        inspectionReplyGate?.countDown()
        policyReadReplyGate?.countDown()
        policyWriteReplyGate?.countDown()
        devicePollReplyGate?.countDown()
        deviceAccountReplyGate?.countDown()
        externalCodeReplyGate?.countDown()
        externalAccountReplyGate?.countDown()
        oauthCompletionReplyGate?.countDown()
        calendarReadbackReplyGate?.countDown()
        manualReplyGate?.countDown()
        manualAccountReplyGate?.countDown()
        renameReplyGate?.countDown()
        disconnectReplyGate?.countDown()
        https.use { transport.closeAndAwaitTermination(5.seconds) }
    }

    private data class CatalogEntry(
        val slug: String,
        val name: String,
        val description: String,
        val category: String,
        val rank: Int? = null,
        val grantKind: String = "auth-code",
    ) {
        fun body(icon: JsonObject, startOptions: String = "[]"): JsonObject {
            val method = if (grantKind == "auth-code") "oauth" else grantKind
            val methodLabel = if (grantKind == "auth-code") "OAuth" else method
            val singleAuth = if (grantKind == "auth-code") "\"oauth\"" else "null"
            val fields =
                if (grantKind == "manual") {
                    listOf(
                            "Workspace",
                            "Region",
                            "Endpoint",
                            "Account ID",
                            "Access key",
                            "Label",
                            "Notes",
                        )
                        .mapIndexed { index, name ->
                            val id = name.lowercase().replace(' ', '-')
                            val type = if (name == "Access key") "password" else "text"
                            """{"id":"$id","label":"$name","required":${index == 0},"placeholder":null,"inputType":"$type"}"""
                        }
                        .joinToString(",", "[", "]")
                } else "[]"
            return Json.parseToJsonElement(
                    """{"slug":"$slug","label":"$name","description":"$description","icon":$icon,"category":"$category",${if (rank != null) """ "popularityRank":$rank,""" else ""}"generation":[],"tags":[],"authMethods":[{"id":"$method","label":"$methodLabel","description":null,"supportsRefresh":true,"grantKind":"$grantKind","manualFields":$fields,"startOptions":$startOptions}],"singleAuthCodeAuthMethodId":$singleAuth,"permissionSummary":{"hasPermissions":true,"permissionCount":2,"hasCategories":false,"hasDefaultPolicyOverrides":false},"connectNotice":null}""",
                )
                .jsonObject
        }
    }

    private data class FixtureAccount(
        val slug: String,
        var name: String?,
        val email: String,
        var enabled: Boolean = false,
        val scopeMismatch: Boolean = false,
        val expired: Boolean = false,
        val authMethod: String = "oauth",
        val isDefault: Boolean = false,
        val username: String? = null,
        val customConnectorId: String? = null,
        val reconnectReason: String? = null,
        val missingRequiredFields: List<String> = emptyList(),
        val configuredFieldKeys: List<String> = emptyList(),
    ) {
        fun targetJson(): JsonObject =
            if (customConnectorId != null) customTarget(customConnectorId) else target(slug)

        private fun JsonObjectBuilder.putProfile() {
            put("authMethod", authMethod)
            put("displayName", name)
            put("externalId", JsonNull)
            put("externalUsername", username)
            put("externalEmail", email)
        }

        private fun JsonObjectBuilder.putConnection() {
            put("target", targetJson())
            putProfile()
            val reason =
                reconnectReason ?: if (expired) "authorization_expired_or_revoked" else null
            put("reconnectReason", reason)
            put("connectionStatus", if (reason != null) "reconnect-required" else "connected")
            put("missingRequiredFields", JsonArray(missingRequiredFields.map(::JsonPrimitive)))
            put("configuredFieldKeys", JsonArray(configuredFieldKeys.map(::JsonPrimitive)))
        }

        fun overview(id: String, allowed: Boolean) = buildJsonObject {
            put("connectionId", id)
            putProfile()
            put("enabled", allowed)
        }

        fun inspection(id: String, includeSetup: Boolean = false) = buildJsonObject {
            putConnection()
            if (includeSetup)
                putJsonObject("setup") {
                    put("scopeMismatch", scopeMismatch)
                    put("oauthScopes", JsonNull)
                    put("tokenExpiresAt", JsonNull)
                }
            put("kind", "available")
            put("connectionId", id)
        }

        fun row(id: String) = buildJsonObject {
            put("id", id)
            putConnection()
            put("isDefault", isDefault)
            put("scopeMismatch", scopeMismatch)
            put("oauthScopes", JsonNull)
            put("tokenExpiresAt", JsonNull)
            put("createdAt", "2026-11-01T00:00:00.000Z")
            put("updatedAt", "2026-11-01T00:00:00.000Z")
        }
    }

    companion object {
        private fun body(request: RecordedRequest) =
            Json.parseToJsonElement(request.body.readUtf8()).jsonObject

        private fun rejected(code: Int) =
            rejectedWithError(code, "TEST_REJECTED", "Fixture request rejected")

        private fun rejectedWithError(code: Int, errorCode: String, message: String) =
            buildJsonObject {
                putJsonObject("error") {
                    put("code", errorCode)
                    put("message", message)
                }
            }
            .toString()
            .toJsonResponse(code)

        private fun parseFixtureFields(body: JsonObject): List<FixtureCustomField> =
            body["fields"]?.jsonArray.orEmpty().map { element ->
                val obj = element.jsonObject
                FixtureCustomField(
                    key = obj.getValue("key").jsonPrimitive.content,
                    label = obj.getValue("label").jsonPrimitive.content,
                    kind = obj.textOrNull("kind") ?: "secret",
                    required = obj.textOrNull("required")?.toBooleanStrictOrNull() ?: true,
                    description = obj.textOrNull("description"),
                )
            }

        private fun JsonObject.textOrNull(key: String) = this[key]?.jsonPrimitive?.contentOrNull

        private fun JsonObject.injections(key: String) =
            get(key)?.jsonArray.orEmpty().map { element ->
                val obj = element.jsonObject
                FixtureCustomInjection(
                    name = obj.getValue("name").jsonPrimitive.content,
                    valueTemplate = obj.getValue("valueTemplate").jsonPrimitive.content,
                )
            }

        private fun parseFixtureOAuthConfig(body: JsonObject): OAuthConfig? {
            val obj = body["oauthConfig"]?.takeUnless { it is JsonNull }?.jsonObject ?: return null
            return OAuthConfig(
                providerAdapter = obj.textOrNull("providerAdapter") ?: "standard",
                clientId = obj.getValue("clientId").jsonPrimitive.content,
                authorizationUrl = obj.getValue("authorizationUrl").jsonPrimitive.content,
                tokenUrl = obj.getValue("tokenUrl").jsonPrimitive.content,
                tokenEndpointAuthMethod =
                    obj.textOrNull("tokenEndpointAuthMethod") ?: "client_secret_post",
                pkceMethod = obj.textOrNull("pkceMethod") ?: "S256",
                scopes = obj["scopes"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
                authorizationParams =
                    obj["authorizationParams"]?.jsonObject.orEmpty().mapValues { (_, v) ->
                        v.jsonPrimitive.content
                    },
            )
        }

        private fun json(build: JsonObjectBuilder.() -> Unit) = json(buildJsonObject(build))

        private fun json(value: JsonElement) = value.toString().toJsonResponse()

        private fun target(slug: String) = buildJsonObject {
            put("kind", "builtin")
            put("connectorSlug", slug)
        }

        private fun customTarget(id: String) = buildJsonObject {
            put("kind", "custom")
            put("customConnectorId", id)
        }
    }
}
