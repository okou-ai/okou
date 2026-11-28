package ai.okou.android.chat

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.net.toUri
import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MermaidOrigin = "https://okou-mermaid.invalid"
private const val MermaidPage = "$MermaidOrigin/index.html"
private const val RenderTimeoutMillis = 6_000L
private const val CacheBytes = 16 * 1024 * 1024
private val mermaidAssets =
    mapOf(
        "/index.html" to "text/html",
        "/render.mjs" to "text/javascript",
        "/mermaid.esm.min.mjs" to "text/javascript",
    )

internal data class MermaidRenderRequest(
    val source: String,
    val surface: Int,
    val card: Int,
    val text: Int,
    val muted: Int,
    val accent: Int,
    val accentText: Int,
    val fontSize: Float,
) {
    private fun Int.cssColor() = "#${toUInt().toString(16).takeLast(6)}"

    fun message() = buildJsonObject {
        put("source", source)
        put("surface", surface.cssColor())
        put("card", card.cssColor())
        put("text", text.cssColor())
        put("muted", muted.cssColor())
        put("accent", accent.cssColor())
        put("accentText", accentText.cssColor())
        put("fontSize", fontSize)
    }
        .toString()
}

internal data class MermaidRenderResult(val bitmap: Bitmap?)

// The conversation displays only the raster result. The temporary, detached page
// has no network, storage, native bridge or access to application origins.
internal class ConversationMermaidRenderer(private val context: Context) {
    private val rendering = Mutex()
    private val cache =
        object : LruCache<MermaidRenderRequest, MermaidRenderResult>(CacheBytes) {
            override fun sizeOf(key: MermaidRenderRequest, value: MermaidRenderResult): Int =
                maxOf(128 * 1024, key.source.length * 2 + (value.bitmap?.allocationByteCount ?: 0))
        }

    fun cached(request: MermaidRenderRequest): MermaidRenderResult? = cache.get(request)

    suspend fun render(request: MermaidRenderRequest): MermaidRenderResult = rendering.withLock {
        cached(request)?.let {
            return@withLock it
        }
        if (request.source.length > 50_000 || request.source.lineSequence().take(501).count() > 500)
            return@withLock MermaidRenderResult(null)
        val png =
            try {
                withTimeoutOrNull(RenderTimeoutMillis) { renderPage(request) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: RuntimeException) {
                null
            }
        // A crashed or unavailable WebView is transient. Syntax and type failures are stable.
        if (png == null) return@withLock MermaidRenderResult(null)
        val bitmap =
            if (png.isEmpty()) null
            else
                withContext(Dispatchers.Default) {
                    val bytes = Base64.decode(png, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
        MermaidRenderResult(bitmap).also { cache.put(request, it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun renderPage(request: MermaidRenderRequest): String? {
        val web = WebView(context)
        var receiver: WebMessagePort? = null
        try {
            web.settings.apply {
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                javaScriptEnabled = true
            }
            return suspendCancellableCoroutine { continuation ->
                fun finish(result: String?) {
                    if (continuation.isActive) continuation.resume(result)
                }
                web.webViewClient =
                    object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse {
                            val url = request.url
                            val path = url.encodedPath
                            val type = mermaidAssets[path]
                            if (type != null && url.toString() == MermaidOrigin + path) {
                                try {
                                    return WebResourceResponse(
                                        type,
                                        "UTF-8",
                                        context.assets.open("mermaid$path"),
                                    )
                                } catch (_: IOException) {
                                    // A missing packaged asset fails the local document.
                                }
                            }
                            return WebResourceResponse("text/plain", "UTF-8", null)
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest,
                        ): Boolean = true

                        override fun onPageFinished(view: WebView, url: String) {
                            if (url != MermaidPage || receiver != null || !continuation.isActive)
                                return
                            try {
                                val (native, page) = view.createWebMessageChannel()
                                receiver = native
                                native.setWebMessageCallback(
                                    object : WebMessagePort.WebMessageCallback() {
                                        override fun onMessage(
                                            port: WebMessagePort,
                                            message: WebMessage,
                                        ) {
                                            finish(message.data)
                                        }
                                    },
                                )
                                view.postWebMessage(
                                    WebMessage(request.message(), arrayOf(page)),
                                    MermaidOrigin.toUri(),
                                )
                            } catch (_: RuntimeException) {
                                finish(null)
                            }
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest,
                            error: WebResourceError,
                        ) {
                            if (request.isForMainFrame) finish(null)
                        }

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean {
                            finish(null)
                            return true
                        }
                    }
                web.loadUrl(MermaidPage)
            }
        } finally {
            try {
                receiver?.close()
            } finally {
                web.destroy()
            }
        }
    }
}
