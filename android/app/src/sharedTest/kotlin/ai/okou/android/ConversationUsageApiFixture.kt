package ai.okou.android

import ai.okou.android.api.generated.ChatThreadUsageRequest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json

internal const val USAGE_REPLY = "The release checklist is ready for review."

internal class ConversationUsageApiFixture(
    fixture: ChatListApiFixture,
    private val emptyRuns: Boolean = false,
) {
    val reads = CopyOnWriteArrayList<ChatThreadUsageRequest>()
    @Volatile var beforeUsage: () -> Unit = {}

    init {
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEventWire(
                    "51385000-0000-4000-8000-000000000011",
                    1,
                    "Review the release checklist",
                ),
                replyEventWire("51385000-0000-4000-8000-000000000012", 2, USAGE_REPLY),
                historyEventWire(HISTORY_LAST_EVENT, 3, type = "run.completed", payload = "null"),
            ),
        )
        fixture.interceptCommand { request ->
            if (
                request.method == "POST" &&
                    request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/usage"
            ) {
                reads += Json.decodeFromString<ChatThreadUsageRequest>(request.body.readUtf8())
                beforeUsage()
                if (emptyRuns) {
                    jsonResponse("""{"runs":[]}""")
                } else {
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
                }
            } else null
        }
    }
}
