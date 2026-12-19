package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.McpToolAnswerRequest
import ai.okou.android.api.generated.McpToolAnswerRequestAnswer
import ai.okou.android.api.generated.McpToolAnswerRequestAnswerVariant1
import ai.okou.android.api.generated.McpToolAnswerRequestAnswerVariant1Action
import ai.okou.android.api.generated.McpToolAnswerRequestAnswerVariant2
import ai.okou.android.api.generated.McpToolAnswerRequestAnswerVariant2Action
import ai.okou.android.api.generated.McpToolCallback
import ai.okou.android.api.generated.McpToolConfirmation
import ai.okou.android.api.generated.McpToolConfirmationVariant1
import ai.okou.android.api.generated.McpToolConfirmationVariant1Source
import ai.okou.android.api.generated.McpToolConfirmationVariant2

internal enum class MemberConfirmationSource {
    Okou,
    Provider,
}

internal data class MemberConfirmationCallback(val message: String, val refused: Boolean) {
    override fun toString() = "MemberConfirmationCallback(refused=$refused)"
}

internal sealed interface MemberConfirmationForm {
    val payload: McpElicitationPayload

    data class Pending(
        override val payload: McpElicitationPayload,
        val token: String,
        val source: MemberConfirmationSource,
    ) : MemberConfirmationForm {
        override fun toString() = "MemberConfirmationForm.Pending(source=$source)"
    }

    data class Answered(
        override val payload: McpElicitationPayload,
        val callback: MemberConfirmationCallback,
    ) : MemberConfirmationForm {
        override fun toString() = "MemberConfirmationForm.Answered"
    }
}

/** Session-authenticated transport for MCP member confirmations; writes are never retried. */
class MemberConfirmationService
internal constructor(
    private val readFormAction: suspend (String, String) -> MemberConfirmationForm,
    private val reverifyAction: suspend () -> Unit,
    private val answerFormAction:
        suspend (String, String, String, ElicitationResponse) -> MemberConfirmationCallback,
) {
    internal constructor(
        api: ApiClient,
    ) : this(
        readFormAction = { threadId, requestId ->
            decodeMemberConfirmationForm(api.read { mcpToolForm(it, requestId, threadId) })
        },
        reverifyAction = api::reverify,
        answerFormAction = { threadId, requestId, token, response ->
            val body =
                McpToolAnswerRequest(
                    requestId = requestId,
                    threadId = threadId,
                    token = token,
                    answer = response.toWireAnswer(),
                )
            decodeMemberConfirmationCallback(api.write { answerMcpToolForm(it, body) })
        },
    )

    internal suspend fun readForm(threadId: String, requestId: String): MemberConfirmationForm =
        readFormAction(threadId, requestId)

    internal suspend fun reverify() {
        reverifyAction()
    }

    internal suspend fun answerForm(
        threadId: String,
        requestId: String,
        token: String,
        response: ElicitationResponse,
    ): MemberConfirmationCallback = answerFormAction(threadId, requestId, token, response)
}

private fun decodeMemberConfirmationForm(
    confirmation: McpToolConfirmation,
): MemberConfirmationForm {
    val payload =
        try {
            when (confirmation) {
                is McpToolConfirmationVariant1 ->
                    parseMemberConfirmationPayload(confirmation.payload)
                is McpToolConfirmationVariant2 ->
                    parseMemberConfirmationPayload(confirmation.payload)
            }
        } catch (error: IllegalArgumentException) {
            throw ApiFailure.IncompatibleResponse(error)
        }
    return when (confirmation) {
        is McpToolConfirmationVariant1 -> {
            if (confirmation.token.isBlank()) throw ApiFailure.IncompatibleResponse()
            val source =
                when (confirmation.source) {
                    McpToolConfirmationVariant1Source.OKOU -> MemberConfirmationSource.Okou
                    McpToolConfirmationVariant1Source.PROVIDER -> MemberConfirmationSource.Provider
                }
            MemberConfirmationForm.Pending(payload, confirmation.token, source)
        }
        is McpToolConfirmationVariant2 ->
            MemberConfirmationForm.Answered(
                payload,
                decodeMemberConfirmationCallback(confirmation.callback),
            )
    }
}

private fun decodeMemberConfirmationCallback(
    callback: McpToolCallback,
): MemberConfirmationCallback {
    if (callback.message.isBlank()) throw ApiFailure.IncompatibleResponse()
    return MemberConfirmationCallback(callback.message, callback.refused)
}

private fun ElicitationResponse.toWireAnswer(): McpToolAnswerRequestAnswer =
    when (this) {
        is ElicitationResponse.Accept ->
            McpToolAnswerRequestAnswerVariant1(
                action = McpToolAnswerRequestAnswerVariant1Action.ACCEPT,
                content = content,
            )
        ElicitationResponse.Decline ->
            McpToolAnswerRequestAnswerVariant2(
                action = McpToolAnswerRequestAnswerVariant2Action.DECLINE,
            )
        ElicitationResponse.Cancel ->
            McpToolAnswerRequestAnswerVariant2(
                action = McpToolAnswerRequestAnswerVariant2Action.CANCEL,
            )
    }
