package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import android.content.ClipData
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class LatestCopyJob {
    private var active: Job? = null

    fun cancel() {
        active?.cancel()
        active = null
    }

    fun launch(scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit) {
        active?.cancel()
        active = scope.launch(block = block)
    }
}

@get:ChecksSdkIntAtLeast(api = Build.VERSION_CODES.TIRAMISU)
val hasSystemClipboardFeedback: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

private suspend fun Clipboard.copyPlainText(text: String) {
    setClipEntry(ClipEntry(ClipData.newPlainText(null, text)))
}

data class CopyFeedbackNotice(
    @param:StringRes val message: Int,
    val isError: Boolean = false,
)

private suspend fun Clipboard.tryCopyPlainText(text: String): Boolean =
    try {
        copyPlainText(text)
        true
    } catch (error: CancellationException) {
        throw error
    } catch (_: RuntimeException) {
        false
    }

suspend fun Clipboard.copyPlainTextWithFeedback(
    text: String,
    @StringRes copiedMessage: Int,
    @StringRes failedMessage: Int,
): CopyFeedbackNotice? =
    when {
        !tryCopyPlainText(text) -> CopyFeedbackNotice(failedMessage, isError = true)
        hasSystemClipboardFeedback -> null
        else -> CopyFeedbackNotice(copiedMessage)
    }

class ConversationCopyFeedback {
    private var threadId: String? = null
    var notices by mutableStateOf<List<FeedbackReceipt<CopyFeedbackNotice>>>(emptyList())
        private set

    fun showFor(threadId: String?) {
        if (this.threadId == threadId) return
        this.threadId = threadId
        notices = emptyList()
    }

    fun noticesFor(threadId: String?): List<FeedbackReceipt<CopyFeedbackNotice>> {
        val current = notices
        return if (current.isEmpty() || threadId == null || this.threadId != threadId) emptyList()
        else current
    }

    fun report(threadId: String, notice: CopyFeedbackNotice) {
        if (this.threadId != threadId) return
        val pending = if (notice.isError) notices else notices.filter { it.value.isError }
        notices = pending + FeedbackReceipt(notice)
    }

    fun dismiss(receipt: FeedbackReceipt<CopyFeedbackNotice>) {
        notices = notices - receipt
    }
}

class CopyConfirmationState internal constructor() {
    var confirmed by mutableStateOf(false)
        private set

    internal var generation by mutableIntStateOf(0)
        private set

    fun confirm() {
        confirmed = true
        generation++
    }

    internal fun clear(expectedGeneration: Int) {
        if (generation == expectedGeneration) confirmed = false
    }
}

@Composable
fun rememberCopyConfirmation(): CopyConfirmationState {
    val state = remember { CopyConfirmationState() }
    if (state.confirmed) {
        val generation = state.generation
        LaunchedEffect(generation) {
            delay(OkouMotion.confirmationMillis.toLong())
            state.clear(generation)
        }
    }
    return state
}
