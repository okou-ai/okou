package ai.okou.android.push

import android.content.Intent
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val MAX_EXTERNAL_IDENTIFIER_LENGTH = 512

private const val UUID_HEX = "[0-9a-fA-F]"
internal val PushUuidPattern =
    Regex(
        "$UUID_HEX{8}-$UUID_HEX{4}-[1-8]$UUID_HEX{3}-[89abAB]$UUID_HEX{3}-$UUID_HEX{12}|" +
            "00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff",
    )

internal const val MAX_NOTIFICATION_IDENTIFIER_LENGTH = MAX_EXTERNAL_IDENTIFIER_LENGTH

fun isValidExternalUuid(value: String): Boolean = PushUuidPattern.matches(value)

fun safeIntentStringExtra(intent: Intent, name: String): String? =
    try {
        intent.getStringExtra(name)?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: RuntimeException) {
        null
    }

data class NotificationDestination(
    val id: String = UUID.randomUUID().toString(),
    val userId: String,
    val workspaceId: String,
    val threadId: String,
    val runId: String,
    val notificationId: String,
)

/**
 * Process-scoped handoff for validated notification tap hints awaiting the authenticated session
 * and target workspace. Kept out of Activity SavedState to honor SavedStatePolicy and avoid
 * replaying stale intents across process death.
 */
class NotificationTapInbox {
    private val mutable = MutableStateFlow<NotificationDestination?>(null)
    val pending: StateFlow<NotificationDestination?> = mutable.asStateFlow()

    fun submit(destination: NotificationDestination) {
        mutable.value = destination
    }

    fun consume(id: String): NotificationDestination? {
        while (true) {
            val current = mutable.value ?: return null
            if (current.id != id) return null
            if (mutable.compareAndSet(current, null)) return current
        }
    }

    fun clearIfId(id: String) {
        consume(id)
    }

    fun clearUnlessUser(userId: String) {
        while (true) {
            val current = mutable.value ?: return
            if (current.userId == userId) return
            if (mutable.compareAndSet(current, null)) return
        }
    }

    fun clear() {
        mutable.value = null
    }
}

/** Gives the workspace controls for the one destination that was presented to them. */
class WorkspaceNotificationTap(
    val destination: NotificationDestination,
    private val inbox: NotificationTapInbox,
) {
    fun cancel() = inbox.clearIfId(destination.id)

    fun consume() = inbox.consume(destination.id)
}

fun extractNotificationDestination(intent: Intent?): NotificationDestination? {
    if (intent == null) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    val userId =
        safeIntentStringExtra(intent, PushNotificationRenderer.EXTRA_USER_ID) ?: return null
    val workspaceId =
        safeIntentStringExtra(intent, PushNotificationRenderer.EXTRA_WORKSPACE_ID) ?: return null
    val threadId =
        safeIntentStringExtra(intent, PushNotificationRenderer.EXTRA_THREAD_ID) ?: return null
    val runId = safeIntentStringExtra(intent, PushNotificationRenderer.EXTRA_RUN_ID) ?: return null
    val notificationId =
        safeIntentStringExtra(intent, PushNotificationRenderer.EXTRA_NOTIFICATION_ID) ?: return null
    if (
        userId.length > MAX_EXTERNAL_IDENTIFIER_LENGTH ||
            workspaceId.length > MAX_EXTERNAL_IDENTIFIER_LENGTH ||
            notificationId.length > MAX_EXTERNAL_IDENTIFIER_LENGTH
    ) {
        return null
    }
    if (!isValidExternalUuid(threadId) || !isValidExternalUuid(runId)) return null
    return NotificationDestination(
        userId = userId,
        workspaceId = workspaceId,
        threadId = threadId,
        runId = runId,
        notificationId = notificationId,
    )
}

fun clearNotificationDestinationExtras(intent: Intent?) {
    if (intent == null) return
    try {
        intent.removeExtra(PushNotificationRenderer.EXTRA_USER_ID)
        intent.removeExtra(PushNotificationRenderer.EXTRA_WORKSPACE_ID)
        intent.removeExtra(PushNotificationRenderer.EXTRA_THREAD_ID)
        intent.removeExtra(PushNotificationRenderer.EXTRA_RUN_ID)
        intent.removeExtra(PushNotificationRenderer.EXTRA_STATUS)
        intent.removeExtra(PushNotificationRenderer.EXTRA_NOTIFICATION_ID)
    } catch (_: RuntimeException) {
        // Ignore malformed external intent extras.
    }
}
