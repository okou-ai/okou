package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type

internal class ChatActionContinuation(private val composer: ChatComposerService) {
    suspend fun isRecorded(threadId: String, actionId: String): Boolean {
        val observation = composer.observeInput(threadId, actionId)
        if (observation.threadId != threadId || observation.eventId != actionId) {
            throw ApiFailure.IncompatibleResponse()
        }
        return observation.disposition != null
    }

    /** A confirmed HTTP response or input record settles delivery. */
    suspend fun send(threadId: String, actionId: String, prompt: String): Boolean {
        if (isRecorded(threadId, actionId)) return true
        val message =
            SendRequestVariant1UserMessage(
                CanonicalInteger1,
                listOf(
                    SendRequestVariant1UserMessagePartsItemVariant1(
                        SendRequestVariant1UserMessagePartsItemVariant1Type.TEXT,
                        prompt,
                    ),
                ),
            )
        val accepted =
            try {
                val receipt =
                    composer.sendInput(
                        SendRequestVariant1(
                            threadId = threadId,
                            prompt = prompt,
                            clientEventId = actionId,
                            chatThreadSortEventId = actionId,
                            hasTextContent = true,
                            userMessage = message,
                        ),
                    )
                receipt.threadId == threadId
            } catch (failure: ApiFailure) {
                if (failure is ApiFailure.UpdateRequired || failure is ApiFailure.Unauthenticated) {
                    throw failure
                }
                false
            }
        // The status read can renew a credential rejected by the write.
        return accepted || isRecorded(threadId, actionId)
    }
}
