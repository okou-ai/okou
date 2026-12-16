package ai.okou.android.chat

import android.content.Context
import android.util.AndroidRuntimeException
import android.util.LruCache
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

val LocalHtmlViewport = compositionLocalOf<ConversationHtmlViewport?> { null }

// Height hints never identify a live page or retain HTML, images or an Activity.
data class HtmlSizeKey(val block: String, val sourceHash: Int, val width: Int)

class HtmlPage(val html: String, val managedImages: Boolean) {
    var measured by mutableIntStateOf(0)
    var drawable by mutableStateOf(false)
    var shown by mutableStateOf(false)
    var failed by mutableStateOf(false)
}

class HtmlCard(initialHeight: Int) {
    var height by mutableIntStateOf(initialHeight)
    var page by mutableStateOf<HtmlPage?>(null)
    var visible by mutableStateOf(false)
    var coordinates: LayoutCoordinates? = null

    fun visibility(inside: Boolean, viewport: ConversationHtmlViewport) {
        if (visible == inside) return
        visible = inside
        viewport.forget(this)
        val current = page ?: return
        if (!inside) {
            if (current.shown && !current.managedImages) viewport.retain(this) else page = null
        }
    }

    // The reverse list already keeps content below a top-clipped card fixed.
    fun keepTop(): Boolean {
        val node = coordinates?.takeIf { it.isAttached } ?: return false
        return node.positionInWindow().y >= node.boundsInWindow().top - 1f
    }
}

/** One reverse timeline. The individual AndroidViews still own and destroy their WebViews. */
class ConversationHtmlViewport(
    private val list: LazyListState,
    start: () -> CompletableDeferred<Boolean>,
) {
    val bounds = LayoutBoundsHolder()
    val heights = LruCache<HtmlSizeKey, Int>(128)
    val startup: Deferred<Boolean> by lazy(LazyThreadSafetyMode.NONE, start)
    private val mounts = Mutex()
    private val resizes = Mutex()
    private val recent = ArrayDeque<HtmlCard>()

    suspend fun awaitIdle() {
        if (list.isScrollInProgress) snapshotFlow { list.isScrollInProgress }.first { !it }
    }

    // A finished page need not wait for sibling WebViews to mount. Keep one mount and one
    // resize per idle frame so reading anchors can use the previous resize's layout.
    suspend fun awaitMount() = mounts.withLock { awaitIdleFrame() }

    suspend fun awaitResize() = resizes.withLock { awaitIdleFrame() }

    private suspend fun awaitIdleFrame() {
        do {
            awaitIdle()
            withFrameNanos {}
        } while (list.isScrollInProgress)
    }

    fun forget(card: HtmlCard) {
        recent.remove(card)
    }

    fun retain(card: HtmlCard) {
        recent.addLast(card)
        if (recent.size > 2) recent.removeFirst().page = null
    }
}

fun startChatWebView(context: Context): CompletableDeferred<Boolean> {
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
    WebViewCompat.startUpWebView(
        context.applicationContext,
        WebViewStartUpConfig.Builder(executor).build(),
        object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
            override fun onResult(result: WebViewStartUpResult) {
                started.complete(true)
            }

            override fun onError(error: WebViewStartupException) {
                started.complete(false)
            }
        },
    )
    return started
}
