package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.settings.DefaultModelOptions
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

class ChatComposerModel(
    service: ChatComposerService?,
    private val store: ComposerJournalStore,
    private val identity: WorkspaceIdentity,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    accepted: (String) -> Unit,
    recovery: AssistantRecoveryModel? = null,
    history: ConversationHistoryModel? = recovery?.history,
    private val chatList: ChatListModel? = null,
    onMessageAccepted: () -> Unit = {},
    projectExpansion: ProjectExpansionModel? = null,
) : ViewModel() {
    internal val acceptsAttachments = service?.attachmentService != null
    internal val canStageAttachments = service == null || service.attachmentService != null
    internal val mentionSource =
        chatList
            ?.uiState
            ?.map { it.projects to it.confirmedThreads }
            ?.distinctUntilChanged()
            ?.map { (projects, chats) -> composerMentionSource(projects, chats) }
            ?.distinctUntilChanged()

    internal fun currentMentionSource(): ComposerMentionSource =
        chatList?.uiState?.value?.let { composerMentionSource(it.projects, it.confirmedThreads) }
            ?: ComposerMentionSource()

    internal val workspaceStorageKey = identity.workspaceStorageKey()
    internal val attachmentPickerKey =
        scopeHash(
            listOf(workspaceStorageKey, identity.sessionId, identity.authorizationScope),
        )
    internal val workflowCatalog =
        service?.composerWorkflowService?.let {
            ComposerWorkflowCatalog(
                it,
                store.workflowCacheFile(identity),
                viewModelScope,
                authorized,
                onFailure,
            )
        }
    private val connection =
        ChatComposerOwner.Connection(
            service,
            viewModelScope,
            authorized,
            onFailure,
            accepted,
            recovery,
            history,
            chatList,
            workflowCatalog,
            onMessageAccepted,
        )
    internal val voiceService: VoiceService? =
        (service?.voiceService as? CanonicalVoiceService)?.withReadGate(connection::current)
            ?: service?.voiceService
    private val owner = store.attach(identity, connection)

    internal fun isVoiceAuthorized(): Boolean = connection.current()

    internal fun sentVoiceSeconds(fileId: String): Int? = owner.sentVoiceSeconds(fileId)

    internal fun reportVoiceFailure(error: Exception): Boolean {
        if (!connection.current() || !error.isWorkspaceSessionFailure()) return false
        connection.onFailure(error)
        return true
    }

    val uiState = owner.uiState
    internal val firstSendFeedback = connection.firstSendFeedback
    internal var draftPreviewVisit by mutableStateOf<ChatDraftPreviewVisit?>(null)
        private set

    internal var draftPreviewReturn by mutableStateOf<ChatDraftPreviewReturn?>(null)
        private set

    internal fun showDraftPreview(visit: ChatDraftPreviewVisit?) {
        draftPreviewVisit = visit
        if (visit != null) draftPreviewReturn = null
    }

    internal fun closeDraftPreview(restoreFocus: Boolean = false) {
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
        if (chatList != null && projectExpansion != null)
            viewModelScope.reconcileWorkspaceProjectChildren(
                this,
                chatList,
                projectExpansion,
                connection::current,
            )
        if (history != null)
            viewModelScope.launch {
                history.uiState.collect { state ->
                    val threadId = state.thread?.id ?: return@collect
                    val transcript = state.transcript ?: return@collect
                    owner.reconcileMessages(connection, threadId, transcript)
                    if (recovery != null)
                        history.checkpoint(threadId)?.let {
                            owner.reconcileRecovery(connection, it)
                        }
                }
            }
    }

    fun recover(target: ComposerTarget, failureId: String, reset: Boolean = false) =
        owner.recover(connection, target, failureId, reset)

    internal fun confirmRecoveryReset(
        target: ComposerTarget,
        failureId: String,
        accountId: String,
    ) = owner.recover(connection, target, failureId, reset = true, confirmedAccount = accountId)

    internal fun checkRecoveryReset(target: ComposerTarget, failureId: String, key: String) =
        owner.recover(connection, target, failureId, reset = true, originalResetKey = key)

    internal var replyFork by mutableStateOf<ComposerTarget?>(null)
        private set

    private var nextFocusToken = 1L

    internal var blockFocusRequest by mutableStateOf<ComposerBlockFocusRequest?>(null)
        private set

    private fun requestBlockFocus(targetKey: String, blockId: String?) {
        blockFocusRequest = ComposerBlockFocusRequest(targetKey, blockId, nextFocusToken++)
    }

    internal fun consumeBlockFocus(token: Long) {
        if (blockFocusRequest?.token == token) blockFocusRequest = null
    }

    internal fun startFork(
        thread: ConfirmedChat,
        reply: HistoryMessage,
        initialFeedback: ComposerFeedbackSelection? = null,
    ): Boolean {
        if (replyFork != null || !reply.canFork()) return false
        val target = owner.beginFork(connection, thread, reply, initialFeedback) ?: return false
        replyFork = target
        if (initialFeedback != null) {
            uiState.value.draft(target)?.feedbackBlocks?.lastOrNull()?.id?.let { blockId ->
                requestBlockFocus(target.key, blockId)
            }
        }
        return true
    }

    internal fun closeFork(target: ComposerTarget) {
        if (replyFork != target) return
        replyFork = null
        if (blockFocusRequest?.targetKey == target.key) blockFocusRequest = null
        if (draftPreviewVisit?.targetKey == target.key) closeDraftPreview(restoreFocus = false)
        owner.closeFork(target)
    }

    fun open(target: ComposerTarget) {
        owner.open(connection, target)
    }

    internal suspend fun prefillNew(prefix: String): ComposerPrefillResult =
        owner.prefillNew(connection, prefix)

    internal suspend fun prefillComputer(
        id: String,
        name: String,
        projectId: String?,
    ): ComposerPrefillResult {
        val computer = ComposerMentionTarget.Computer(id, name)
        if (!computer.isValidMention()) return ComposerPrefillResult.Unavailable
        return owner.prefillNew(connection, computer.displayToken() + " ", computer, projectId)
    }

    internal suspend fun suggestionAttempt(cardId: String): ComposerEntry {
        val target = ComposerTarget(suggestionId = cardId)
        owner.open(connection, target)?.join()
        return uiState.value.entry(target)
    }

    internal suspend fun prependSuggestion(
        cardId: String,
        option: String,
        threadId: String,
        draft: ComposerDraft,
        syncDraft: Boolean = true,
    ) = owner.prependSuggestion(connection, cardId, option, threadId, draft, syncDraft)

    internal suspend fun sendSuggestion(
        target: ComposerTarget,
        threadId: String?,
        title: String,
        option: String,
        skip: AttachmentSkip? = null,
        parts: (ComposerState) -> List<JsonObject>,
    ) = owner.sendSuggestion(connection, target, threadId, title, option, skip, parts)

    internal fun finishSuggestion(target: ComposerTarget, retainReceipt: Boolean = false) =
        owner.finishSuggestion(target, retainReceipt)

    fun edit(target: ComposerTarget, text: String) = owner.edit(connection, target, text)

    internal fun edit(target: ComposerTarget, text: String, mentions: List<ComposerInlineMention>) =
        owner.edit(connection, target, text, mentions)

    internal fun addFeedback(
        target: ComposerTarget,
        selection: ComposerFeedbackSelection,
    ): Boolean {
        val blockId = owner.addFeedback(connection, target, selection) ?: return false
        requestBlockFocus(target.key, blockId)
        return true
    }

    internal fun editBlock(
        target: ComposerTarget,
        blockId: String,
        text: String,
        mentions: List<ComposerInlineMention> = emptyList(),
    ) = owner.editBlock(connection, target, blockId, text, mentions)

    internal fun removeFeedback(
        target: ComposerTarget,
        blockId: String,
        focusedBlockId: String? = null,
    ) {
        val result = owner.removeFeedback(connection, target, blockId, focusedBlockId) ?: return
        requestBlockFocus(target.key, result.nextFocusBlockId)
    }

    internal fun receiveShare(text: String, uris: List<Uri>) =
        owner.receiveShare(connection, text, uris)

    internal fun draftInput(key: String, source: String) = owner.draftInput(key, source)

    internal fun addAttachments(
        selection: DraftInput,
        uris: List<Uri>,
        replacing: String? = null,
    ) = owner.addAttachments(connection, selection, uris, replacing)

    internal fun addVoice(input: DraftInput, wav: ByteArray) =
        owner.addVoice(connection, input, wav)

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

    internal fun removeAttachment(key: String, source: String? = null) =
        owner.removeAttachment(connection, key, source)

    internal fun retryAttachment(key: String) = owner.retryAttachment(connection, key)

    internal suspend fun checkFailedUploads(draftKey: String, failed: List<DraftChatAttachment>) =
        owner.checkFailedUploads(connection, draftKey, failed)

    internal fun attachmentFile(key: String) = owner.attachmentFile(key)

    fun send(target: ComposerTarget) = owner.send(connection, target)

    internal fun send(
        target: ComposerTarget,
        options: DefaultModelOptions?,
        skip: AttachmentSkip? = null,
    ) = owner.send(connection, target, options, skip)

    internal fun editDraftModel(target: ComposerTarget, selection: DraftModelSelection) =
        owner.editDraftModel(connection, target, selection)

    internal fun retryRejectedSend(threadId: String, eventId: String) =
        owner.retryRejectedSend(connection, threadId, eventId)

    fun observe(target: ComposerTarget) = owner.observe(connection, target)

    fun beginNew(projectId: String?) = owner.beginNew(connection, projectId)

    internal fun selectDestination(target: ComposerTarget, destination: DraftSendDestination) =
        owner.selectDestination(connection, target, destination)

    internal fun observeProjectDraftRecovery(
        target: ComposerTarget,
        chats: ChatListModel,
        active: () -> Boolean,
        onRecovered: () -> Unit,
    ) = viewModelScope.launch {
        combine(uiState, chats.uiState) { _, list -> list }
            .collect { list ->
                if (active() && recoverDeletedProjectDraft(target, list)) onRecovered()
            }
    }

    internal fun recoverDeletedProjectDraft(
        target: ComposerTarget,
        list: ChatListUiState,
        deletingProjectId: String? = null,
    ) = owner.recoverDeletedProjectNewChat(connection, target, list, deletingProjectId)

    internal fun showFirstSendFeedbackFor(targetKey: String?) =
        connection.showFirstSendFeedbackFor(targetKey)

    internal fun dismissFirstSendFailure(receipt: FeedbackReceipt<Int>) =
        connection.dismissFirstSendFailure(receipt)

    internal fun acknowledgeProjectChildren(children: Map<String, NewProjectChild>) =
        owner.acknowledgeProjectChildren(connection, children)

    fun acknowledge(threadId: String) = owner.acknowledge(connection, threadId)

    override fun onCleared() {
        replyFork?.let(::closeFork)
        connection.retired = true
        store.detach(identity, connection, owner)
    }
}
