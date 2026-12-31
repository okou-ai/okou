@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.runStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private fun builtInAction(link: String) =
    classifyBuiltInConversationActionUrl(
        PlatformUrlCandidate(link),
        ConversationActionContext(CHAT_PERSONAL),
    )

internal fun optionsFixtureRequest() =
    (builtInAction(optionsFixtureLink()) as ConversationActionBlock.Options).request

internal fun elicitationFixtureRequest(
    fields: String = "",
    required: String = "",
): ElicitationActionRequest {
    val link = elicitationFixtureLink(fields, required)
    return checkNotNull(
        parseElicitationRequest(
            link,
            checkNotNull(PlatformUrlCandidate(link).trustedUrl),
            CHAT_PERSONAL,
        ),
    )
}

internal class RecordingDocumentContinuation : ConversationDocumentContinuation {
    data class Submission(
        val threadId: String,
        val actionId: String,
        val sortEventId: String,
        val prompt: String,
        val userMessage: SendRequestVariant1UserMessage?,
    )

    val history = MutableStateFlow(ConversationUiState())
    val writes = mutableListOf<Submission>()
    val observations = mutableListOf<Pair<String, String>>()
    var observe: suspend () -> FollowupState? = { null }
    var onSend: suspend () -> FollowupDelivery = { FollowupDelivery.Sent }

    override fun recorded(threadId: String, actionId: String) =
        history.value.recordedInput(threadId, actionId)

    override suspend fun observeInput(
        threadId: String,
        eventId: String,
    ): ConversationInputObservation {
        observations += threadId to eventId
        return ConversationInputObservation(threadId, eventId, observe())
    }

    override suspend fun send(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String,
    ): FollowupDelivery {
        writes += Submission(threadId, actionId, sortEventId, prompt, null)
        return onSend()
    }

    override suspend fun sendDocument(
        threadId: String,
        actionId: String,
        prompt: String,
        userMessage: SendRequestVariant1UserMessage,
        sortEventId: String,
    ): FollowupDelivery {
        writes += Submission(threadId, actionId, sortEventId, prompt, userMessage)
        return onSend()
    }
}

internal abstract class ActionModelFixture(
    val scope: TestScope,
    private val expectSessionFailure: Boolean,
) {
    val continuation = RecordingDocumentContinuation()
    val history = continuation.history
    val accepted = mutableListOf<String>()
    val sessionFailures = mutableListOf<ApiFailure>()

    protected fun sessionFailed(failure: ApiFailure) {
        if (!expectSessionFailure) throw failure
        sessionFailures += failure
    }

    fun runCurrent() = scope.runCurrent()

    inline fun runStep(action: () -> Unit) = scope.runStep(action)
}

internal class OptionsModelFixture(scope: TestScope, expectSessionFailure: Boolean) :
    ActionModelFixture(scope, expectSessionFailure) {
    val model = OptionsActionModel(continuation, history, accepted::add, ::sessionFailed, scope)
}

internal class ElicitationModelFixture(scope: TestScope, expectSessionFailure: Boolean) :
    ActionModelFixture(scope, expectSessionFailure) {
    val model = ElicitationActionModel(continuation, history, accepted::add, ::sessionFailed, scope)

    fun activateReady(request: ElicitationActionRequest) = runStep { model.activate(request) }
}

internal fun runOptionsModel(
    expectSessionFailure: Boolean = false,
    block: suspend OptionsModelFixture.() -> Unit,
) = runTest {
    val fixture = OptionsModelFixture(this, expectSessionFailure)
    try {
        fixture.block()
    } finally {
        fixture.model.clear()
    }
}

internal fun runElicitationModel(
    expectSessionFailure: Boolean = false,
    block: suspend ElicitationModelFixture.() -> Unit,
) = runTest {
    val fixture = ElicitationModelFixture(this, expectSessionFailure)
    try {
        fixture.block()
    } finally {
        fixture.model.clear()
    }
}
