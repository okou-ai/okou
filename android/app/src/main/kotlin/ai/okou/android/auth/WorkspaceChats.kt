package ai.okou.android.auth

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationHistoryService
import ai.okou.android.chat.ConversationRunUsageService
import ai.okou.android.chat.canConfirmCachedRead
import ai.okou.android.chat.financialActions
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal data class WorkspaceChatModels(
    val list: ChatListModel,
    val history: ConversationHistoryModel,
) {
    fun refreshAfterSend(threadId: String) {
        list.refreshList()
        history.refreshAfterSend(threadId)
    }
}

/** Register the two readers independently under the same workspace access and cache lease. */
internal fun ViewModelStore.workspaceChats(
    service: ChatListService,
    historyService: ConversationHistoryService,
    cache: ChatCacheStore.Lease,
    identity: WorkspaceIdentity,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
    wallMillis: () -> Long = System::currentTimeMillis,
    initialFilter: ChatListFilter = ChatListFilter.Inbox,
    remoteAccessVerified: () -> Boolean = { true },
    initiallyInForeground: Boolean = true,
    onNotificationsMayBeRead: ((Long) -> Unit)? = null,
    runUsageService: ConversationRunUsageService? = null,
): WorkspaceChatModels {
    // These actions run on explicit list requests, after both models have been installed.
    lateinit var history: ConversationHistoryModel
    val chats = workspaceModel {
        ChatListModel(
            service = service,
            cache = cache,
            projectCache = cache,
            identity = identity,
            authorized = authorized,
            onFailure = onFailure,
            dispatcher = dispatcher,
            monotonicMillis = monotonicMillis,
            wallMillis = wallMillis,
            initialFilter = initialFilter,
            remoteAccessVerified = remoteAccessVerified,
            initiallyInForeground = initiallyInForeground,
            onNotificationsMayBeRead = onNotificationsMayBeRead,
            automaticReadSubmission = { history.automaticReadSubmission(it) },
            stopAutomaticRead = { history.stopAutomaticRead(it) },
            readDetail = { history.readBackgroundDetail(it) },
            onDeleted = { history.forgetDeletedHistory(it) },
        )
    }
    history = workspaceModel {
        ConversationHistoryModel(
            service = historyService,
            cache = cache,
            authorized = authorized,
            onFailure = onFailure,
            onRead = { chats.requestIndicators(immediate = true) },
            dispatcher = dispatcher,
            precedingReadWrite = chats::precedingReadWrite,
            wallMillis = wallMillis,
            markRead = { id, displayed ->
                chats.acknowledgeDisplayedRead(id, displayed.readBoundary)
            },
            projectRead = { id, displayed ->
                chats.projectAutomaticRead(id, displayed.readBoundary)
            },
            canConfirmCachedRead = { id, confirmation ->
                chats.uiState.value.canConfirmCachedRead(id, confirmation.readBoundary)
            },
            runUsageService = runUsageService,
            remoteAccessVerified = remoteAccessVerified,
            allowCreditAdvice = financialActions != null,
        )
    }
    return WorkspaceChatModels(chats, history)
}
