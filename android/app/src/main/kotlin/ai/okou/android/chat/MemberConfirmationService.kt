package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.connectors.ConnectorMemberConfirmationService
import ai.okou.android.connectors.MemberConfirmationAnswer
import ai.okou.android.connectors.MemberConfirmationCallback
import ai.okou.android.connectors.MemberConfirmationForm

/** Adapts chat elicitation payloads and responses to the workspace's connector service. */
class MemberConfirmationService
internal constructor(
    private val readFormAction:
        suspend (String, String) -> MemberConfirmationForm<McpElicitationPayload>,
    private val reverifyAction: suspend () -> Unit,
    private val answerFormAction:
        suspend (String, String, String, ElicitationResponse) -> MemberConfirmationCallback,
) {
    internal constructor(
        service: ConnectorMemberConfirmationService,
    ) : this(
        readFormAction = { threadId, requestId ->
            service.readForm(threadId, requestId) { payload ->
                try {
                    parseMemberConfirmationPayload(payload)
                } catch (_: IllegalArgumentException) {
                    throw ApiFailure.IncompatibleResponse()
                }
            }
        },
        reverifyAction = service::reverify,
        answerFormAction = { threadId, requestId, token, response ->
            val answer =
                when (response) {
                    is ElicitationResponse.Accept ->
                        MemberConfirmationAnswer.Accept(response.content)
                    ElicitationResponse.Decline -> MemberConfirmationAnswer.Decline
                    ElicitationResponse.Cancel -> MemberConfirmationAnswer.Cancel
                }
            service.answerForm(threadId, requestId, token, answer)
        },
    )

    internal suspend fun readForm(
        threadId: String,
        requestId: String,
    ): MemberConfirmationForm<McpElicitationPayload> = readFormAction(threadId, requestId)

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
