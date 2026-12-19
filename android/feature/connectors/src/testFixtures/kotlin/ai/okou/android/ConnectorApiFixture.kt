package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.connectors.ConnectorService
import java.io.Closeable
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest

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
const val CONNECTOR_DROPBOX_ACCOUNT = "10000000-0000-4000-8000-000000000009"
const val CONNECTOR_STRAVA_MOBILE_URL =
    "https://www.strava.com/oauth/mobile/authorize?client_id=strava-fixture&redirect_uri=https%3A%2F%2Fapp.okou.ai%2Fconnectors%2Fstrava%2Fcallback&response_type=code&scope=read%2Cactivity%3Aread_all%2Cprofile%3Aread_all&state=android-https-v1%3Afixture-strava-state"
const val CONNECTOR_DROPBOX_CLIENT_ID = "fixture-dropbox-app-key"
const val CONNECTOR_DROPBOX_STATE = "android-https-v1:fixture-dropbox-state"
const val CONNECTOR_DROPBOX_CODE_CHALLENGE = "fixture-dropbox-pkce-challenge"
const val CONNECTOR_DROPBOX_SCOPE = "files.metadata.read files.content.read"
const val CONNECTOR_DROPBOX_AUTH_CODE = "fixture-dropbox-pkce-code"
const val CONNECTOR_DROPBOX_AUTHORIZATION_URL =
    "https://www.dropbox.com/oauth2/authorize?client_id=fixture-dropbox-app-key&response_type=code&scope=files.metadata.read+files.content.read&state=android-https-v1%3Afixture-dropbox-state&token_access_type=offline&code_challenge=fixture-dropbox-pkce-challenge&code_challenge_method=S256"
const val CONNECTOR_EXAMPLE_EXTERNAL_CODE = "fixture-authorization-code"
const val CONNECTOR_EXAMPLE_DEVICE_CODE = "ABCD-1234"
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

data class FixtureCustomHeaderInjection(
    val name: String,
    val valueTemplate: String,
)

data class FixtureCustomQueryInjection(
    val name: String,
    val valueTemplate: String,
)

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
    val headerInjections: List<FixtureCustomHeaderInjection> = emptyList(),
    val queryInjections: List<FixtureCustomQueryInjection> = emptyList(),
    val oauthConfig: FixtureCustomOAuthConfig? = providerAdapter?.let {
        FixtureCustomOAuthConfig(providerAdapter = it)
    },
    val managedConnected: Boolean = false,
    val managedAccountId: String? = null,
) {
    fun toJson(
        extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("slug", slug)
        put("displayName", displayName)
        put("kind", kind)
        endpoint?.let { put("endpoint", it) }
        put("prefixTemplates", JsonArray(prefixTemplates.map(::JsonPrimitive)))
        if (accessMode != null && providerAdapter != "feishu") {
            put(
                "access",
                buildJsonObject {
                    put("mode", accessMode)
                    put("owner", accessOwner)
                },
            )
        }
        if (iconDataUrl != null) put("iconDataUrl", iconDataUrl)
        put("authMode", authMode)
        put(
            "fields",
            JsonArray(
                fields.map { field ->
                    buildJsonObject {
                        put("key", field.key)
                        put("label", field.label)
                        put("kind", field.kind)
                        put("required", field.required)
                        field.description?.let { put("description", it) }
                    }
                },
            ),
        )
        put(
            "headerInjections",
            JsonArray(
                headerInjections.map { injection ->
                    buildJsonObject {
                        put("name", injection.name)
                        put("valueTemplate", injection.valueTemplate)
                    }
                },
            ),
        )
        put(
            "queryInjections",
            JsonArray(
                queryInjections.map { injection ->
                    buildJsonObject {
                        put("name", injection.name)
                        put("valueTemplate", injection.valueTemplate)
                    }
                },
            ),
        )
        val effectiveOAuth =
            oauthConfig ?: providerAdapter?.let { FixtureCustomOAuthConfig(providerAdapter = it) }
        if (effectiveOAuth != null) {
            put(
                "oauthConfig",
                buildJsonObject {
                    put("providerAdapter", effectiveOAuth.providerAdapter)
                    put("clientId", effectiveOAuth.clientId)
                    put("authorizationUrl", effectiveOAuth.authorizationUrl)
                    put("tokenUrl", effectiveOAuth.tokenUrl)
                    put("tokenEndpointAuthMethod", effectiveOAuth.tokenEndpointAuthMethod)
                    put("pkceMethod", effectiveOAuth.pkceMethod)
                    put("scopes", JsonArray(effectiveOAuth.scopes.map(::JsonPrimitive)))
                    put(
                        "authorizationParams",
                        buildJsonObject {
                            for ((k, v) in effectiveOAuth.authorizationParams) put(k, v)
                        },
                    )
                },
            )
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

class ConnectorApiFixture(
    includeGrantExamples: Boolean = false,
    private val requireDeviceEnvironment: Boolean = false,
    includeProviderAppExamples: Boolean = false,
) : Closeable {
    private val https = FixtureHttpsServer()
    private val transport: ApiTransport
    val service: ConnectorService
    @Volatile var icons: Map<String, FixtureConnectorIcon> = emptyMap()
    @Volatile var discoveryRequested = CountDownLatch(1)
    @Volatile var discoveryGate: CountDownLatch? = null
    @Volatile var detailReplyGate: CountDownLatch? = null
    @Volatile var omittedFromDefaultBrowse: Set<String> = emptySet()
    @Volatile var unavailableCatalogSlugs: Set<String> = emptySet()
    @Volatile var failDiscovery = false
    @Volatile var failCustomConnectors = false
    @Volatile var denyCustomConnectors = false
    @Volatile var customConnectorsReplyGate: CountDownLatch? = null
    @Volatile var customCreateReplyGate: CountDownLatch? = null
    @Volatile var customUpdateReplyGate: CountDownLatch? = null
    @Volatile var customShareReplyGate: CountDownLatch? = null
    @Volatile var customDeleteReplyGate: CountDownLatch? = null
    @Volatile var customCreateStatus: Int? = null
    @Volatile var customUpdateStatus: Int? = null
    @Volatile var customCreateErrorMessage: String? = null
    @Volatile var customUpdateErrorMessage: String? = null
    @Volatile var customOAuthStartError: Pair<Int, String?>? = null
    @Volatile var customShareStatus: Int? = null
    @Volatile var customDeleteStatus: Int? = null
    val customConnectorRequests = AtomicInteger()
    val customCreateWrites = CopyOnWriteArrayList<JsonObject>()
    val customUpdateWrites = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val customValuesWrites = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val customShareWrites = CopyOnWriteArrayList<Pair<String, String>>()
    val customDeleteRequests = CopyOnWriteArrayList<String>()
    private val customConnectors = linkedMapOf<String, FixtureCustomConnector>()
    private val nextCustomConnectorSequence = AtomicInteger(1)
    private val nextCustomAccountSequence = AtomicInteger(100)
    @Volatile var discoveryRetryAfterSeconds: Long? = null
    @Volatile var failDiscoveryForKeyword: ((String?) -> Boolean)? = null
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
    @Volatile var onReverify: (suspend () -> Unit)? = null
    @Volatile var policyReadReplyGate: CountDownLatch? = null
    val policyReadReplyStarted = CountDownLatch(1)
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
    @Volatile var deferRenameCommit = false
    @Volatile var renameReplyGate: CountDownLatch? = null
    @Volatile var disconnectReplyGate: CountDownLatch? = null
    private val memberPolicies = mutableMapOf<String, Pair<Boolean, String?>>()
    val oauthStartRequests = AtomicInteger()
    val oauthCompletionRequests = AtomicInteger()
    @Volatile var enableAndroidGoogleNative = false
    @Volatile var enableAndroidProviderAppNative = false
    @Volatile var googleNativeCallbackErrorMessage: String? = null
    @Volatile var dropboxCallbackErrorMessage: String? = null
    @Volatile var loseFirstGoogleNativeCallbackReply = false
    @Volatile var loseFirstDropboxCallbackReply = false
    @Volatile var googleNativeCallbackStarted: CountDownLatch? = null
    @Volatile var googleNativeCallbackReplyGate: CountDownLatch? = null
    val oauthStartNativeAuthorizations = CopyOnWriteArrayList<Pair<String, String?>>()
    val googleNativeCallbackRequests = CopyOnWriteArrayList<Pair<String, Map<String, String?>>>()
    val dropboxCallbackRequests = CopyOnWriteArrayList<Map<String, String?>>()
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
    private var pendingRename: Pair<String, String?>? = null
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
            add(
                CatalogEntry(
                    CONNECTOR_DEVICE_EXAMPLE,
                    "Device authorization sample",
                    "Connect using a code supplied by the service.",
                    "engineering-team-execution",
                    null,
                    grantKind = "device-auth",
                ),
            )
            add(
                CatalogEntry(
                    CONNECTOR_MANUAL_EXAMPLE,
                    "Manual setup sample",
                    "Set up a sample workspace account.",
                    "engineering-team-execution",
                    null,
                    grantKind = "manual",
                ),
            )
            add(
                CatalogEntry(
                    CONNECTOR_EXTERNAL_EXAMPLE,
                    "External code sample",
                    "Connect with an authorization code from the provider.",
                    "engineering-team-execution",
                    null,
                    grantKind = "external-code",
                ),
            )
        }
        add(CatalogEntry("gmail", "Gmail", "查找邮件、整理往来记录和起草回复。", "email", 1))
        add(CatalogEntry("slack", "Slack", "查找团队消息、读取频道并起草更新。", "communication-collaboration", 2))
        if (includeProviderAppExamples) {
            add(
                CatalogEntry(
                    "strava",
                    "Strava",
                    "Read workouts and athlete activity history.",
                    "fitness",
                    null,
                ),
            )
            add(
                CatalogEntry(
                    "dropbox",
                    "Dropbox",
                    "Browse and read files stored in Dropbox.",
                    "docs-files-knowledge",
                    null,
                ),
            )
        }
        add(
            CatalogEntry(
                "google-drive",
                "Google Drive",
                "找到文件并阅读已有资料。",
                "docs-files-knowledge",
                null,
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
                    if (url.encodedPath.startsWith("/fixture-icons/")) return rejected(404)
                    if (request.getHeader("Authorization") != "Bearer connector-test")
                        return rejected(401)
                    when (url.encodedPath) {
                        "/api/connector-account-access" ->
                            chatConnectorReads.add(
                                url.encodedPath to url.queryParameter("threadId"),
                            )
                        "/api/connector-accounts/connections",
                        "/api/connector-account-access/policies" ->
                            chatConnectorReads.add(
                                url.encodedPath to url.queryParameter("connectorSlug"),
                            )
                    }
                    if (url.encodedPath == "/api/connector-accounts/connections") {
                        accountsReplyGate?.await()
                    }
                    if (url.encodedPath == "/api/custom-connectors" && request.method == "GET") {
                        customConnectorsReplyGate?.await()
                    }
                    if (url.encodedPath == "/api/custom-connectors" && request.method == "POST") {
                        customCreateReplyGate?.await()
                    }
                    if (
                        url.pathSegments.size == 3 &&
                            url.pathSegments[0] == "api" &&
                            url.pathSegments[1] == "custom-connectors" &&
                            request.method == "PUT"
                    ) {
                        customUpdateReplyGate?.await()
                    }
                    if (
                        url.pathSegments.size == 4 &&
                            url.pathSegments[0] == "api" &&
                            url.pathSegments[1] == "custom-connectors" &&
                            url.pathSegments[3] == "access" &&
                            request.method == "PUT"
                    ) {
                        customShareReplyGate?.await()
                    }
                    if (
                        url.pathSegments.size == 3 &&
                            url.pathSegments[0] == "api" &&
                            url.pathSegments[1] == "custom-connectors" &&
                            request.method == "DELETE"
                    ) {
                        customDeleteReplyGate?.await()
                    }
                    if (
                        request.method == "GET" &&
                            url.pathSegments.getOrNull(1) == "connector-catalog" &&
                            url.pathSegments.getOrNull(3) == "permissions"
                    ) {
                        val gate = firewallCatalogGate
                        firewallCatalogStarted?.countDown()
                        gate?.await()
                    }
                    if (
                        request.method == "PUT" && url.encodedPath == "/api/connector-permissions"
                    ) {
                        val gate = firewallWriteGate
                        firewallWriteStarted.countDown()
                        gate?.await()
                    }
                    if (url.encodedPath == "/api/connector-catalog/discovery") {
                        val keyword = url.queryParameter("keyword")
                        discoveryRequested.countDown()
                        discoveryGate?.await()
                        if (failDiscovery || failDiscoveryForKeyword?.invoke(keyword) == true) {
                            val response = rejected(503)
                            discoveryRetryAfterSeconds?.let {
                                response.setHeader("Retry-After", it)
                            }
                            return response
                        }
                        val category = url.queryParameter("category")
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
                        return json(
                            buildJsonObject {
                                put("connectors", JsonArray(matched.map { it.body(icon(it.slug)) }))
                                put("totalConnectorCount", available.size)
                                put(
                                    "categoryConnectorCounts",
                                    buildJsonObject {
                                        for ((key, entry) in available.groupBy { it.category }) put(
                                            key,
                                            entry.size,
                                        )
                                    },
                                )
                            },
                        )
                    }
                    if (request.method == "GET") {
                        when (url.encodedPath) {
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
                    if (url.encodedPath == "/api/connector-accounts/connections")
                        onAccountListReply?.invoke()
                    if (url.encodedPath == "/api/connector-account-access") {
                        overviewRequests.incrementAndGet()
                        val gate = overviewReplyGate
                        overviewReplyStarted?.countDown()
                        gate?.await()
                    }
                    if (url.pathSegments.getOrNull(2) == "oauth-completions") {
                        val attempt = oauthCompletionRequests.incrementAndGet()
                        val gate = oauthCompletionReplyGate
                        oauthCompletionReplyStarted?.countDown()
                        if (attempt >= oauthCompletionReplyGateAttempt) gate?.await()
                    }
                    if (url.encodedPath == "/api/connector-accounts/inspect")
                        inspectionReplyGate?.await()
                    if (url.encodedPath == "/api/connector-account-access/policies") {
                        val gate = policyReadReplyGate
                        policyReadReplyStarted.countDown()
                        gate?.await()
                    }
                    if (url.pathSegments.size == 3 && url.pathSegments[1] == "connector-catalog")
                        detailReplyGate?.await()
                    if (request.method == "POST" && url.encodedPath == DEVICE_POLL_PATH) {
                        devicePollReplyStarted.countDown()
                        devicePollReplyGate?.await()
                    }
                    if (request.method == "POST" && url.encodedPath == EXTERNAL_COMPLETE_PATH)
                        externalCodeReplyGate?.await()
                    if (
                        request.method == "GET" &&
                            (url.encodedPath == "/api/connectors/gmail/callback" ||
                                url.encodedPath == "/api/connectors/$CONNECTOR_CALENDAR/callback")
                    ) {
                        googleNativeCallbackStarted?.countDown()
                        googleNativeCallbackReplyGate?.await()
                    }
                    if (request.method == "POST" && url.encodedPath == MANUAL_GRANT_PATH) {
                        manualReplyStarted.countDown()
                        manualReplyGate?.await()
                    }
                    if (
                        request.method == "PATCH" &&
                            url.pathSegments.getOrNull(1) == "connector-accounts"
                    )
                        renameReplyGate?.await()
                    if (
                        request.method == "DELETE" &&
                            url.pathSegments.getOrNull(1) == "connector-accounts"
                    )
                        disconnectReplyGate?.await()
                    if (
                        request.method == "PUT" &&
                            url.pathSegments.getOrNull(1) == "connector-account-access" &&
                            url.pathSegments.last() == "policy"
                    ) {
                        val id = url.pathSegments[2]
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
                    if (rejectConnection)
                        throw ApiFailure.Network(ConnectException("Fixture connection refused"))
                    if (unauthenticated) null else "connector-test"
                },
                version = "0.1.0",
            )
        service = ConnectorService(transport) { onReverify?.invoke() }
    }

    fun authorizeGmail() {
        synchronized(accounts) {
            accounts[CONNECTOR_GMAIL_ACCOUNT] = FixtureAccount("gmail", null, "gmail@example.com")
            oauthCompletion = CONNECTOR_GMAIL_ACCOUNT
        }
    }

    fun seedStravaReconnectAccount() {
        synchronized(accounts) {
            accounts[CONNECTOR_STRAVA_ACCOUNT] =
                FixtureAccount(
                    "strava",
                    "Ada Runner",
                    "ada@example.com",
                    expired = true,
                    isDefault = true,
                )
            oauthCompletion = null
        }
    }

    fun authorizeStrava() {
        synchronized(accounts) {
            accounts[CONNECTOR_STRAVA_ACCOUNT] =
                FixtureAccount("strava", "Ada Runner", "ada@example.com", isDefault = true)
            oauthCompletion = CONNECTOR_STRAVA_ACCOUNT
        }
    }

    fun seedDropboxReconnectAccount() {
        synchronized(accounts) {
            accounts[CONNECTOR_DROPBOX_ACCOUNT] =
                FixtureAccount(
                    "dropbox",
                    "Dropbox User",
                    "dropbox@example.com",
                    expired = true,
                    isDefault = true,
                )
            oauthCompletion = null
        }
    }

    fun authorizeDropbox() {
        synchronized(accounts) {
            accounts[CONNECTOR_DROPBOX_ACCOUNT] =
                FixtureAccount("dropbox", "Dropbox User", "dropbox@example.com", isDefault = true)
            oauthCompletion = CONNECTOR_DROPBOX_ACCOUNT
        }
    }

    fun reauthorizeCalendar() {
        synchronized(accounts) {
            val id = CONNECTOR_CALENDAR_SECONDARY
            accounts[id] = accounts.getValue(id).copy(scopeMismatch = false)
            oauthCompletion = id
        }
    }

    fun connectCalendarSecondary() {
        synchronized(accounts) {
            accounts[CONNECTOR_CALENDAR_SECONDARY] =
                FixtureAccount(CONNECTOR_CALENDAR, "协作日历", "team@example.com")
        }
    }

    fun selectDefaultAccount(id: String) {
        synchronized(accounts) {
            val slug = accounts.getValue(id).slug
            accounts.replaceAll { candidate, account ->
                if (account.slug == slug) account.copy(isDefault = candidate == id) else account
            }
        }
    }

    fun addAccount(
        slug: String,
        id: String,
        name: String = slug,
        email: String = "$slug@example.com",
    ) {
        synchronized(accounts) { accounts[id] = FixtureAccount(slug, name, email, enabled = true) }
    }

    fun removeAccount(id: String) {
        synchronized(accounts) { accounts.remove(id) }
    }

    fun setFirewallGrant(
        slug: String,
        permission: String,
        action: String,
        expiresAt: Instant? = null,
    ) {
        synchronized(firewallRules) {
            firewallRules.getOrPut(slug, ::mutableMapOf)[permission] =
                firewallRule(permission, action, expiresAt)
        }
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
            else payload["target"]?.jsonObject?.get("connectorSlug")?.jsonPrimitive?.contentOrNull
        if (targetSlug == null) return rejected(400)
        if (payload != null && payload["target"] != target(targetSlug)) return rejected(400)
        if (!write) firewallReads += targetSlug
        if (accounts.values.none { it.slug == targetSlug }) return rejected(404)
        if (payload != null) {
            firewallWrites += payload
            (firewallWriteStatusForSlug?.invoke(targetSlug) ?: firewallWriteStatus)?.let {
                val response = rejected(it)
                firewallWriteRetryAfterSeconds?.let { seconds ->
                    response.setHeader("Retry-After", seconds)
                }
                return response
            }
        }
        return synchronized(firewallRules) {
            val now = Clock.System.now()
            val grants = firewallRules.getOrPut(targetSlug, ::mutableMapOf)
            grants.values.removeAll { rule ->
                rule["expiresAt"]?.jsonPrimitive?.contentOrNull?.let(Instant::parse)?.let {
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
                        when (rule["expiresIn"]?.jsonPrimitive?.contentOrNull) {
                            "1h" -> now + 1.hours
                            "24h" -> now + 24.hours
                            "7d" -> now + 168.hours
                            null ->
                                grants[name]
                                    ?.get("expiresAt")
                                    ?.jsonPrimitive
                                    ?.contentOrNull
                                    ?.let(Instant::parse)
                                    .takeIf { action == "allow" }
                            else -> null
                        }
                    grants[name] = firewallRule(name, action, expiresAt)
                }
                if (loseFirewallReply) return rejected(503)
            }
            json(
                buildJsonObject {
                    put("target", target(targetSlug))
                    put("grants", JsonArray(grants.values.toList()))
                },
            )
        }
    }

    fun setAccountName(id: String, name: String) {
        synchronized(accounts) { accounts.getValue(id).name = name }
    }

    fun addCustomConnector(connector: FixtureCustomConnector) {
        synchronized(accounts) { customConnectors[connector.id] = connector }
    }

    fun updateCustomConnector(
        id: String,
        update: (FixtureCustomConnector) -> FixtureCustomConnector,
    ) {
        synchronized(accounts) {
            customConnectors[id]?.let { customConnectors[id] = update(it) }
        }
    }

    fun removeCustomConnector(id: String) {
        synchronized(accounts) {
            customConnectors.remove(id)
            accounts.values.removeAll { it.customConnectorId == id }
        }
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
    ) {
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
    }

    fun commitDeferredRename() {
        synchronized(accounts) {
            val (id, name) = checkNotNull(pendingRename)
            accounts.getValue(id).name = name
            pendingRename = null
        }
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

    private fun respond(request: RecordedRequest): MockResponse {
        val url = checkNotNull(request.requestUrl)
        val path = url.encodedPath
        val parts = url.pathSegments
        val queryKind = url.queryParameter("kind")
        val querySlug = url.queryParameter("connectorSlug")
        val queryCustomId = url.queryParameter("customConnectorId")
        return when {
            path == "/api/feature-switches/enabled" -> jsonResponse("""{"enabled":[]}""")
            path == "/api/custom-connectors" && request.method == "GET" -> {
                customConnectorRequests.incrementAndGet()
                if (denyCustomConnectors) return rejected(403)
                if (failCustomConnectors) return rejected(503).setHeader("Retry-After", 0)
                val snapshot = customConnectors.values.toList()
                json(
                    buildJsonObject {
                        put(
                            "connectors",
                            JsonArray(snapshot.map { it.toJson() }),
                        )
                    },
                )
            }
            path == "/api/custom-connectors" && request.method == "POST" -> {
                val requestBody = body(request)
                customCreateWrites += requestBody
                customCreateErrorMessage?.let { message ->
                    return rejectedWithError(customCreateStatus ?: 400, "BAD_REQUEST", message)
                }
                customCreateStatus?.let {
                    return rejected(it)
                }
                val kind = requestBody["kind"]?.jsonPrimitive?.contentOrNull ?: "http"
                val displayName =
                    requestBody["displayName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (displayName.isEmpty()) return rejected(400)
                val prefixes =
                    requestBody["prefixTemplates"]?.jsonArray.orEmpty().map {
                        it.jsonPrimitive.content
                    }
                if (kind == "http") {
                    val badPrefix = prefixes.firstOrNull { !it.startsWith("https://") }
                    if (badPrefix != null) {
                        return rejectedWithError(
                            400,
                            "BAD_REQUEST",
                            "Invalid prefix URL: $badPrefix",
                        )
                    }
                }
                val endpoint = requestBody["endpoint"]?.jsonPrimitive?.contentOrNull
                val authMode = requestBody["authMode"]?.jsonPrimitive?.contentOrNull ?: "none"
                val iconDataUrl =
                    requestBody["iconDataUrl"]
                        ?.takeUnless { it is JsonNull }
                        ?.jsonPrimitive
                        ?.contentOrNull
                val fields = parseFixtureFields(requestBody)
                val headers = parseFixtureHeaders(requestBody)
                val queries = parseFixtureQueries(requestBody)
                val oauthConfig = parseFixtureOAuthConfig(requestBody)
                val seq = nextCustomConnectorSequence.getAndIncrement()
                val newId = "60000000-0000-4000-8000-%012d".format(seq)
                val created =
                    FixtureCustomConnector(
                        id = newId,
                        slug = "_custom_$seq",
                        displayName = displayName,
                        kind = kind,
                        endpoint = endpoint,
                        prefixTemplates = if (kind == "http") prefixes else emptyList(),
                        authMode = authMode,
                        providerAdapter = oauthConfig?.providerAdapter,
                        iconDataUrl = iconDataUrl,
                        accessMode = "private",
                        accessOwner = true,
                        fields = fields,
                        headerInjections = headers,
                        queryInjections = queries,
                        oauthConfig = oauthConfig,
                    )
                customConnectors[newId] = created
                json(created.toJson()).setResponseCode(201)
            }
            parts.size == 3 &&
                parts[0] == "api" &&
                parts[1] == "custom-connectors" &&
                request.method == "PUT" -> {
                val id = parts[2]
                val requestBody = body(request)
                customUpdateWrites += id to requestBody
                customUpdateErrorMessage?.let { message ->
                    return rejectedWithError(customUpdateStatus ?: 400, "BAD_REQUEST", message)
                }
                customUpdateStatus?.let {
                    return rejected(it)
                }
                val existing = customConnectors[id] ?: return rejected(404)
                if (
                    existing.providerAdapter == "feishu" ||
                        (!existing.accessOwner && existing.accessMode != "editor")
                ) {
                    return rejected(403)
                }
                val kind = requestBody["kind"]?.jsonPrimitive?.contentOrNull ?: existing.kind
                val displayName =
                    requestBody["displayName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (displayName.isEmpty()) return rejected(400)
                val prefixes =
                    requestBody["prefixTemplates"]?.jsonArray.orEmpty().map {
                        it.jsonPrimitive.content
                    }
                if (kind == "http") {
                    val badPrefix = prefixes.firstOrNull { !it.startsWith("https://") }
                    if (badPrefix != null) {
                        return rejectedWithError(
                            400,
                            "BAD_REQUEST",
                            "Invalid prefix URL: $badPrefix",
                        )
                    }
                }
                val endpoint = requestBody["endpoint"]?.jsonPrimitive?.contentOrNull
                val authMode =
                    requestBody["authMode"]?.jsonPrimitive?.contentOrNull ?: existing.authMode
                val iconDataUrl =
                    when {
                        "iconDataUrl" !in requestBody -> existing.iconDataUrl
                        requestBody["iconDataUrl"] is JsonNull -> null
                        else -> requestBody["iconDataUrl"]?.jsonPrimitive?.contentOrNull
                    }
                val fields = parseFixtureFields(requestBody)
                val headers = parseFixtureHeaders(requestBody)
                val queries = parseFixtureQueries(requestBody)
                val oauthConfig = parseFixtureOAuthConfig(requestBody)
                val clientSecretRotated =
                    requestBody["oauthConfig"]
                        ?.takeUnless { it is JsonNull }
                        ?.jsonObject
                        ?.get("clientSecret")
                        ?.takeUnless { it is JsonNull }
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?.isNotBlank() == true
                val disconnectedOAuth =
                    existing.authMode == "oauth" &&
                        (authMode != "oauth" ||
                            existing.kind != kind ||
                            existing.endpoint != endpoint ||
                            existing.prefixTemplates !=
                                (if (kind == "http") prefixes else emptyList()) ||
                            existing.oauthConfig != oauthConfig ||
                            clientSecretRotated)
                val disconnectedAutomatic =
                    existing.authMode == "automatic" &&
                        (authMode != "automatic" || existing.endpoint != endpoint)
                val updated =
                    existing.copy(
                        displayName = displayName,
                        kind = kind,
                        endpoint = endpoint,
                        prefixTemplates = if (kind == "http") prefixes else emptyList(),
                        authMode = authMode,
                        providerAdapter = oauthConfig?.providerAdapter,
                        iconDataUrl = iconDataUrl,
                        fields = fields,
                        headerInjections = headers,
                        queryInjections = queries,
                        oauthConfig = oauthConfig,
                    )
                customConnectors[id] = updated
                if (disconnectedOAuth || disconnectedAutomatic) {
                    accounts.values.removeAll { it.customConnectorId == id }
                }
                json(updated.toJson())
            }
            parts.size == 3 &&
                parts[0] == "api" &&
                parts[1] == "custom-connectors" &&
                request.method == "GET" -> {
                if (denyCustomConnectors) return rejected(403)
                if (failCustomConnectors) return rejected(503).setHeader("Retry-After", 0)
                val connector = customConnectors[parts[2]] ?: return rejected(404)
                json(connector.toJson())
            }
            parts.size == 4 &&
                parts[0] == "api" &&
                parts[1] == "custom-connectors" &&
                parts[3] == "access" &&
                request.method == "PUT" -> {
                val id = parts[2]
                val requestBody = body(request)
                val mode = requestBody["mode"]?.jsonPrimitive?.contentOrNull ?: return rejected(400)
                if (mode !in setOf("private", "viewer", "editor")) return rejected(400)
                customShareWrites += id to mode
                customShareStatus?.let {
                    return rejected(it)
                }
                val connector = customConnectors[id] ?: return rejected(404)
                if (connector.providerAdapter == "feishu" || !connector.accessOwner) {
                    return rejected(403)
                }
                customConnectors[id] = connector.copy(accessMode = mode)
                MockResponse().setResponseCode(204)
            }
            parts.size == 3 &&
                parts[0] == "api" &&
                parts[1] == "custom-connectors" &&
                request.method == "DELETE" -> {
                val id = parts[2]
                customDeleteRequests += id
                customDeleteStatus?.let {
                    return rejected(it)
                }
                val connector = customConnectors[id] ?: return rejected(404)
                if (connector.providerAdapter == "feishu" || !connector.accessOwner) {
                    return rejected(403)
                }
                customConnectors.remove(id)
                accounts.values.removeAll { it.customConnectorId == id }
                MockResponse().setResponseCode(204)
            }
            parts.size == 4 &&
                parts[0] == "api" &&
                parts[1] == "custom-connectors" &&
                parts[3] == "values" &&
                request.method == "PUT" -> {
                val connector = customConnectors[parts[2]] ?: return rejected(404)
                val requestBody = body(request)
                customValuesWrites += connector.id to requestBody
                val accountSpec = requestBody["account"]?.jsonObject ?: return rejected(400)
                val intent = accountSpec["intent"]?.jsonPrimitive?.contentOrNull
                val submittedKeys =
                    requestBody["values"]?.jsonArray.orEmpty().mapNotNull {
                        it.jsonObject["key"]?.jsonPrimitive?.contentOrNull
                    }
                val connectionId =
                    if (intent == "reconnect") {
                        val existingId =
                            accountSpec["connectionId"]?.jsonPrimitive?.contentOrNull
                                ?: return rejected(400)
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
                        val seq = nextCustomAccountSequence.incrementAndGet()
                        val newId = "30000000-0000-4000-8000-%012d".format(seq)
                        accounts[newId] =
                            FixtureAccount(
                                slug = connector.id,
                                name =
                                    accountSpec["displayName"]?.jsonPrimitive?.contentOrNull
                                        ?: connector.displayName,
                                email = "",
                                enabled = true,
                                authMethod = connector.authMode,
                                isDefault =
                                    accounts.values.none {
                                        it.customConnectorId == connector.id && it.isDefault
                                    },
                                customConnectorId = connector.id,
                                configuredFieldKeys = submittedKeys,
                            )
                        newId
                    }
                json(connector.toJson(mapOf("connectionId" to JsonPrimitive(connectionId))))
            }
            parts.size == 5 &&
                parts[0] == "api" &&
                parts[1] == "custom-connectors" &&
                parts[3] == "oauth2" &&
                parts[4] == "start" &&
                request.method == "POST" -> {
                val connector = customConnectors[parts[2]] ?: return rejected(404)
                if (request.getHeader("x-okou-native-connector-callback") != "android-https")
                    return rejected(400)
                oauthStartRequests.incrementAndGet()
                customOAuthStartError?.let { (status, code) ->
                    return if (code != null) {
                        rejectedWithError(status, code, "Automatic OAuth failure")
                    } else {
                        rejected(status)
                    }
                }
                val requestBody = body(request)
                val accountSpec = requestBody["account"]?.jsonObject ?: return rejected(400)
                val intent = accountSpec["intent"]?.jsonPrimitive?.contentOrNull
                val existingId = accountSpec["connectionId"]?.jsonPrimitive?.contentOrNull
                if (connector.authMode == "automatic") {
                    val connectionId =
                        if (intent == "reconnect" && existingId != null) {
                            val existing = accounts[existingId] ?: return rejected(404)
                            accounts[existingId] =
                                existing.copy(expired = false, reconnectReason = null)
                            existingId
                        } else {
                            val seq = nextCustomAccountSequence.incrementAndGet()
                            val newId = "30000000-0000-4000-8000-%012d".format(seq)
                            accounts[newId] =
                                FixtureAccount(
                                    slug = connector.id,
                                    name = connector.displayName,
                                    email = "",
                                    enabled = true,
                                    authMethod = "automatic",
                                    isDefault = true,
                                    customConnectorId = connector.id,
                                )
                            newId
                        }
                    json(
                        buildJsonObject {
                            put("result", "connected")
                            put("connector", connector.toJson())
                            put("connectionId", connectionId)
                        },
                    )
                } else {
                    json(
                        buildJsonObject {
                            put("result", "authorization")
                            put("authorizationUrl", CONNECTOR_AUTHORIZATION_URL)
                            existingId?.let { put("connectionId", it) }
                            put("oauthAttemptId", CONNECTOR_OAUTH_ATTEMPT)
                        },
                    )
                }
            }
            path == "/api/connector-account-access" -> {
                rejectOverviewStatus?.let {
                    return rejected(it)
                }
                if (failChatOverview) return rejected(503).setHeader("Retry-After", 0)
                json(
                    JsonArray(
                        accounts.entries
                            .groupBy { it.value.customConnectorId to it.value.slug }
                            .map { (groupKey, rows) ->
                                val (customId, slug) = groupKey
                                buildJsonObject {
                                    if (customId != null) {
                                        val custom = customConnectors[customId]
                                        put("target", customTarget(customId))
                                        put("label", custom?.displayName ?: customId)
                                        put("icon", JsonNull)
                                        put("hasPermissions", false)
                                    } else {
                                        put("target", target(slug))
                                        put("label", entries.first { it.slug == slug }.name)
                                        put("icon", icon(slug))
                                        put("hasPermissions", true)
                                    }
                                    put(
                                        "accounts",
                                        JsonArray(
                                            rows.map { (id, account) ->
                                                buildJsonObject {
                                                    put("connectionId", id)
                                                    put("displayName", account.name)
                                                    put("authMethod", account.authMethod)
                                                    put(
                                                        "externalId",
                                                        Json.parseToJsonElement("null"),
                                                    )
                                                    put("externalUsername", account.username)
                                                    put("externalEmail", account.email)
                                                    put(
                                                        "enabled",
                                                        memberPolicies[id]?.first
                                                            ?: account.enabled,
                                                    )
                                                }
                                            },
                                        ),
                                    )
                                }
                            },
                    ),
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
                    jsonResponse(
                        """{"permissions":{"connectorSlug":"$slug","label":"${entry.name}","icon":${icon(entry.slug)},"permissionCount":$count,"permissions":[$items],"categories":$categories,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"deny"}}}""",
                    )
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
                    json(
                        buildJsonObject {
                            put("connector", entry.body(icon(entry.slug), startOptions))
                        },
                    )
                }
            }
            path == "/api/connector-permissions" -> firewallGrants(request, querySlug)
            path == "/api/connector-accounts/inspect" -> {
                val selected = body(request).getValue("selections").jsonArray
                json(
                    buildJsonObject {
                        put(
                            "results",
                            JsonArray(
                                selected.mapNotNull {
                                    val selection = it.jsonObject
                                    val id =
                                        selection.getValue("connectionId").jsonPrimitive.content
                                    val account = accounts[id] ?: return@mapNotNull null
                                    if (selection["target"] != account.targetJson())
                                        return@mapNotNull null
                                    val common =
                                        account.row(id).filterKeys { key ->
                                            key in
                                                setOf(
                                                    "target",
                                                    "authMethod",
                                                    "displayName",
                                                    "externalId",
                                                    "externalUsername",
                                                    "externalEmail",
                                                    "connectionStatus",
                                                    "reconnectReason",
                                                    "missingRequiredFields",
                                                    "configuredFieldKeys",
                                                )
                                        }
                                    JsonObject(
                                        common +
                                            buildJsonObject {
                                                put("kind", "available")
                                                put("connectionId", id)
                                            },
                                    )
                                },
                            ),
                        )
                    },
                )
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
                val matching =
                    when (queryKind) {
                        "builtin" -> {
                            if (
                                querySlug == null ||
                                    url.queryParameter("includeScopeMismatch") != "true"
                            )
                                return rejected(400)
                            accounts
                                .filterValues {
                                    it.customConnectorId == null && it.slug == querySlug
                                }
                                .map { (id, account) -> account.row(id) }
                        }
                        "custom" -> {
                            if (queryCustomId == null) return rejected(400)
                            accounts
                                .filterValues {
                                    it.customConnectorId?.equals(
                                        queryCustomId,
                                        ignoreCase = true,
                                    ) == true
                                }
                                .map { (id, account) -> account.row(id) }
                        }
                        else -> return rejected(400)
                    }
                json(
                    buildJsonObject {
                        put("connections", JsonArray(matching.take(limit)))
                        put("nextCursor", Json.parseToJsonElement("null"))
                        put(
                            "defaultConnection",
                            matching.firstOrNull { it["isDefault"] == JsonPrimitive(true) }
                                ?: Json.parseToJsonElement("null"),
                        )
                    },
                )
            }
            path == "/api/connector-account-access/policies" -> {
                rejectPolicyReadStatus?.let {
                    return rejected(it)
                }
                if (denyPolicyReads) return rejected(403)
                val ids =
                    when (queryKind) {
                        "builtin" ->
                            accounts
                                .filterValues {
                                    it.customConnectorId == null && it.slug == querySlug
                                }
                                .keys
                        "custom" ->
                            accounts
                                .filterValues {
                                    it.customConnectorId?.equals(
                                        queryCustomId,
                                        ignoreCase = true,
                                    ) == true
                                }
                                .keys
                        else -> return rejected(403)
                    }
                json(JsonArray(ids.map(::policy)))
            }
            parts.getOrNull(1) == "connector-account-access" && parts.getOrNull(3) == "approve" -> {
                val id = parts[2]
                val account = accounts[id] ?: return rejected(404)
                val requestBody = body(request)
                if (request.method != "POST" || requestBody["target"] != account.targetJson())
                    return rejected(403)
                memberApprovals += id
                memberApprovalDurations +=
                    id to requestBody["expiresIn"]?.jsonPrimitive?.contentOrNull
                memberPolicies[id] = true to (Clock.System.now() + 1.hours).toString()
                if (loseMemberApprovalReply) rejected(503) else json(policy(id))
            }
            parts.getOrNull(1) == "connector-account-access" && parts.getOrNull(3) == "policy" -> {
                val id = parts[2]
                val account = accounts[id] ?: return rejected(404)
                val requestBody = body(request)
                if (request.method != "PUT" || requestBody["target"] != account.targetJson())
                    return rejected(403)
                val choice = requestBody["policy"]?.jsonPrimitive?.contentOrNull
                if (choice != null) policyWriteChoices.add(id to choice)
                policyWriteHandler?.invoke(id, choice.orEmpty())?.let {
                    return it
                }
                rejectPolicyWrite?.let {
                    val response = rejected(it)
                    policyWriteRetryAfterSeconds?.let { sec ->
                        response.setHeader("Retry-After", sec)
                    }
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
                val matchesTarget =
                    when (queryKind) {
                        "custom" ->
                            account.customConnectorId?.equals(queryCustomId, ignoreCase = true) ==
                                true
                        else -> account.customConnectorId == null && account.slug == querySlug
                    }
                if (parts.last() != latestOauthAttemptId || !matchesTarget) return rejected(404)
                jsonResponse("""{"connectionId":"$id"}""")
            }
            request.method == "POST" &&
                (path == "/api/connectors/gmail/oauth/start" ||
                    path == "/api/connectors/$CONNECTOR_CALENDAR/oauth/start" ||
                    path == "/api/connectors/slack/oauth/start" ||
                    path == "/api/connectors/strava/oauth/start" ||
                    path == "/api/connectors/dropbox/oauth/start") -> {
                oauthStartRequests.incrementAndGet()
                val slug = parts[2]
                val requestBody = body(request)
                val account = requestBody["account"]?.jsonObject ?: return rejected(400)
                val expectedReconnectId =
                    when {
                        slug == CONNECTOR_CALENDAR -> CONNECTOR_CALENDAR_SECONDARY
                        slug == "strava" && CONNECTOR_STRAVA_ACCOUNT in accounts ->
                            CONNECTOR_STRAVA_ACCOUNT
                        slug == "dropbox" && CONNECTOR_DROPBOX_ACCOUNT in accounts ->
                            CONNECTOR_DROPBOX_ACCOUNT
                        else -> null
                    }
                val reconnect = account["intent"]?.jsonPrimitive?.contentOrNull == "reconnect"
                val expectedIntent = if (slug == CONNECTOR_CALENDAR) "reconnect" else null
                val nativeAppAuthorization =
                    requestBody["nativeAppAuthorization"]?.jsonPrimitive?.contentOrNull
                val nativeAppClientId =
                    requestBody["nativeAppClientId"]?.jsonPrimitive?.contentOrNull
                oauthStartNativeAuthorizations += slug to nativeAppAuthorization
                if (
                    requestBody["authMethod"]?.jsonPrimitive?.contentOrNull != "oauth" ||
                        requestBody["nativeCallback"]?.jsonPrimitive?.contentOrNull !=
                            "android-https" ||
                        (nativeAppAuthorization != null && nativeAppAuthorization != "android") ||
                        (expectedIntent != null &&
                            account["intent"]?.jsonPrimitive?.contentOrNull != expectedIntent) ||
                        (!reconnect && account["intent"]?.jsonPrimitive?.contentOrNull != "add") ||
                        (reconnect &&
                            (expectedReconnectId == null ||
                                account["connectionId"]?.jsonPrimitive?.contentOrNull !=
                                    expectedReconnectId))
                )
                    return rejected(400)
                val scopes =
                    if (slug == CONNECTOR_CALENDAR) {
                        listOf(
                            "https://www.googleapis.com/auth/calendar",
                            "https://www.googleapis.com/auth/userinfo.email",
                        )
                    } else {
                        listOf(
                            "https://www.googleapis.com/auth/gmail.modify",
                            "openid",
                            "email",
                            "profile",
                        )
                    }
                val isGoogleSlug = slug == "gmail" || slug == CONNECTOR_CALENDAR
                val isProviderAppSlug = slug == "strava" || slug == "dropbox"
                val useGoogleNative =
                    enableAndroidGoogleNative && isGoogleSlug && nativeAppAuthorization == "android"
                val useProviderAppNative =
                    enableAndroidProviderAppNative &&
                        isProviderAppSlug &&
                        nativeAppAuthorization == "android" &&
                        (slug != "dropbox" || nativeAppClientId == CONNECTOR_DROPBOX_CLIENT_ID)
                val attemptId =
                    if (
                        (enableAndroidGoogleNative && isGoogleSlug && !useGoogleNative) ||
                            (enableAndroidProviderAppNative &&
                                isProviderAppSlug &&
                                !useProviderAppNative)
                    ) {
                        CONNECTOR_FALLBACK_OAUTH_ATTEMPT
                    } else {
                        CONNECTOR_OAUTH_ATTEMPT
                    }
                val startUrl =
                    when {
                        useProviderAppNative && slug == "strava" -> CONNECTOR_STRAVA_MOBILE_URL
                        useProviderAppNative && slug == "dropbox" ->
                            CONNECTOR_DROPBOX_AUTHORIZATION_URL
                        else -> CONNECTOR_AUTHORIZATION_URL
                    }
                latestOauthAttemptId = attemptId
                json(
                    buildJsonObject {
                        put("authorizationUrl", startUrl)
                        put("oauthAttemptId", attemptId)
                        if (useGoogleNative) {
                            put(
                                "nativeAppAuthorization",
                                buildJsonObject {
                                    put("provider", "google")
                                    put(
                                        "serverClientId",
                                        CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID,
                                    )
                                    put("scopes", JsonArray(scopes.map(::JsonPrimitive)))
                                    put("state", CONNECTOR_GOOGLE_NATIVE_STATE)
                                },
                            )
                        } else if (useProviderAppNative) {
                            put(
                                "nativeAppAuthorization",
                                buildJsonObject { put("provider", slug) },
                            )
                        }
                    },
                )
            }
            request.method == "GET" && path == "/api/connectors/dropbox/callback" -> {
                val code = url.queryParameter("code")
                val state = url.queryParameter("state")
                val responseMode = url.queryParameter("responseMode")
                dropboxCallbackRequests +=
                    mapOf("code" to code, "state" to state, "responseMode" to responseMode)
                if (
                    responseMode != "json" ||
                        state != CONNECTOR_DROPBOX_STATE ||
                        code.isNullOrBlank()
                )
                    return rejected(400)
                dropboxCallbackErrorMessage?.let { message ->
                    return json(
                        buildJsonObject {
                            put("status", "error")
                            put("message", message)
                        },
                    )
                }
                authorizeDropbox()
                if (loseFirstDropboxCallbackReply && dropboxCallbackRequests.size == 1) {
                    rejected(503)
                } else {
                    json(
                        buildJsonObject {
                            put("status", "success")
                            put("username", "Dropbox User")
                            put(
                                "nativeAppReturn",
                                buildJsonObject {
                                    put("platform", "android")
                                    put("attemptId", latestOauthAttemptId)
                                },
                            )
                        },
                    )
                }
            }
            request.method == "GET" &&
                (path == "/api/connectors/gmail/callback" ||
                    path == "/api/connectors/$CONNECTOR_CALENDAR/callback") -> {
                val slug = parts[2]
                val code = url.queryParameter("code")
                val state = url.queryParameter("state")
                val responseMode = url.queryParameter("responseMode")
                googleNativeCallbackRequests +=
                    slug to mapOf("code" to code, "state" to state, "responseMode" to responseMode)
                if (
                    responseMode != "json" ||
                        state != CONNECTOR_GOOGLE_NATIVE_STATE ||
                        code.isNullOrBlank()
                )
                    return rejected(400)
                googleNativeCallbackErrorMessage?.let { message ->
                    return json(
                        buildJsonObject {
                            put("status", "error")
                            put("message", message)
                        },
                    )
                }
                if (slug == CONNECTOR_CALENDAR) {
                    reauthorizeCalendar()
                } else {
                    authorizeGmail()
                }
                if (loseFirstGoogleNativeCallbackReply && googleNativeCallbackRequests.size == 1) {
                    rejected(503)
                } else {
                    json(
                        buildJsonObject {
                            put("status", "success")
                            put("username", "member@example.com")
                            put(
                                "nativeAppReturn",
                                buildJsonObject {
                                    put("platform", "android")
                                    put("attemptId", CONNECTOR_OAUTH_ATTEMPT)
                                },
                            )
                        },
                    )
                }
            }
            path == "/api/connectors/$CONNECTOR_DEVICE_EXAMPLE/oauth/device/sessions" &&
                request.method == "POST" -> {
                val input = body(request)
                if (
                    input["authMethod"]?.jsonPrimitive?.content != "device-auth" ||
                        requireDeviceEnvironment &&
                            input["options"]
                                ?.jsonObject
                                ?.get("environment")
                                ?.jsonPrimitive
                                ?.contentOrNull
                                .let { value ->
                                    value != "test" &&
                                        !(value == "live" && offerLiveDeviceEnvironment)
                                }
                )
                    return rejected(400)
                deviceStartRequests.incrementAndGet()
                jsonResponse(
                    """{"sessionId":"$CONNECTOR_OAUTH_ATTEMPT","sessionToken":"fixture-only","connectorSlug":"$CONNECTOR_DEVICE_EXAMPLE","status":"pending","userCode":"$CONNECTOR_EXAMPLE_DEVICE_CODE","verificationUri":"$CONNECTOR_AUTHORIZATION_URL","expiresIn":$deviceExpiresIn,"interval":$devicePollInterval}""",
                )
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
                            jsonResponse("""{"status":"pending","interval":$devicePollInterval}""")
                        "complete" -> {
                            accounts[CONNECTOR_DEVICE_ACCOUNT] =
                                FixtureAccount(
                                    CONNECTOR_DEVICE_EXAMPLE,
                                    "Device account",
                                    "device@example.com",
                                    authMethod = "device-auth",
                                )
                            jsonResponse(
                                """{"status":"complete","connectionId":"$CONNECTOR_DEVICE_ACCOUNT"}""",
                            )
                        }
                        else -> jsonResponse("""{"status":"$status"}""")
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
                jsonResponse(
                    """{"sessionId":"$CONNECTOR_OAUTH_ATTEMPT","sessionToken":"fixture-only","connectorSlug":"$CONNECTOR_EXTERNAL_EXAMPLE","status":"pending","authorizationUrl":"$CONNECTOR_AUTHORIZATION_URL","expiresIn":600}""",
                )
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
                    jsonResponse(
                        """{"status":"complete","connectionId":"$CONNECTOR_EXTERNAL_ACCOUNT"}""",
                    )
            }
            path == MANUAL_GRANT_PATH && request.method == "POST" -> {
                val requestBody = body(request)
                if (
                    requestBody["authMethod"]?.jsonPrimitive?.content != "manual" ||
                        requestBody["values"]
                            ?.jsonObject
                            ?.get("workspace")
                            ?.jsonPrimitive
                            ?.contentOrNull
                            .isNullOrBlank()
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
                if (loseManualReply) rejected(503) else jsonResponse("""{"connectionId":"$id"}""")
            }
            parts.getOrNull(1) == "connector-accounts" && parts.size >= 3 -> {
                val id = parts[2]
                val account = accounts[id] ?: return rejected(404)
                when (request.method) {
                    "GET" -> {
                        val matchesTarget =
                            when (queryKind) {
                                "custom" ->
                                    account.customConnectorId?.equals(
                                        queryCustomId,
                                        ignoreCase = true,
                                    ) == true
                                else ->
                                    account.customConnectorId == null && querySlug == account.slug
                            }
                        if (!matchesTarget) return rejected(404)
                        if (parts.last() == "deletion-impact") {
                            jsonResponse(
                                """{"connectionId":"$id","explicitSelectionCount":2,"hasSibling":true}""",
                            )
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
                        val name = requestBody["displayName"]?.jsonPrimitive?.contentOrNull
                        if (deferRenameCommit) {
                            pendingRename = id to name
                            return rejected(503)
                        }
                        account.name = name
                        if (loseRenameReply) rejected(503) else json(account.row(id))
                    }
                    "DELETE" -> {
                        if (body(request)["target"] != account.targetJson()) return rejected(400)
                        disconnectRequests.incrementAndGet()
                        accounts.remove(id)
                        if (loseDisconnectReply) return rejected(503)
                        jsonResponse(
                            """{"deletedConnectionId":"$id","resolvedSelectionCount":2,"promotedDefaultConnectionId":null}""",
                        )
                    }
                    else -> rejected(405)
                }
            }
            else -> rejected(404)
        }
    }

    override fun close() {
        firewallCatalogGate?.countDown()
        firewallWriteGate?.countDown()
        discoveryGate?.countDown()
        customConnectorsReplyGate?.countDown()
        detailReplyGate?.countDown()
        overviewReplyGate?.countDown()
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
        https.use { transport.close() }
    }

    private data class CatalogEntry(
        val slug: String,
        val name: String,
        val description: String,
        val category: String,
        val rank: Int?,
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

        fun row(id: String) = buildJsonObject {
            val effectiveReason =
                reconnectReason ?: if (expired) "authorization_expired_or_revoked" else null
            put("id", id)
            put("target", targetJson())
            put("authMethod", authMethod)
            put("displayName", name)
            put("isDefault", isDefault)
            put("externalId", Json.parseToJsonElement("null"))
            put("externalUsername", username)
            put("externalEmail", email)
            put("scopeMismatch", scopeMismatch)
            put("oauthScopes", Json.parseToJsonElement("null"))
            put("reconnectReason", effectiveReason)
            put(
                "connectionStatus",
                if (effectiveReason != null) "reconnect-required" else "connected",
            )
            put("tokenExpiresAt", Json.parseToJsonElement("null"))
            put("createdAt", "2026-11-01T00:00:00.000Z")
            put("updatedAt", "2026-11-01T00:00:00.000Z")
            put("missingRequiredFields", JsonArray(missingRequiredFields.map(::JsonPrimitive)))
            put("configuredFieldKeys", JsonArray(configuredFieldKeys.map(::JsonPrimitive)))
        }
    }

    companion object {
        private fun body(request: RecordedRequest) =
            Json.parseToJsonElement(request.body.readUtf8()).jsonObject

        private fun rejected(code: Int) =
            rejectedWithError(code, "TEST_REJECTED", "Fixture request rejected")

        private fun rejectedWithError(code: Int, errorCode: String, message: String) =
            MockResponse()
                .setResponseCode(code)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    buildJsonObject {
                        put(
                            "error",
                            buildJsonObject {
                                put("code", errorCode)
                                put("message", message)
                            },
                        )
                    }
                        .toString(),
                )

        private fun parseFixtureFields(body: JsonObject): List<FixtureCustomField> =
            body["fields"]?.jsonArray.orEmpty().map { element ->
                val obj = element.jsonObject
                FixtureCustomField(
                    key = obj.getValue("key").jsonPrimitive.content,
                    label = obj.getValue("label").jsonPrimitive.content,
                    kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: "secret",
                    required =
                        obj["required"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
                            ?: true,
                    description =
                        obj["description"]
                            ?.takeUnless { it is JsonNull }
                            ?.jsonPrimitive
                            ?.contentOrNull,
                )
            }

        private fun parseFixtureHeaders(body: JsonObject): List<FixtureCustomHeaderInjection> =
            body["headerInjections"]?.jsonArray.orEmpty().map { element ->
                val obj = element.jsonObject
                FixtureCustomHeaderInjection(
                    name = obj.getValue("name").jsonPrimitive.content,
                    valueTemplate = obj.getValue("valueTemplate").jsonPrimitive.content,
                )
            }

        private fun parseFixtureQueries(body: JsonObject): List<FixtureCustomQueryInjection> =
            body["queryInjections"]?.jsonArray.orEmpty().map { element ->
                val obj = element.jsonObject
                FixtureCustomQueryInjection(
                    name = obj.getValue("name").jsonPrimitive.content,
                    valueTemplate = obj.getValue("valueTemplate").jsonPrimitive.content,
                )
            }

        private fun parseFixtureOAuthConfig(body: JsonObject): FixtureCustomOAuthConfig? {
            val obj = body["oauthConfig"]?.takeUnless { it is JsonNull }?.jsonObject ?: return null
            return FixtureCustomOAuthConfig(
                providerAdapter =
                    obj["providerAdapter"]?.jsonPrimitive?.contentOrNull ?: "standard",
                clientId = obj.getValue("clientId").jsonPrimitive.content,
                authorizationUrl = obj.getValue("authorizationUrl").jsonPrimitive.content,
                tokenUrl = obj.getValue("tokenUrl").jsonPrimitive.content,
                tokenEndpointAuthMethod =
                    obj["tokenEndpointAuthMethod"]?.jsonPrimitive?.contentOrNull
                        ?: "client_secret_post",
                pkceMethod = obj["pkceMethod"]?.jsonPrimitive?.contentOrNull ?: "S256",
                scopes = obj["scopes"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
                authorizationParams =
                    obj["authorizationParams"]?.jsonObject.orEmpty().mapValues { (_, v) ->
                        v.jsonPrimitive.content
                    },
            )
        }

        private fun json(value: kotlinx.serialization.json.JsonElement) =
            jsonResponse(value.toString())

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
