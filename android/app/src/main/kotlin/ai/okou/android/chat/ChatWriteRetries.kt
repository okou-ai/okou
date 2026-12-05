package ai.okou.android.chat

import ai.okou.android.api.boundedUnexecutedWriteRetryDelayMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal val ChatRowAction.recoversInBackground: Boolean
    get() =
        when (this) {
            ChatRowAction.Archive,
            ChatRowAction.Unarchive,
            ChatRowAction.Pin,
            ChatRowAction.Unpin,
            ChatRowAction.MovePinUp,
            ChatRowAction.MovePinDown,
            ChatRowAction.Mute,
            ChatRowAction.Unmute,
            ChatRowAction.MarkRead,
            ChatRowAction.MarkUnread,
            ChatRowAction.MoveProject -> true
            else -> false
        }

/** A pin reorder shares its retry budget across the individual rank writes. */
internal class ChatWriteRetries {
    private var retries = 0

    suspend fun <T> run(write: suspend (retrying: Boolean) -> T): T {
        var retrying = false
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return write(retrying)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val wait = error.boundedUnexecutedWriteRetryDelayMillis(retries++) ?: throw error
                delay(wait)
                currentCoroutineContext().ensureActive()
            }
            retrying = true
        }
    }
}
