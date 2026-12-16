package ai.okou.android.chat

import android.content.Context
import android.util.AndroidRuntimeException
import android.util.LruCache
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val LocalHtmlViewport = compositionLocalOf<ConversationHtmlViewport?> { null }

// Height hints never identify a live page or retain HTML, images or an Activity.
internal data class HtmlSizeKey(val block: String, val sourceHash: Int, val width: Int)

/** One reverse timeline. The individual AndroidViews still own and destroy their WebViews. */
internal class ConversationHtmlViewport(
    private val list: LazyListState,
    start: () -> CompletableDeferred<Boolean>,
) {
    val bounds = LayoutBoundsHolder()
    val heights = LruCache<HtmlSizeKey, Int>(128)
    private val started by lazy(LazyThreadSafetyMode.NONE, start)
    private val frame = Mutex()
    private val recent = ArrayDeque<HtmlCard>()

    suspend fun prepare(): Boolean {
        awaitIdleFrame()
        if (!started.await()) return false
        // Startup can finish mid-fling. Defer parsing and managed image requests as well.
        if (list.isScrollInProgress) awaitIdleFrame()
        return true
    }

    // Permit one new mount or size change per frame. A fling can start while a card is loading.
    suspend fun awaitIdleFrame() {
        frame.withLock {
            do {
                snapshotFlow { list.isScrollInProgress }.first { !it }
                withFrameNanos {}
            } while (list.isScrollInProgress)
        }
    }

    fun forget(card: HtmlCard) {
        recent.remove(card)
    }

    fun retain(card: HtmlCard) {
        recent.addLast(card)
        if (recent.size > 2) recent.removeFirst().page = null
    }
}

internal fun startChatWebView(context: Context): CompletableDeferred<Boolean> {
    val started = CompletableDeferred<Boolean>()
    // AndroidX loads the provider on this executor before it can report startup errors.
    val executor = Executor { task ->
        Dispatchers.Default.asExecutor().execute {
            try {
                task.run()
            } catch (_: AndroidRuntimeException) {
                started.complete(false)
            } catch (_: UnsupportedOperationException) {
                started.complete(false)
            }
        }
    }
    android.util.Log.i("HtmlTiming", "startup")
    WebViewCompat.startUpWebView(
        context.applicationContext,
        WebViewStartUpConfig.Builder(executor).build(),
        object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
            override fun onResult(result: WebViewStartUpResult) {
                android.util.Log.i("HtmlTiming", "engineReady")
                started.complete(true)
            }

            override fun onError(error: WebViewStartupException) {
                started.complete(false)
            }
        },
    )
    return started
}
