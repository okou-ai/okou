package ai.okou.android.api

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import java.util.UUID
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*

class ChatComposerApiTest {
    private fun input(thread: String, text: String = "你好 👋\n**verbatim**") =
        Json.decodeFromJsonElement<SendRequestVariant1>(
            Json.parseToJsonElement(
                """{"threadId":"$thread","clientEventId":"${UUID.randomUUID()}","chatThreadSortEventId":"${UUID.randomUUID()}","prompt":${JsonPrimitive(text)},"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(text)}}]},"hasTextContent":true}""",
            ),
        )

    @Test
    fun disconnectedAcceptanceIsObservedWithoutAutomaticPostReplay() =
        runComposerApiTest { fixture ->
            fixture.disconnectSend = true
            val request = input(CHAT_PERSONAL)
            expectFailure<ApiFailure.Network>("Response should disconnect") {
                fixture.service.sendInput(request)
            }
            assertEquals(1, fixture.inputs.size)
            assertEquals(1, fixture.requests.count { it.method == "POST" })
            val actual =
                fixture.service
                    .observeInput(CHAT_PERSONAL, checkNotNull(request.clientEventId))
                    .disposition
            assertEquals(TextDisposition.Queued, actual)
            fixture.disconnectSend = false
            assertEquals(CHAT_PERSONAL, fixture.service.sendInput(request).threadId)
            assertEquals(1, fixture.inputs.size)
            assertEquals(2, fixture.requests.count { it.method == "POST" })
        }
}
