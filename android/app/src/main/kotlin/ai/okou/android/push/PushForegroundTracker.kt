package ai.okou.android.push

/**
 * Process-scoped foreground and active-workspace tracker shared between [SessionModel] and
 * [OkouFirebaseMessagingService].
 */
class PushForegroundTracker {
    private data class ActiveWorkspace(
        val owner: Any,
        val userId: String,
        val workspaceId: String,
        val suppressInForeground: Boolean,
        val warmThread: (suspend (String) -> Unit)?,
    )

    private val lock = Any()
    private val foregroundOwners = mutableSetOf<Any>()
    private var activeWorkspace: ActiveWorkspace? = null

    fun setForeground(owner: Any, active: Boolean) {
        synchronized(lock) {
            if (active) foregroundOwners.add(owner) else foregroundOwners.remove(owner)
        }
    }

    fun setActiveWorkspace(
        owner: Any,
        userId: String,
        workspaceId: String,
        suppressInForeground: Boolean = true,
        warmThread: (suspend (String) -> Unit)? = null,
    ) {
        synchronized(lock) {
            activeWorkspace =
                ActiveWorkspace(
                    owner = owner,
                    userId = userId,
                    workspaceId = workspaceId,
                    suppressInForeground = suppressInForeground,
                    warmThread = warmThread,
                )
        }
    }

    fun clearWorkspace(owner: Any) {
        synchronized(lock) {
            if (activeWorkspace?.owner === owner) activeWorkspace = null
        }
    }

    fun clearOwner(owner: Any) {
        synchronized(lock) {
            foregroundOwners.remove(owner)
            if (activeWorkspace?.owner === owner) activeWorkspace = null
        }
    }

    fun shouldSuppress(userId: String, workspaceId: String): Boolean =
        synchronized(lock) {
            val workspace = activeWorkspace
            foregroundOwners.isNotEmpty() &&
                workspace != null &&
                workspace.suppressInForeground &&
                workspace.userId == userId &&
                workspace.workspaceId == workspaceId
        }

    fun warmerFor(userId: String, workspaceId: String): (suspend (String) -> Unit)? =
        synchronized(lock) {
            activeWorkspace
                ?.takeIf { it.userId == userId && it.workspaceId == workspaceId }
                ?.warmThread
        }
}
