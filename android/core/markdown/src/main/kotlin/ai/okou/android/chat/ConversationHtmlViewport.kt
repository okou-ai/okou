package ai.okou.android.chat

import android.content.Context
import android.util.AndroidRuntimeException
import android.util.LruCache
import androidx.compose.foundation.gestures.ScrollableState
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
import kotlinx.coroutines.withTimeoutOrNull

val LocalHtmlViewport = compositionLocalOf<ConversationHtmlViewport?> { null }
val LocalMarkdownHtmlPreview = compositionLocalOf<MarkdownHtmlPreviewHost?> { null }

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

class MarkdownHtmlPreviewHost(
    val heights: LruCache<HtmlSizeKey, Int> = LruCache(128),
    start: () -> CompletableDeferred<Boolean>,
) {
    private val started by lazy(LazyThreadSafetyMode.NONE, start)

    fun start(): CompletableDeferred<Boolean> = started
}

/** One scrollable HTML preview host. Each AndroidView still owns and destroys its own WebView. */
class ConversationHtmlViewport(
    private val isScrolling: () -> Boolean,
    val heights: LruCache<HtmlSizeKey, Int> = LruCache(128),
    private val loadDuringScroll: Boolean = false,
    start: () -> CompletableDeferred<Boolean>,
) {
    // Chat has a single scrolling list. Report readers also page between documents.
    constructor(
        scrollable: ScrollableState,
        heights: LruCache<HtmlSizeKey, Int> = LruCache(128),
        start: () -> CompletableDeferred<Boolean>,
    ) : this(scrollable::isScrollInProgress, heights, loadDuringScroll = true, start = start)

    val bounds = LayoutBoundsHolder()
    val startup: Deferred<Boolean> by lazy(LazyThreadSafetyMode.NONE, start)
    private val mounts = Mutex()
    private val resizes = Mutex()
    private val recent = ArrayDeque<HtmlCard>()

    val scrollingChat: Boolean
        get() = loadDuringScroll && isScrolling()

    // The visible slot owns this wait. Leaving the viewport cancels it, stopping ends it early.
    suspend fun awaitLoad() {
        if (scrollingChat) withTimeoutOrNull(120) { awaitIdle() } else awaitIdle()
    }

    // Recheck report movement after WebKit startup and before revealing an existing size.
    suspend fun awaitReportIdle() {
        if (!loadDuringScroll) awaitIdle()
    }

    private suspend fun awaitIdle() {
        if (isScrolling()) snapshotFlow { isScrolling() }.first { !it }
    }

    suspend fun awaitMount() = mounts.withLock {
        if (loadDuringScroll) withFrameNanos {} else awaitIdleFrame()
    }

    // Resize only at rest, one card per frame so reading anchors see the previous layout.
    suspend fun awaitResize() = resizes.withLock { awaitIdleFrame() }

    private suspend fun awaitIdleFrame() {
        do {
            awaitIdle()
            withFrameNanos {}
        } while (isScrolling())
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
