package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.api.generated.*
import ai.okou.android.jsonResponse
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
    state: BrowserUserActionResponseState = BrowserUserActionResponseState.PENDING,
    fields: List<BrowserUserActionResponseFieldsItem> =
        listOf(browserInputField("name", label = "Display name")),
) =
    BrowserUserActionResponse(
        requestToken = browserInputRequest.token,
        state = state,
        completedAt = null,
        threadId = CHAT_PERSONAL,
        callbackIds =
            BrowserUserActionResponseCallbackIds(
                BrowserUserActionResponseCallbackIdsSuccess(
                    "11111111-1111-4111-8111-111111111111",
                    "22222222-2222-4222-8222-222222222222",
                ),
                BrowserUserActionResponseCallbackIdsCancellation(
                    "33333333-3333-4333-8333-333333333333",
                    "44444444-4444-4444-8444-444444444444",
                ),
            ),
        kind = BrowserUserActionResponseKind.INPUT,
        title = "Complete your profile",
        reason = "Enter the requested details to continue.",
        siteOrigin = "https://example.test",
        fields = fields,
    )

internal fun browserInputField(
    key: String,
    kind: BrowserUserActionResponseFieldsItemFieldKind =
        BrowserUserActionResponseFieldsItemFieldKind.TEXT,
    type: BrowserUserActionResponseFieldsItemControlInputType =
        BrowserUserActionResponseFieldsItemControlInputType.TEXT,
    required: Boolean = true,
    label: String = key,
    control:
        (BrowserUserActionResponseFieldsItemControl) -> BrowserUserActionResponseFieldsItemControl =
        {
            it
        },
) =
    BrowserUserActionResponseFieldsItem(
        key,
        label,
        fieldKind = kind,
        required = required,
        control =
            control(
                BrowserUserActionResponseFieldsItemControl(
                    tagName =
                        when (type) {
                            BrowserUserActionResponseFieldsItemControlInputType.SELECT_ONE,
                            BrowserUserActionResponseFieldsItemControlInputType.SELECT_MULTIPLE ->
                                BrowserUserActionResponseFieldsItemControlTagName.SELECT
                            BrowserUserActionResponseFieldsItemControlInputType.TEXTAREA ->
                                BrowserUserActionResponseFieldsItemControlTagName.TEXTAREA
                            else -> BrowserUserActionResponseFieldsItemControlTagName.INPUT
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
    @Volatile var preflight: () -> MockResponse = { jsonResponse(Json.encodeToString(response)) }
    @Volatile var prepareUrl: String? = null
    @Volatile var apply: () -> MockResponse = { settled(BrowserUserActionResponseState.SUCCEEDED) }
    @Volatile var cancel: () -> MockResponse = { settled(BrowserUserActionResponseState.CANCELLED) }

    private fun settled(state: BrowserUserActionResponseState): MockResponse {
        response = response.copy(state = state)
        return jsonResponse(Json.encodeToString(response))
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
                    readFailure ?: jsonResponse(Json.encodeToString(response))
                }
                "/preflight" -> preflight()
                "/apply" -> apply()
                "/cancel" -> cancel()
                "/files/prepare" ->
                    jsonResponse(
                        Json.encodeToString(
                            BrowserUserActionFileUploadPrepareResponse(checkNotNull(prepareUrl)),
                        ),
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    override fun close() = composer.close()
}
