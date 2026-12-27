package ai.okou.android.chat

import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.DraftReceipt
import ai.okou.android.api.generated.ProjectSkills
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import kotlinx.serialization.json.JsonObject

data class InputObservation(
    val threadId: String,
    val eventId: String,
    val disposition: TextDisposition?,
)

interface ChatComposerService {
    val templateService: ComposerTemplateService?
        get() = null

    val voiceService: VoiceService?
        get() = null

    val attachmentService: ChatAttachmentService?
        get() = null

    suspend fun newChatReady(): Boolean

    suspend fun projectSkills(projectId: String): ProjectSkills

    suspend fun composerDraft(
        target: ServerDraftTarget,
        replacementId: String? = null,
    ): ComposerDraft

    suspend fun saveComposerDraft(target: ServerDraftTarget, text: String)

    suspend fun commitDraft(target: ServerDraftTarget, document: JsonObject): DraftReceipt =
        throw UnsupportedOperationException("Realtime composer drafts are unavailable")

    suspend fun saveComposerDocument(target: ServerDraftTarget, document: JsonObject) {
        throw UnsupportedOperationException("Structured composer drafts are unavailable")
    }

    suspend fun createThread(request: CreateThreadRequest): CreatedThread

    suspend fun sendInput(request: SendRequestVariant1): AcceptedInput

    suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput

    suspend fun observeInput(threadId: String, eventId: String): InputObservation
}
