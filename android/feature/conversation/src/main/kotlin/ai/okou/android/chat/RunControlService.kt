package ai.okou.android.chat

import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequest

interface RunControlService : ConversationHistoryService {
    suspend fun sendControl(request: SendRequest): AcceptedInput
}
