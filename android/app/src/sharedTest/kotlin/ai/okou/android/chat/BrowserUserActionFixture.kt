package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.jsonResponse
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest

internal val browserInputRequest =
    BrowserUserActionRequest(
        "vm0_browser_user_action_${"B".repeat(43)}",
        CHAT_PERSONAL,
        "Continue browser task",
    )
internal val browserInputLink =
    "/browser/actions/${browserInputRequest.token}?threadId=$CHAT_PERSONAL&callbackPrompt=Continue+browser+task"

internal fun browserInputResponse(
    state: BrowserUserActionState = BrowserUserActionState.PENDING,
    fields: List<BrowserUserActionField> =
        listOf(browserInputField("name", label = "Display name")),
) =
    BrowserUserAction(
        requestToken = browserInputRequest.token,
        state = state,
        completedAt = null,
        threadId = CHAT_PERSONAL,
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

internal class BrowserUserActionFixture(simulateHistory: Boolean = true) : Closeable {
    val composer = ComposerApiFixture(simulateHistory)
    val service
        get() = checkNotNull(composer.service.browserUserActions)

    val requests = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile var response = browserInputResponse()
    @Volatile var beforeRead: () -> Unit = {}
    @Volatile var readFailure: MockResponse? = null
    @Volatile var preflight: () -> MockResponse = { jsonResponse(response.toWireJson()) }
    @Volatile var prepareUrl: String? = null
    @Volatile var apply: () -> MockResponse = { settled(BrowserUserActionState.SUCCEEDED) }
    @Volatile var cancel: () -> MockResponse = { settled(BrowserUserActionState.CANCELLED) }

    private fun settled(state: BrowserUserActionState): MockResponse {
        response = response.copy(state = state)
        return jsonResponse(response.toWireJson())
    }

    init {
        val previous = composer.chats.commandResponse
        composer.chats.commandResponse = handle@{ request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            val base = "/api/browser/user-actions/${browserInputRequest.token}"
            if (!path.startsWith(base)) return@handle previous(request)
            requests += request
            when (path.removePrefix(base)) {
                "" -> {
                    beforeRead()
                    readFailure ?: jsonResponse(response.toWireJson())
                }
                "/preflight" -> preflight()
                "/apply" -> apply()
                "/cancel" -> cancel()
                "/files/prepare" ->
                    jsonResponse(
                        buildJsonObject { put("uploadUrl", checkNotNull(prepareUrl)) }.toString(),
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    override fun close() = composer.close()
}

private fun BrowserUserAction.toWireJson(): String = buildJsonObject {
    put("requestToken", requestToken)
    put("state", state.name.lowercase(Locale.ROOT))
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
    put("kind", kind.name.lowercase(Locale.ROOT))
    title?.let { put("title", it) }
    reason?.let { put("reason", it) }
    put("siteOrigin", siteOrigin)
    putJsonArray("fields") {
        for (field in fields) {
            addJsonObject {
                put("key", field.key)
                put("label", field.label)
                field.description?.let { put("description", it) }
                put("fieldKind", field.fieldKind.name.lowercase(Locale.ROOT))
                put("required", field.required)
                putJsonObject("control") {
                    put("tagName", field.control.tagName.name)
                    put(
                        "inputType",
                        field.control.inputType.name.lowercase(Locale.ROOT).replace('_', '-'),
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
                        put("colorMode", it.name.lowercase(Locale.ROOT).replace('_', '-'))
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
