package ai.okou.android.auth

import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.PreparedChatList
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberPreferencesCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

internal fun WorkspaceIdentity.withAccess(role: String, access: MembershipAccess?) =
    copy(
        authorizationScope =
            scopeHash(
                listOf(role) +
                    access
                        ?.let {
                            listOf(
                                it.role,
                                if (it.permissions == null) "unknown" else "known",
                            ) + it.permissions.orEmpty().sorted()
                        }
                        .orEmpty(),
            ),
    )

/** Local reads for one opening. The session owns the lease and the list takes over its read. */
internal class WorkspaceCachePreparation(
    private val scope: CoroutineScope,
    private val cache: ChatCacheStore,
    private val dispatcher: CoroutineDispatcher,
    private val preferencesCache: MemberPreferencesCache,
    private val onPreferences: (WorkspaceIdentity, CachedMemberPreferences) -> Unit,
) : AutoCloseable {
    private var preferences: Job? = null
    private var listIdentity: WorkspaceIdentity? = null
    private var list: Deferred<PreparedChatList?>? = null

    fun restorePreferences(identity: WorkspaceIdentity) {
        if (preferences != null) return
        preferences = scope.launch {
            preferencesCache.load(identity)?.let { onPreferences(identity, it) }
        }
    }

    fun prepareList(identity: WorkspaceIdentity) {
        if (identity == listIdentity) return
        list?.cancel()
        listIdentity = identity
        list = scope.async {
            try {
                cache.prepareChatList(identity, dispatcher)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The authorized cache read owns reporting and recovery.
                null
            }
        }
    }

    fun handOffTo(chats: ChatListModel) {
        chats.restoreStartupCache(checkNotNull(list))
        list = null
    }

    override fun close() {
        preferences?.cancel()
        list?.cancel()
    }
}
