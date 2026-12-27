package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.InputStatusVariant1
import ai.okou.android.api.generated.InputStatusVariant2
import ai.okou.android.api.generated.InputStatusVariant2Status
import ai.okou.android.api.generated.InputStatusVariant3
import ai.okou.android.api.generated.InputStatusVariant3Status
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.uploadChatAttachment
import java.io.File
import kotlinx.serialization.json.JsonObject

class CanonicalChatComposerService(
    private val api: ApiClient,
    private val transfers: SignedTransferClient,
    allowLoopbackCleartext: Boolean,
    private val onUploaded: suspend (ChatAttachmentReference, File) -> Unit,
) : ChatComposerService, ChatAttachmentService {
    override val attachmentService: ChatAttachmentService
        get() = this

    override val templateService =
        ComposerTemplateService(
            builtins = { api.read { builtinTemplates(it) } },
            workspace = { api.read { userTemplates(it) } },
        )

    override val voiceService: VoiceService =
        CanonicalVoiceService(api, transfers, allowLoopbackCleartext = allowLoopbackCleartext)

    override suspend fun newChatReady(): Boolean = api.onboardingStatus().hasOrg

    override suspend fun createThread(request: CreateThreadRequest) = api.createThread(request)

    override suspend fun composerDraft(target: ServerDraftTarget) = api.composerDraft(target)

    override suspend fun projectSkills(projectId: String) = api.read {
        projectSkills(it, projectId)
    }

    override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
        saveComposerDocument(target, plainDraftDocument(text))

    override suspend fun commitDraft(target: ServerDraftTarget, document: JsonObject) =
        api.commitDraft(target, document)

    override suspend fun saveComposerDocument(target: ServerDraftTarget, document: JsonObject) =
        api.saveComposerDocument(target, document)

    override suspend fun saveAttachmentDraft(
        target: ServerDraftTarget,
        text: String,
        attachments: List<ChatAttachmentReference>,
    ) = saveComposerDocument(target, plainDraftDocument(text, attachments))

    override suspend fun uploadChatAttachment(
        file: File,
        attachment: DraftChatAttachment,
        progress: (Int) -> Unit,
    ): ChatAttachmentReference {
        val uploaded =
            uploadChatAttachment(
                api,
                transfers,
                file,
                attachment.filename,
                attachment.contentType,
                checkNotNull(attachment.size),
                requirePrivateArtifact = attachment.voice,
                progress = progress,
            )
        onUploaded(uploaded, file)
        return uploaded
    }

    override suspend fun sendInput(request: SendRequestVariant1) = api.sendInput(request)

    override suspend fun sendFirstInput(request: SendRequestVariant4) = api.sendInput(request)

    override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
        val observed = api.inputStatus(threadId, eventId)
        val result =
            when (observed) {
                is InputStatusVariant1 ->
                    InputObservation(observed.threadId, observed.eventId, TextDisposition.Consumed)
                is InputStatusVariant2 ->
                    InputObservation(
                        observed.threadId,
                        observed.eventId,
                        when (observed.status) {
                            InputStatusVariant2Status.COMPLETED -> TextDisposition.Completed
                            InputStatusVariant2Status.FAILED -> TextDisposition.Failed
                            InputStatusVariant2Status.CANCELLED -> TextDisposition.Cancelled
                        },
                    )
                is InputStatusVariant3 ->
                    InputObservation(
                        observed.threadId,
                        observed.eventId,
                        when (observed.status) {
                            InputStatusVariant3Status.QUEUED -> TextDisposition.Queued
                            InputStatusVariant3Status.REJECTED -> TextDisposition.Rejected
                            InputStatusVariant3Status.REVOKED -> TextDisposition.Revoked
                            InputStatusVariant3Status.UNAVAILABLE -> null
                        },
                    )
            }
        if (result.threadId != threadId || result.eventId != eventId)
            throw ApiFailure.IncompatibleResponse()
        return result
    }
}
