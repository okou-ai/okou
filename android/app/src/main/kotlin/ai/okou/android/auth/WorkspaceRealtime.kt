package ai.okou.android.auth

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatHistoryWarming
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatUpdatesModel
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.RealtimeService
import ai.okou.android.chat.dependencyRetryDelayMillis
import ai.okou.android.push.AndroidNotificationReconciler
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/** Cached consumers can observe changes before the verified workspace attaches its transport. */
internal class WorkspaceRealtime : ViewModel() {
    private val mutableChanges = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 16)
    val changes = mutableChanges.asSharedFlow()

    fun attach(
        service: RealtimeService,
        chats: ChatListModel,
        history: ConversationHistoryModel,
        warming: ChatHistoryWarming,
        authorized: () -> Boolean,
        onFailure: (Exception) -> Unit,
        onDraftChanged: (ChatChanges) -> Unit,
        onNotificationsMayBeRead: (Long) -> Unit,
    ): ChatUpdatesModel {
        val updates =
            ChatUpdatesModel(
                service,
                viewModelScope,
                authorized,
                onFailure,
                outputTarget = history.output.target,
                onOutput = history.output::receive,
                onTransport = history.output::transport,
                foregroundChanged = warming::foreground,
                clock = MemorySnapshotClock,
                retryDelayMillis = ::dependencyRetryDelayMillis,
            ) { change ->
                if (change.resync || change.templates || change.draftTargets.isNotEmpty())
                    onDraftChanged(change)
                if (!mutableChanges.tryEmit(change))
                    viewModelScope.launch { mutableChanges.emit(change) }

                val refreshList = change.resync || change.list
                val verifyCursors = change.resync || change.readCursor
                if (refreshList) {
                    chats.refreshList()
                    chats.invalidateProjectMetadata()
                }
                if (change.indicators || verifyCursors) {
                    chats.requestIndicators(
                        immediate = verifyCursors,
                        verifyReadCursors = verifyCursors,
                    )
                }
                if (refreshList || change.indicators || verifyCursors) {
                    onNotificationsMayBeRead(
                        AndroidNotificationReconciler.ABLY_RECONCILE_DEBOUNCE_MILLIS,
                    )
                }

                if (change.resync) {
                    history.invalidate()
                    history.invalidateDetail()
                    history.invalidateUsage()
                } else {
                    change.messageThreads.forEach { history.invalidateLive(it) }
                    change.detailThreads.forEach { history.invalidateDetail(it) }
                    change.usageThreads.forEach { history.invalidateUsage(it) }
                }
            }
        addCloseable(updates)
        return updates
    }
}
