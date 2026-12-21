package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.connectors.ConnectorsApi
import ai.okou.android.api.generated.connectors.McpToolAnswerRequest
import ai.okou.android.api.generated.connectors.McpToolAnswerRequestAnswer
import ai.okou.android.api.generated.connectors.McpToolAnswerRequestAnswerVariant1
import ai.okou.android.api.generated.connectors.McpToolAnswerRequestAnswerVariant1Action
import ai.okou.android.api.generated.connectors.McpToolAnswerRequestAnswerVariant2
import ai.okou.android.api.generated.connectors.McpToolAnswerRequestAnswerVariant2Action
import ai.okou.android.api.generated.connectors.McpToolAnswerRequestGrant
import ai.okou.android.api.generated.connectors.McpToolCallback
import ai.okou.android.api.generated.connectors.McpToolConfirmationVariant1
import ai.okou.android.api.generated.connectors.McpToolConfirmationVariant1Source
import ai.okou.android.api.generated.connectors.McpToolConfirmationVariant2
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

data class MemberToolGrant(val slug: String, val toolName: String)

enum class MemberConfirmationSource {
    Okou,
    Provider,
}

data class MemberConfirmationCallback(val message: String, val refused: Boolean) {
    override fun toString() = "MemberConfirmationCallback(refused=$refused)"
}

sealed interface MemberConfirmationForm<Payload> {
    val payload: Payload

    data class Pending<Payload>(
        override val payload: Payload,
        val token: String,
        val source: MemberConfirmationSource,
    ) : MemberConfirmationForm<Payload> {
        override fun toString() = "MemberConfirmationForm.Pending(source=$source)"
    }

    data class Answered<Payload>(
        override val payload: Payload,
        val callback: MemberConfirmationCallback,
    ) : MemberConfirmationForm<Payload> {
        override fun toString() = "MemberConfirmationForm.Answered"
    }
}

sealed interface MemberConfirmationAnswer {
    class Accept(val content: JsonObject) : MemberConfirmationAnswer

    data object Decline : MemberConfirmationAnswer

    data object Cancel : MemberConfirmationAnswer
}

class ConnectorMemberConfirmationService
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<ConnectorsApi>,
    private val reverifyAction: suspend () -> Unit,
) {
    /** Chat owns the elicitation schema inside the tool's JSON payload. */
    suspend fun <Payload> readForm(
        threadId: String,
        requestId: String,
        decodePayload: (Map<String, JsonElement>) -> Payload,
    ): MemberConfirmationForm<Payload> {
        val form = transport.read(service) { mcpToolForm(it, requestId, threadId) }
        return when (form) {
            is McpToolConfirmationVariant1 -> {
                if (
                    form.token.isBlank() ||
                        (form.source == McpToolConfirmationVariant1Source.OKOU) !=
                            ("grant" in form.payload)
                )
                    throw ApiFailure.IncompatibleResponse()
                val source =
                    when (form.source) {
                        McpToolConfirmationVariant1Source.OKOU -> MemberConfirmationSource.Okou
                        McpToolConfirmationVariant1Source.PROVIDER ->
                            MemberConfirmationSource.Provider
                    }
                MemberConfirmationForm.Pending(decodePayload(form.payload), form.token, source)
            }
            is McpToolConfirmationVariant2 ->
                MemberConfirmationForm.Answered(
                    decodePayload(form.payload),
                    form.callback.toCallback(),
                )
        }
    }

    /** The caller must recheck the conversation receipt between reverification and submission. */
    suspend fun reverify() {
        reverifyAction()
    }

    suspend fun answerForm(
        threadId: String,
        requestId: String,
        token: String,
        answer: MemberConfirmationAnswer,
        grant: MemberToolGrant? = null,
    ): MemberConfirmationCallback {
        val body =
            McpToolAnswerRequest(
                requestId = requestId,
                threadId = threadId,
                token = token,
                answer = answer.toWireAnswer(),
                grant = grant?.let { McpToolAnswerRequestGrant(it.slug, it.toolName) },
            )
        return transport.write(service) { answerMcpToolForm(it, body) }.toCallback()
    }
}

private fun McpToolCallback.toCallback(): MemberConfirmationCallback {
    if (message.isBlank()) throw ApiFailure.IncompatibleResponse()
    return MemberConfirmationCallback(message, refused)
}

private fun MemberConfirmationAnswer.toWireAnswer(): McpToolAnswerRequestAnswer =
    when (this) {
        is MemberConfirmationAnswer.Accept ->
            McpToolAnswerRequestAnswerVariant1(
                action = McpToolAnswerRequestAnswerVariant1Action.ACCEPT,
                content = content,
            )
        MemberConfirmationAnswer.Decline ->
            McpToolAnswerRequestAnswerVariant2(
                action = McpToolAnswerRequestAnswerVariant2Action.DECLINE,
            )
        MemberConfirmationAnswer.Cancel ->
            McpToolAnswerRequestAnswerVariant2(
                action = McpToolAnswerRequestAnswerVariant2Action.CANCEL,
            )
    }
