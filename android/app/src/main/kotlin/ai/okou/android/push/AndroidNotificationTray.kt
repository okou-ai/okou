package ai.okou.android.push

import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeSession
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ActiveChatNotification(
    val tag: String,
    val userId: String,
    val threadId: String,
    val runId: String,
    val notificationId: String,
    val sessionId: String,
    val instanceId: String,
) {
    fun belongsTo(session: NativeSession): Boolean =
        userId == session.userId && sessionId == session.sessionId
}

internal interface NotificationTrayStore {
    fun active(): List<ActiveChatNotification>

    fun post(payload: AndroidPushPayload, entry: ActiveChatNotification): Boolean

    fun cancel(entries: Collection<ActiveChatNotification>)
}

internal class SystemNotificationTrayStore(context: Context) : NotificationTrayStore {
    private val appContext = context.applicationContext

    private fun manager(): NotificationManager? =
        appContext.getSystemService(NotificationManager::class.java)

    override fun active(): List<ActiveChatNotification> {
        val notifications =
            try {
                manager()?.activeNotifications ?: return emptyList()
            } catch (_: RuntimeException) {
                return emptyList()
            }
        return notifications.mapNotNull { item ->
            if (item.id != PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN) return@mapNotNull null
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    item.notification.channelId != PushNotificationRenderer.CHANNEL_ID_CHAT_RUNS
            ) {
                return@mapNotNull null
            }
            val extras = item.notification.extras
            val userId =
                extras.getString(PushNotificationRenderer.EXTRA_USER_ID) ?: return@mapNotNull null
            val notificationId =
                extras.getString(PushNotificationRenderer.EXTRA_NOTIFICATION_ID)
                    ?: return@mapNotNull null
            val tag = item.tag ?: return@mapNotNull null
            if (tag != notificationTag(userId, notificationId)) return@mapNotNull null
            ActiveChatNotification(
                tag = tag,
                userId = userId,
                threadId =
                    extras.getString(PushNotificationRenderer.EXTRA_THREAD_ID)
                        ?: return@mapNotNull null,
                runId =
                    extras.getString(PushNotificationRenderer.EXTRA_RUN_ID)
                        ?: return@mapNotNull null,
                notificationId = notificationId,
                sessionId =
                    extras.getString(PushNotificationRenderer.EXTRA_SESSION_ID)
                        ?: return@mapNotNull null,
                instanceId =
                    extras.getString(PushNotificationRenderer.EXTRA_INSTANCE_ID)
                        ?: return@mapNotNull null,
            )
        }
    }

    override fun post(payload: AndroidPushPayload, entry: ActiveChatNotification): Boolean {
        val manager = manager() ?: return false
        if (!PushNotificationRenderer.canPostNotifications(appContext)) return false
        PushNotificationRenderer.ensureChatRunsChannel(appContext)
        val notification = PushNotificationRenderer.render(appContext, payload, entry)
        return try {
            manager.notify(
                entry.tag,
                PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN,
                notification,
            )
            true
        } catch (_: SecurityException) {
            false
        }
    }

    override fun cancel(entries: Collection<ActiveChatNotification>) {
        if (entries.isEmpty()) return
        val manager = manager() ?: return
        for (entry in entries) {
            try {
                manager.cancel(entry.tag, PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN)
            } catch (_: RuntimeException) {
                // Best-effort cancellation on OEM NotificationManager quirks.
            }
        }
    }
}

internal fun notificationTag(userId: String, notificationId: String): String =
    "${userId.length}:$userId:$notificationId"

internal enum class NotificationPostResult {
    SessionRejected,
    ForegroundSuppressed,
    Blocked,
    Posted,
}

/** Serializes app-owned tray mutations. A network reconciliation never holds this lock. */
internal class AndroidNotificationTray(
    private val authentication: Authentication,
    private val store: NotificationTrayStore,
    private val foreground: PushForegroundTracker,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val access = Mutex()

    suspend fun post(payload: AndroidPushPayload): NotificationPostResult =
        withContext(ioDispatcher) {
            access.withLock {
                val session =
                    activeSession() ?: return@withLock NotificationPostResult.SessionRejected
                if (session.userId != payload.userId)
                    return@withLock NotificationPostResult.SessionRejected
                if (foreground.shouldSuppress(payload.userId, payload.workspaceId))
                    return@withLock NotificationPostResult.ForegroundSuppressed
                val posted =
                    store.post(
                        payload,
                        ActiveChatNotification(
                            tag = notificationTag(payload.userId, payload.notificationId),
                            userId = payload.userId,
                            threadId = payload.threadId,
                            runId = payload.runId,
                            notificationId = payload.notificationId,
                            sessionId = session.sessionId,
                            instanceId = UUID.randomUUID().toString(),
                        ),
                    )
                if (posted) NotificationPostResult.Posted else NotificationPostResult.Blocked
            }
        }

    suspend fun clearSession(session: NativeSession) =
        withContext(ioDispatcher) {
            access.withLock { store.cancel(store.active().filter { it.belongsTo(session) }) }
        }

    suspend fun clearOutsideSession(snapshot: AuthenticationState) =
        withContext(ioDispatcher) {
            access.withLock {
                val entries = store.active()
                if (authentication.state.value.pushSessionKey() == snapshot.pushSessionKey()) {
                    store.cancel(entries.filter { snapshot.session?.let(it::belongsTo) != true })
                }
            }
        }

    suspend fun snapshot(session: NativeSession): List<ActiveChatNotification> =
        withContext(ioDispatcher) {
            access.withLock {
                val entries = store.active()
                if (!isCurrent(session)) return@withLock emptyList()
                val (owned, foreign) = entries.partition { it.belongsTo(session) }
                store.cancel(foreign)
                owned
            }
        }

    suspend fun removeReconciled(
        session: NativeSession,
        requested: List<ActiveChatNotification>,
    ) {
        if (requested.isEmpty()) return
        withContext(ioDispatcher) {
            access.withLock {
                val byTag = store.active().associateBy { it.tag }
                if (isCurrent(session)) {
                    store.cancel(requested.filter { it.belongsTo(session) && byTag[it.tag] == it })
                }
            }
        }
    }

    private fun activeSession(): NativeSession? =
        authentication.state.value
            .takeIf { it.initialized && !it.failed && it.complete }
            ?.session
            ?.takeIf { it.active }

    private fun isCurrent(session: NativeSession): Boolean =
        activeSession()?.let { it.userId == session.userId && it.sessionId == session.sessionId } ==
            true
}
