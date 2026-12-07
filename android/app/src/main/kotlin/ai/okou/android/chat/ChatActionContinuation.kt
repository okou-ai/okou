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

    suspend fun send(threadId: String, actionId: String, prompt: String) {
        if (isRecorded(threadId, actionId)) return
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
        try {
            val accepted =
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
            if (accepted.threadId != threadId) throw ApiFailure.IncompatibleResponse()
        } catch (failure: ApiFailure) {
            if (failure is ApiFailure.UpdateRequired || failure is ApiFailure.Unauthenticated) {
                throw failure
            }
            val recorded =
                try {
                    isRecorded(threadId, actionId)
                } catch (statusFailure: ApiFailure) {
                    if (
                        statusFailure is ApiFailure.UpdateRequired ||
                            statusFailure is ApiFailure.Unauthenticated
                    )
                        throw statusFailure
                    false
                }
            if (!recorded) throw failure
        }
    }
}
