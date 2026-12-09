package ai.okou.android

import ai.okou.android.api.generated.ChatThreadUsageRequest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

internal const val USAGE_REPLY = "The release checklist is ready for review."

internal class ConversationUsageApiFixture(fixture: ChatListApiFixture) {
    val reads = CopyOnWriteArrayList<ChatThreadUsageRequest>()
    @Volatile var beforeUsage: () -> Unit = {}

    init {
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    "51385000-0000-4000-8000-000000000011",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Review the release checklist"}]}}""",
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000012",
                    2,
                    payload = """{"content":${JsonPrimitive(USAGE_REPLY)}}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 3, type = "run.completed", payload = "null"),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000013",
                    4,
                    type = "usage.recorded",
                    payload =
                        """{"usage":{"version":1,"totalCredits":9,"settledAt":"$CHAT_DATE","breakdown":[]}}""",
                ),
            ),
        )
        fixture.commandResponse = { request ->
            if (
                request.method == "POST" &&
                    request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/usage"
            ) {
                reads += Json.decodeFromString<ChatThreadUsageRequest>(request.body.readUtf8())
                beforeUsage()
                jsonResponse(
                    """
                    {"runs":[{"runId":"$HISTORY_RUN","usage":{
                    "version":1,"totalCredits":148,"settledAt":"$CHAT_DATE","breakdown":[
                    {"kind":"model/vendor/retired/tokens.input","credits":90,"providers":[
                    {"provider":"vendor/retired","displayName":"Recorded model name","credits":90}]},
                    {"kind":"web-search","credits":16,"providers":[{"provider":"provider-a","credits":16}]},
                    {"kind":"finance","credits":20,"providers":[{"provider":"provider-b","credits":20}]},
                    {"kind":"image/google/nano-banana-2-lite/output_image","credits":22,
                    "providers":[{"provider":"ledger","credits":22}]}
                    ]}}]}
                    """
                        .trimIndent(),
                )
            } else null
        }
    }
}
