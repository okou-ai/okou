package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.connectors.ConnectorMemberConfirmationService
import ai.okou.android.connectors.MemberConfirmationAnswer
import ai.okou.android.connectors.MemberConfirmationCallback
import ai.okou.android.connectors.MemberConfirmationForm
import ai.okou.android.connectors.MemberConfirmationSource
import ai.okou.android.connectors.MemberToolGrant

/** Adapts chat elicitation payloads and responses to the workspace's connector service. */
class MemberConfirmationService
internal constructor(
    private val readFormAction:
        suspend (String, String) -> MemberConfirmationForm<McpElicitationPayload>,
    private val reverifyAction: suspend () -> Unit,
    private val answerFormAction:
        suspend (
            String,
            String,
            String,
            ElicitationResponse,
            MemberToolGrant?,
        ) -> MemberConfirmationCallback,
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
        answerFormAction = { threadId, requestId, token, response, grant ->
            val answer =
                when (response) {
                    is ElicitationResponse.Accept ->
                        MemberConfirmationAnswer.Accept(response.content)
                    ElicitationResponse.Decline -> MemberConfirmationAnswer.Decline
                    ElicitationResponse.Cancel -> MemberConfirmationAnswer.Cancel
                }
            service.answerForm(threadId, requestId, token, answer, grant)
        },
    )

    internal val elicitationClient: ElicitationConfirmationClient =
        object : ElicitationConfirmationClient {
            override suspend fun readForm(
                threadId: String,
                requestId: String,
            ): ElicitationConfirmationForm<McpElicitationPayload> =
                this@MemberConfirmationService.readForm(threadId, requestId)

            override suspend fun reverify() {
                this@MemberConfirmationService.reverify()
            }

            override suspend fun answerForm(
                threadId: String,
                requestId: String,
                token: String,
                response: ElicitationResponse,
                grant: ElicitationToolGrant?,
            ): ElicitationConfirmationCallback =
                this@MemberConfirmationService.answerForm(
                    threadId,
                    requestId,
                    token,
                    response,
                    grant,
                )
        }

    internal suspend fun readForm(
        threadId: String,
        requestId: String,
    ): ElicitationConfirmationForm<McpElicitationPayload> =
        readFormAction(threadId, requestId).toElicitationForm()

    internal suspend fun reverify() {
        reverifyAction()
    }

    internal suspend fun answerForm(
        threadId: String,
        requestId: String,
        token: String,
        response: ElicitationResponse,
        grant: ElicitationToolGrant?,
    ): ElicitationConfirmationCallback =
        answerFormAction(threadId, requestId, token, response, grant?.toMemberToolGrant())
            .toElicitationCallback()
}

internal fun ElicitationToolGrant.toMemberToolGrant(): MemberToolGrant =
    MemberToolGrant(slug = slug, toolName = toolName)

private fun MemberConfirmationSource.toElicitationSource(): ElicitationConfirmationSource =
    when (this) {
        MemberConfirmationSource.Okou -> ElicitationConfirmationSource.Okou
        MemberConfirmationSource.Provider -> ElicitationConfirmationSource.Provider
    }

private fun MemberConfirmationCallback.toElicitationCallback(): ElicitationConfirmationCallback =
    ElicitationConfirmationCallback(message = message, refused = refused)

private fun MemberConfirmationForm<McpElicitationPayload>.toElicitationForm():
    ElicitationConfirmationForm<McpElicitationPayload> =
    when (this) {
        is MemberConfirmationForm.Pending ->
            ElicitationConfirmationForm.Pending(payload, token, source.toElicitationSource())
        is MemberConfirmationForm.Answered ->
            ElicitationConfirmationForm.Answered(payload, callback.toElicitationCallback())
    }
