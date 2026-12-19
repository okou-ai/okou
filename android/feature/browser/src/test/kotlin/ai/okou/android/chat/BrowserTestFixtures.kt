package ai.okou.android.chat

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.jsonResponse
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal const val BROWSER_TEST_THREAD = "44444444-4444-4444-8444-444444444444"

internal val browserInputRequest =
    BrowserUserActionRequest(
        "vm0_browser_user_action_${"B".repeat(43)}",
        BROWSER_TEST_THREAD,
        "Continue browser task",
    )

internal fun httpStatusResponse(code: Int, retryAfter: String? = null): MockResponse =
    MockResponse().setResponseCode(code).apply {
        if (retryAfter != null) setHeader("Retry-After", retryAfter)
    }

internal fun browserSessionWire(
    threadId: String = BROWSER_TEST_THREAD,
    name: String = "Research browser",
    active: Boolean = true,
    screenshotUrl: String? = null,
): String {
    val window =
        if (active)
            """, "window":{"instanceId":"77777777-7777-4777-8777-777777777777","primaryWindowId":0}"""
        else ""
    return """{"browser":{"threadId":"$threadId","name":${JsonPrimitive(name)},"status":"${if (active) "active" else "suspended"}","viewerUrl":"https://app.okou.ai/browsers/$threadId","liveUrl":null,"screenshotUrl":${screenshotUrl?.let(::JsonPrimitive) ?: JsonNull},"timeoutMinutes":10,"idleExpiresAt":null,"suspendedAt":null,"suspensionReason":null,"createdAt":"2026-12-09T00:00:00Z","updatedAt":"2026-12-09T00:00:00Z"$window}}"""
}

internal fun browserInputResponse(
    state: BrowserUserActionState = BrowserUserActionState.PENDING,
    fields: List<BrowserUserActionField> =
        listOf(browserInputField("name", label = "Display name")),
) =
    BrowserUserAction(
        requestToken = browserInputRequest.token,
        state = state,
        completedAt = null,
        threadId = BROWSER_TEST_THREAD,
        callbackIds =
            BrowserUserActionCallbackIds(
                BrowserUserActionCallbackId(
                    "11111111-1111-4111-8111-111111111111",
                    "22222222-2222-4222-8222-222222222222",
                ),
                BrowserUserActionCallbackId(
                    "33333333-3333-4333-8333-333333333333",
                    "44444444-4444-4444-8444-444444444444",
                ),
            ),
        kind = BrowserUserActionKind.INPUT,
        title = "Complete your profile",
        reason = "Enter the requested details to continue.",
        siteOrigin = "https://example.test",
        fields = fields,
    )

internal fun browserInputField(
    key: String,
    kind: BrowserUserActionFieldKind = BrowserUserActionFieldKind.TEXT,
    type: BrowserUserActionInputType = BrowserUserActionInputType.TEXT,
    required: Boolean = true,
    label: String = key,
    control: (BrowserUserActionControl) -> BrowserUserActionControl = { it },
) =
    BrowserUserActionField(
        key,
        label,
        fieldKind = kind,
        required = required,
        control =
            control(
                BrowserUserActionControl(
                    tagName =
                        when (type) {
                            BrowserUserActionInputType.SELECT_ONE,
                            BrowserUserActionInputType.SELECT_MULTIPLE ->
                                BrowserUserActionTagName.SELECT
                            BrowserUserActionInputType.TEXTAREA -> BrowserUserActionTagName.TEXTAREA
                            else -> BrowserUserActionTagName.INPUT
                        },
                    inputType = type,
                ),
            ),
    )

internal data class RecordedContinuationSend(
    val threadId: String,
    val actionId: String,
    val prompt: String,
    val sortEventId: String,
)

internal class FakeBrowserContinuation(
    initialReceipts: Map<Pair<String, String>, FollowupDelivery> = emptyMap(),
    var onSend: (suspend (RecordedContinuationSend) -> FollowupDelivery)? = null,
) : ConversationActionContinuation {
    val sends = CopyOnWriteArrayList<RecordedContinuationSend>()
    private val receipts =
        MutableStateFlow(
            initialReceipts.entries.associate { (key, delivery) ->
                (key.first.lowercase(Locale.ROOT) to key.second.lowercase(Locale.ROOT)) to delivery
            },
        )

    fun setReceipt(threadId: String, actionId: String, delivery: FollowupDelivery) {
        receipts.update {
            it + ((threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)) to delivery)
        }
    }

    fun clearReceipts() {
        receipts.value = emptyMap()
    }

    override fun recorded(threadId: String, actionId: String): FollowupDelivery? =
        receipts.value[threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)]

    override fun observeRecorded(threadId: String, actionId: String): Flow<FollowupDelivery?> =
        receipts
            .map { it[threadId.lowercase(Locale.ROOT) to actionId.lowercase(Locale.ROOT)] }
            .distinctUntilChanged()

    override suspend fun send(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String,
    ): FollowupDelivery {
        recorded(threadId, actionId)?.let {
            return it
        }
        val call = RecordedContinuationSend(threadId, actionId, prompt, sortEventId)
        sends += call
        return onSend?.invoke(call) ?: (recorded(threadId, actionId) ?: FollowupDelivery.Sent)
    }
}

internal class BrowserHttpFixture(
    val handler: (RecordedRequest) -> MockResponse? = { null },
) : Closeable {
    val server = MockWebServer()
    @Volatile var commandResponse: (RecordedRequest) -> MockResponse? = handler
    val transport: ApiTransport
    val authorizations: BrowserAuthorizationService
    val sessions: BrowserSessionService

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    commandResponse(request) ?: MockResponse().setResponseCode(404)
            }
        server.start()
        transport =
            ApiTransport(
                server.url("/"),
                WorkspaceTokenProvider { "token" },
                version = "0.1.0",
                allowLoopbackCleartext = true,
            )
        authorizations = CanonicalBrowserAuthorizationService(transport)
        sessions = CanonicalBrowserSessionService(transport)
    }

    override fun close() {
        transport.close()
        server.close()
    }
}

internal class BrowserUserActionTestFixture(
    val continuation: FakeBrowserContinuation = FakeBrowserContinuation(),
    resolver: () -> android.content.ContentResolver = {
        ApplicationProvider.getApplicationContext<Context>().contentResolver
    },
    allowLoopbackCleartext: Boolean = true,
) : Closeable {
    val server = MockWebServer()
    val transport: ApiTransport
    val transfers = SignedTransferClient(allowLoopbackCleartext = allowLoopbackCleartext)
    val service: BrowserUserActionService

    val requests = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile var response = browserInputResponse()
    @Volatile var beforeRead: () -> Unit = {}
    @Volatile var readFailure: MockResponse? = null
    @Volatile var preflight: () -> MockResponse = { jsonResponse(response.toWireJson()) }
    @Volatile var prepareUrl: String? = null
    @Volatile var apply: () -> MockResponse = { settled(BrowserUserActionState.SUCCEEDED) }
    @Volatile var cancel: () -> MockResponse = { settled(BrowserUserActionState.CANCELLED) }

    fun jsonState(state: BrowserUserActionState? = null): MockResponse {
        if (state != null) response = response.copy(state = state)
        return jsonResponse(response.toWireJson())
    }

    private fun settled(state: BrowserUserActionState): MockResponse {
        response = response.copy(state = state)
        return jsonResponse(response.toWireJson())
    }

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    val base = "/api/browser/user-actions/${browserInputRequest.token}"
                    if (!path.startsWith(base)) return MockResponse().setResponseCode(404)
                    requests += request
                    return when (path.removePrefix(base)) {
                        "" -> {
                            beforeRead()
                            readFailure ?: jsonResponse(response.toWireJson())
                        }
                        "/preflight" -> preflight()
                        "/apply" -> apply()
                        "/cancel" -> cancel()
                        "/files/prepare" ->
                            jsonResponse(
                                buildJsonObject { put("uploadUrl", checkNotNull(prepareUrl)) }
                                    .toString(),
                            )
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        server.start()
        transport =
            ApiTransport(
                server.url("/"),
                WorkspaceTokenProvider { "token" },
                version = "0.1.0",
                allowLoopbackCleartext = true,
            )
        service =
            CanonicalBrowserUserActionService(
                transport,
                transfers,
                BrowserInputFileSource(resolver),
                allowLoopbackCleartext = allowLoopbackCleartext,
            )
    }

    override fun close() {
        transport.close()
        transfers.close()
        server.close()
    }
}

internal fun BrowserUserAction.toWireJson(): String = buildJsonObject {
    put("requestToken", requestToken)
    put("state", state.name.lowercase())
    put("completedAt", completedAt?.let(::JsonPrimitive) ?: JsonNull)
    put("threadId", threadId)
    putJsonObject("callbackIds") {
        putJsonObject("success") {
            put("clientEventId", callbackIds.success.clientEventId)
            put("chatThreadSortEventId", callbackIds.success.chatThreadSortEventId)
        }
        putJsonObject("cancellation") {
            put("clientEventId", callbackIds.cancellation.clientEventId)
            put("chatThreadSortEventId", callbackIds.cancellation.chatThreadSortEventId)
        }
    }
    callbackDelivered?.let { put("callbackDelivered", it) }
    put("kind", kind.name.lowercase())
    title?.let { put("title", it) }
    reason?.let { put("reason", it) }
    put("siteOrigin", siteOrigin)
    putJsonArray("fields") {
        for (field in fields) {
            addJsonObject {
                put("key", field.key)
                put("label", field.label)
                field.description?.let { put("description", it) }
                put("fieldKind", field.fieldKind.name.lowercase())
                put("required", field.required)
                putJsonObject("control") {
                    put("tagName", field.control.tagName.name)
                    put(
                        "inputType",
                        field.control.inputType.name.lowercase().replace('_', '-'),
                    )
                    field.control.siteRequired?.let { put("siteRequired", it) }
                    field.control.accept?.let { put("accept", it) }
                    field.control.fileSetFingerprint?.let { put("fileSetFingerprint", it) }
                    field.control.files?.let { files ->
                        putJsonArray("files") {
                            for (file in files) {
                                addJsonObject {
                                    put("name", file.name)
                                    put("type", file.type)
                                    put("size", file.size)
                                }
                            }
                        }
                    }
                    field.control.checked?.let { put("checked", it) }
                    field.control.radioGroupFingerprint?.let {
                        put("radioGroupFingerprint", it)
                    }
                    field.control.radioOptions?.let { options ->
                        putJsonArray("radioOptions") {
                            for (option in options) {
                                addJsonObject {
                                    put("index", option.index)
                                    put("label", option.label)
                                    put("disabled", option.disabled)
                                    put("selected", option.selected)
                                }
                            }
                        }
                    }
                    field.control.multiple?.let { put("multiple", it) }
                    field.control.optionSetFingerprint?.let {
                        put("optionSetFingerprint", it)
                    }
                    field.control.options?.let { options ->
                        putJsonArray("options") {
                            for (option in options) {
                                addJsonObject {
                                    put("index", option.index)
                                    put("label", option.label)
                                    put("disabled", option.disabled)
                                    put("selected", option.selected)
                                    put("empty", option.empty)
                                }
                            }
                        }
                    }
                    field.control.minLength?.let { put("minLength", it) }
                    field.control.maxLength?.let { put("maxLength", it) }
                    field.control.pattern?.let { put("pattern", it) }
                    field.control.rangeValue?.let { put("rangeValue", it) }
                    field.control.colorValue?.let { put("colorValue", it) }
                    field.control.colorMode?.let {
                        put("colorMode", it.name.lowercase().replace('_', '-'))
                    }
                    field.control.min?.let { put("min", it) }
                    field.control.max?.let { put("max", it) }
                    field.control.step?.let { put("step", it) }
                }
            }
        }
    }
}
    .toString()

internal fun SemanticsNodeInteraction.assertTextColor(expected: Color) {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    val layout = layouts.single().layoutInput
    assertEquals(layout.text.text, expected, layout.style.color)
}

internal fun ComposeTestRule.assertStatusColor(text: String, expected: Color) {
    onNodeWithText(text, useUnmergedTree = true).assertTextColor(expected)
}

internal fun ComposeTestRule.waitForCardText(value: String) {
    waitUntilAtLeastOneExists(hasText(value), 10_000)
}

internal fun ComposeTestRule.tapCardAction(value: String, fromDialog: Boolean = false) {
    val button =
        hasText(value) and
            hasClickAction() and
            if (fromDialog) hasAnyAncestor(isDialog()) else !hasAnyAncestor(isDialog())
    waitUntilAtLeastOneExists(button, 10_000)
    onNode(button).performClick()
}

internal fun AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>
    .reenterForeground() {
    val scenario = activityRule.scenario
    scenario.moveToState(Lifecycle.State.STARTED)
    scenario.moveToState(Lifecycle.State.RESUMED)
}

internal inline fun withTouchModeDisabled(block: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.setInTouchMode(false)
    try {
        block()
    } finally {
        instrumentation.resetInTouchMode()
    }
}

internal inline fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withKeyboardInput(
    recreate: Boolean = true,
    block: () -> Unit,
) = withTouchModeDisabled {
    if (recreate) activityRule.scenario.recreate()
    block()
}

internal inline fun ComposeTestRule.runWithManualClock(block: () -> Unit) {
    mainClock.autoAdvance = false
    try {
        block()
    } finally {
        mainClock.autoAdvance = true
    }
}

internal inline fun releaseLatches(vararg latches: CountDownLatch, block: () -> Unit) {
    try {
        block()
    } finally {
        latches.forEach(CountDownLatch::countDown)
    }
}

internal fun testImageContext(): Context {
    val base = ApplicationProvider.getApplicationContext<Context>()
    val cacheDir = File(base.cacheDir, "browser-images-${UUID.randomUUID()}").apply { mkdirs() }
    return object : ContextWrapper(base) {
        override fun getCacheDir(): File = cacheDir
    }
}
