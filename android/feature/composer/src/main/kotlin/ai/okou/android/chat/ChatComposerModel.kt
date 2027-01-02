package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.auth.workspaceStorageKey
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

data class ComposerHistoryEvidence(
    val threadId: String? = null,
    val persistedIds: Set<String> = emptySet(),
    val pendingInputIds: Set<String> = emptySet(),
    val hasConfirmedTranscript: Boolean = false,
    val hasConfirmedCheckpoint: Boolean = false,
) {
    fun hasSettledInput(eventId: String): Boolean =
        hasConfirmedTranscript && eventId in persistedIds && eventId !in pendingInputIds

    fun hasConfirmedEvent(eventId: String): Boolean =
        hasConfirmedCheckpoint && eventId in persistedIds
}

class ComposerHistory(
    val current: () -> ComposerHistoryEvidence,
    val updates: Flow<ComposerHistoryEvidence>,
)

data class ReplyForkOrigin(
    val threadId: String,
    val projectId: String?,
    val runId: String,
    val eventId: String,
)

class ComposerSendActions(
    val showOutgoingActivity: (threadId: String, sortEventId: String) -> Unit,
    val acknowledgeOutgoingActivity: (sortEventId: String?) -> Unit,
    val refreshAfterSendFailure: (sortEventId: String?, rejected: Boolean) -> Unit,
    val invalidateProjectMetadata: () -> Unit,
    val retainChat: (ProvisionalChat) -> Unit,
    val restoreChats: (List<ProvisionalChat>) -> Unit,
    val missingAcceptedChats: Flow<String>,
)

class ChatComposerModel(
    service: ChatComposerService?,
    private val store: ComposerJournalStore,
    private val identity: WorkspaceIdentity,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    accepted: (String) -> Unit,
    recovery: ComposerRecoveryAccess? = null,
    history: ComposerHistory? = null,
    sendActions: ComposerSendActions? = null,
    onMessageAccepted: () -> Unit = {},
    mentionSource: ComposerMentions? = null,
    val workflowCatalog: ComposerWorkflowCatalog? = null,
    onWorkflowsAccepted: (Set<String>) -> Unit = {},
    val workspaceFiles: ComposerWorkspaceFiles? = null,
    val skillWorkspaces: ComposerSkillWorkspaces? = null,
    skillInvalidations: Flow<ChatChanges> = emptyFlow(),
    foreground: StateFlow<Boolean> = MutableStateFlow(true),
) : ViewModel() {
    var mentionSource by mutableStateOf(mentionSource)
        private set

    fun bindCachedMentions(available: Flow<Boolean>, source: ComposerMentions) {
        check(!connection.hasRemoteService)
        viewModelScope.launch {
            available.collect { ready ->
                mentionSource = source.takeIf { ready && it.authorized() }
            }
        }
    }

    val acceptsAttachments = service?.attachmentService != null
    internal val canStageAttachments = service == null || service.attachmentService != null

    val workspaceStorageKey = identity.workspaceStorageKey()
    val attachmentPickerKey =
        scopeHash(
            listOf(workspaceStorageKey, identity.sessionId, identity.authorizationScope),
        )
    private val connection =
        ChatComposerOwner.Connection(
            service,
            viewModelScope,
            authorized,
            onFailure,
            accepted,
            recovery,
            history,
            sendActions,
            foreground = foreground,
            onWorkflowsAccepted = onWorkflowsAccepted,
            onMessageAccepted = onMessageAccepted,
        )
    val voiceService: VoiceService? =
        (service?.voiceService as? CanonicalVoiceService)?.withReadGate(connection::current)
            ?: service?.voiceService
    private val owner = store.attach(identity, connection)

    internal val templates =
        service?.templateService?.let {
            ComposerTemplateCatalog(
                it,
                viewModelScope,
                connection::current,
                onFailure,
            )
        }

    val templatesComplete: Boolean
        get() = templates?.state?.complete == true

    val workspaceTemplatesLoading: Boolean
        get() = templates?.state?.workspace?.loading == true

    private var resumedTarget: ComposerTarget? = null

    fun draftChanged(id: String) = owner.draftChanged(connection, id)

    fun draftChanged(changes: ChatChanges) {
        if (changes.resync || changes.templates) templates?.refreshWorkspace()
        val resyncId =
            if (changes.resync) owner.resyncDraft(connection, replyFork ?: resumedTarget) else null
        for (id in changes.draftTargets) {
            if (id != resyncId) draftChanged(id)
        }
    }

    internal fun isWorkspaceAuthorized(): Boolean = connection.current()

    fun isVoiceAuthorized(): Boolean = connection.current()

    fun sentVoiceSeconds(fileId: String): Int? = owner.sentVoiceSeconds(fileId)

    internal fun currentSkillWorkspace(target: ComposerTarget): SkillProject? {
        if (!connection.canUseRemote()) return null
        return skillWorkspaces?.current(uiState.value.entry(target).mentionDestination(target))
    }

    internal val skillCatalog =
        if (service == null || skillWorkspaces == null) null
        else
            ComposerSkillCatalog(
                viewModelScope,
                service::projectSkills,
                skillInvalidations,
                connection::current,
                connection.onFailure,
            )

    fun reportVoiceFailure(error: Exception): Boolean {
        if (!connection.current() || !error.isWorkspaceSessionFailure()) return false
        connection.onFailure(error)
        return true
    }

    val uiState = owner.uiState
    val firstSendFeedback = connection.firstSendFeedback
    var draftPreviewVisit by mutableStateOf<ChatDraftPreviewVisit?>(null)
        private set

    var draftPreviewReturn by mutableStateOf<ChatDraftPreviewReturn?>(null)
        private set

    fun showDraftPreview(visit: ChatDraftPreviewVisit?) {
        draftPreviewVisit = visit
        if (visit != null) draftPreviewReturn = null
    }

    fun closeDraftPreview(restoreFocus: Boolean = false) {
        val current = draftPreviewVisit
        draftPreviewVisit = null
        draftPreviewReturn =
            if (restoreFocus && current != null) {
                ChatDraftPreviewReturn(
                    targetKey = current.targetKey,
                    draftKey = current.draftKey,
                    returnKey = current.target.returnKey,
                    restoreKeyboard = current.restoreKeyboard,
                )
            } else null
    }

    internal fun consumeDraftPreviewReturn(
        targetKey: String,
        draftKey: String,
    ): ChatDraftPreviewReturn? {
        val pending = draftPreviewReturn ?: return null
        if (pending.targetKey != targetKey || pending.draftKey != draftKey) return null
        draftPreviewReturn = null
        return pending
    }

    init {
        if (history != null)
            viewModelScope.launch {
                history.updates.collect { evidence ->
                    val threadId = evidence.threadId ?: return@collect
                    if (evidence.hasConfirmedTranscript) {
                        owner.reconcileMessages(connection, threadId, evidence)
                    }
                    if (recovery != null && evidence.hasConfirmedCheckpoint) {
                        owner.reconcileRecovery(connection, threadId, evidence)
                    }
                }
            }
    }

    fun recover(target: ComposerTarget, failureId: String, reset: Boolean = false) =
        owner.recover(connection, target, failureId, reset)

    fun confirmRecoveryReset(
        target: ComposerTarget,
        failureId: String,
        account: ReviewedRecoveryAccount,
    ) = owner.recover(connection, target, failureId, reset = true, confirmedAccount = account)

    fun checkRecoveryReset(target: ComposerTarget, failureId: String, key: String) =
        owner.recover(connection, target, failureId, reset = true, originalResetKey = key)

    var replyFork by mutableStateOf<ComposerTarget?>(null)
        private set

    private var nextFocusToken = 1L

    var blockFocusRequest by mutableStateOf<ComposerBlockFocusRequest?>(null)
        private set

    private fun requestBlockFocus(targetKey: String, blockId: String?) {
        blockFocusRequest = ComposerBlockFocusRequest(targetKey, blockId, nextFocusToken++)
    }

    internal fun consumeBlockFocus(token: Long) {
        if (blockFocusRequest?.token == token) blockFocusRequest = null
    }

    fun startFork(
        origin: ReplyForkOrigin,
        initialFeedback: ComposerFeedbackSelection? = null,
    ): Boolean {
        if (replyFork != null || origin.runId.isBlank()) return false
        val target = owner.beginFork(connection, origin, initialFeedback) ?: return false
        replyFork = target
        if (initialFeedback != null) {
            uiState.value.draft(target)?.feedbackBlocks?.lastOrNull()?.id?.let { blockId ->
                requestBlockFocus(target.key, blockId)
            }
        }
        return true
    }

    fun closeFork(target: ComposerTarget) {
        if (replyFork != target) return
        replyFork = null
        if (blockFocusRequest?.targetKey == target.key) blockFocusRequest = null
        if (draftPreviewVisit?.targetKey == target.key) closeDraftPreview(restoreFocus = false)
        owner.closeFork(target)
    }

    fun open(target: ComposerTarget) {
        // A fork sheet covers the resumed editor without reopening it on dismissal.
        if (target.fork == null) resumedTarget = target
        owner.open(connection, target)
    }

    fun pause(target: ComposerTarget) {
        if (resumedTarget == target) resumedTarget = null
    }

    suspend fun prefillNew(prefix: String): ComposerPrefillResult =
        owner.prefillNew(connection, prefix)

    suspend fun prefillComputer(
        id: String,
        name: String,
        projectId: String?,
    ): ComposerPrefillResult {
        val computer = ComposerMentionTarget.Computer(id, name)
        if (!computer.isValidMention()) return ComposerPrefillResult.Unavailable
        return owner.prefillNew(connection, computer.displayToken() + " ", computer, projectId)
    }

    suspend fun suggestionAttempt(cardId: String): ComposerEntry {
        val target = ComposerTarget(suggestionId = cardId)
        owner.open(connection, target)?.join()
        return uiState.value.entry(target)
    }

    suspend fun prependSuggestion(
        cardId: String,
        option: String,
        threadId: String,
        draft: ComposerDraft,
        syncDraft: Boolean = true,
    ) = owner.prependSuggestion(connection, cardId, option, threadId, draft, syncDraft)

    suspend fun sendSuggestion(
        target: ComposerTarget,
        threadId: String?,
        title: String,
        option: String,
        skip: AttachmentSkip? = null,
        parts: (ComposerState) -> List<JsonObject>,
    ) = owner.sendSuggestion(connection, target, threadId, title, option, skip, parts)

    fun finishSuggestion(target: ComposerTarget, retainReceipt: Boolean = false) =
        owner.finishSuggestion(target, retainReceipt)

    fun edit(target: ComposerTarget, text: String) = edit(target, ComposerInlineContent(text))

    fun edit(
        target: ComposerTarget,
        content: ComposerInlineContent,
        blockId: String? = null,
    ) = owner.edit(connection, target, content, blockId)

    internal fun editVisualization(
        target: ComposerTarget,
        change: (VisualizationSelection) -> VisualizationSelection,
    ) = owner.editVisualization(connection, target, change)

    fun addFeedback(
        target: ComposerTarget,
        selection: ComposerFeedbackSelection,
    ): Boolean {
        val blockId = owner.addFeedback(connection, target, selection) ?: return false
        requestBlockFocus(target.key, blockId)
        return true
    }

    internal fun removeFeedback(
        target: ComposerTarget,
        blockId: String,
        focusedBlockId: String? = null,
    ) {
        val result = owner.removeFeedback(connection, target, blockId, focusedBlockId) ?: return
        requestBlockFocus(target.key, result.nextFocusBlockId)
    }

    fun receiveShare(text: String, uris: List<Uri>) = owner.receiveShare(connection, text, uris)

    fun draftInput(key: String, source: String) = owner.draftInput(key, source)

    fun addAttachments(
        selection: DraftInput,
        uris: List<Uri>,
        replacing: String? = null,
    ) = owner.addAttachments(connection, selection, uris, replacing)

    internal suspend fun newVoiceFile() = owner.newVoiceFile()

    internal fun addVoice(input: DraftInput, recording: VoiceResult, upload: VoiceOpusUpload?) =
        owner.addVoice(connection, input, recording, upload)

    internal fun addCapturedPhoto(
        selection: DraftInput,
        file: File,
        filename: String,
    ): Boolean = owner.addCapturedPhoto(connection, selection, file, filename)

    internal fun addAttachmentSources(
        draftKey: String,
        source: String,
        incoming: List<IncomingAttachmentSource>,
        replacing: String? = null,
    ) = owner.addAttachmentSources(connection, DraftInput(draftKey, source), incoming, replacing)

    internal fun clearAttachments(target: ComposerTarget) =
        owner.clearAttachments(connection, target)

    fun removeAttachment(key: String, source: String? = null) =
        owner.removeAttachment(connection, key, source)

    internal fun retryAttachment(key: String) = owner.retryAttachment(connection, key)

    internal suspend fun checkFailedUploads(draftKey: String, failed: List<DraftChatAttachment>) =
        owner.checkFailedUploads(connection, draftKey, failed)

    fun attachmentFile(key: String) = owner.attachmentFile(key)

    fun send(target: ComposerTarget) = owner.send(connection, target)

    fun send(
        target: ComposerTarget,
        modelPolicy: DraftModelPolicy?,
        skip: AttachmentSkip? = null,
    ) = owner.send(connection, target, modelPolicy, skip)

    fun editDraftModel(target: ComposerTarget, selection: DraftModelSelection) =
        owner.editDraftModel(connection, target, selection)

    fun retryRejectedSend(threadId: String, eventId: String) =
        owner.retryRejectedSend(connection, threadId, eventId)

    fun observe(target: ComposerTarget) = owner.observe(connection, target)

    fun beginNew(projectId: String?) = owner.beginNew(connection, projectId)

    fun selectDestination(target: ComposerTarget, destination: DraftSendDestination) =
        owner.selectDestination(connection, target, destination)

    internal fun revokeDestinationFolder(target: ComposerTarget, folder: ProjectFolder) =
        owner.revokeDestinationFolder(connection, target, folder)

    fun recoverDeletedProjectDraft(
        target: ComposerTarget,
        isDeleted: (String) -> Boolean,
    ) = owner.recoverDeletedProjectNewChat(connection, target, isDeleted)

    fun showFirstSendFeedbackFor(targetKey: String?) =
        connection.showFirstSendFeedbackFor(targetKey)

    fun dismissFirstSendFailure(receipt: FeedbackReceipt<Int>) =
        connection.dismissFirstSendFailure(receipt)

    fun acknowledgeProjectChildren(children: Map<String, NewProjectChild>) =
        owner.acknowledgeProjectChildren(connection, children)

    fun acknowledge(threadId: String) = owner.acknowledge(connection, threadId)

    override fun onCleared() {
        replyFork?.let(::closeFork)
        connection.retired = true
        store.detach(identity, connection, owner)
    }
}
