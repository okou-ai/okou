package ai.okou.android.chat

import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.rememberDestinationResumed
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

private const val MaxPreviewHeight = 16_000
// Visible siblings resume together after a fling. Bound their parsing and image compression.
private val htmlDispatcher = Dispatchers.Default.limitedParallelism(2)

internal class HtmlPage(val html: String, val managedImages: Boolean) {
    var loggedDraw = false
    var measured by mutableIntStateOf(0)
    var drawable by mutableStateOf(false)
    var shown by mutableStateOf(false)
    var failed by mutableStateOf(false)
}

internal class HtmlCard(initialHeight: Int) {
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

@Composable
internal fun ConversationHtmlPreview(
    source: ConversationCodeSource,
    blockId: String,
    artifacts: ChatArtifactActions?,
    modifier: Modifier,
    fallback: @Composable () -> Unit,
) {
    // A switch update can remove the viewport before the previous Markdown layout is replaced.
    val viewport = LocalHtmlViewport.current ?: return fallback()
    if (!source.closed) {
        HtmlPlaceholder(modifier.height(96.dp))
        return
    }
    val density = LocalDensity.current
    val ink = MaterialTheme.colorScheme.onSurface.toArgb()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = constraints.maxWidth
        key(
            viewport,
            blockId,
            source.text,
            artifacts?.images,
            artifacts?.threadId,
            width,
            density,
            ink,
        ) {
            val sizeKey = remember { HtmlSizeKey(blockId, source.text.hashCode(), width) }
            val card = remember {
                HtmlCard(viewport.heights.get(sizeKey) ?: with(density) { 96.dp.roundToPx() })
            }

            HtmlSlot(card, viewport, sizeKey, source.text, ink, artifacts, modifier, fallback)
        }
    }
}

@Composable
private fun HtmlSlot(
    card: HtmlCard,
    viewport: ConversationHtmlViewport,
    sizeKey: HtmlSizeKey,
    source: String,
    ink: Int,
    artifacts: ChatArtifactActions?,
    modifier: Modifier,
    fallback: @Composable () -> Unit,
) {
    DisposableEffect(card) { onDispose { viewport.forget(card) } }
    val resumed = card.visible && rememberDestinationResumed()
    val beforeResize by rememberUpdatedState(LocalBeforeRichContentResize.current)
    val page = card.page
    var failed by remember { mutableStateOf(false) }
    if (failed) {
        fallback()
        return
    }
    if (resumed && page == null) {
        LaunchedEffect(card) {
            viewport.awaitIdle()
            if (!card.visible) return@LaunchedEffect
            val prepared = prepareHtmlPage(source, ink, artifacts, viewport)
            android.util.Log.i("HtmlTiming", "prepared ${sizeKey.sourceHash} ${prepared?.html?.hashCode()}")
            if (prepared == null) viewport.awaitResize() else viewport.awaitMount()
            if (!card.visible) return@LaunchedEffect
            if (prepared == null) {
                if (card.keepTop()) beforeResize?.invoke()
                failed = true
            } else card.page = prepared
        }
    }
    val height = with(LocalDensity.current) { card.height.toDp() }
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .clipToBounds()
            .onPlaced { card.coordinates = it }
            .onVisibilityChanged(minFractionVisible = 0f, viewportBounds = viewport.bounds) {
                android.util.Log.i("HtmlTiming", "visible ${sizeKey.sourceHash} $it ${card.page?.shown}")
                card.visibility(it, viewport)
            },
    ) {
        if (page != null && !page.failed) StaticChatDocument(page)
        if (page?.shown != true) HtmlPlaceholder(Modifier.matchParentSize())
    }
    if (page == null || !resumed) return
    val measured = page.measured
    if (page.failed) {
        LaunchedEffect(page) {
            viewport.awaitResize()
            if (card.keepTop()) beforeResize?.invoke()
            failed = true
        }
    } else if (page.drawable && measured > 0 && (!page.shown || measured != card.height)) {
        LaunchedEffect(page, measured) {
            if (measured == card.height) viewport.awaitIdle() else viewport.awaitResize()
            if (card.page !== page || !card.visible || page.failed || measured != page.measured)
                return@LaunchedEffect
            if (measured != card.height && card.keepTop()) beforeResize?.invoke()
            card.height = measured
            viewport.heights.put(sizeKey, measured)
            android.util.Log.i("HtmlTiming", "shown ${sizeKey.sourceHash} $measured")
            page.shown = true
        }
    }
}

private suspend fun prepareHtmlPage(
    source: String,
    ink: Int,
    artifacts: ChatArtifactActions?,
    viewport: ConversationHtmlViewport,
): HtmlPage? {
    // The visible slot has already been laid out. Overlap local parsing with WebKit startup.
    val startup = viewport.startup
    var managedImages = false
    val html =
        staticChatDocument(source, ink) { url ->
            managedImages = true
            val images = artifacts?.images ?: return@staticChatDocument null
            val managed =
                inlineImageSource(url)?.takeUnless {
                    parsePreviewTarget(it) is PreviewTarget.ExternalMedia
                } ?: return@staticChatDocument null
            // A fling can begin during parsing or startup. Do not start a managed read then.
            if (!startup.await()) return@staticChatDocument null
            viewport.awaitIdle()
            val image =
                images
                    .observe(InlineImageRequest(artifacts.threadId, managed, 800))
                    .filterNotNull()
                    .first { it.status != InlineImageStatus.Loading }
            val bitmap = image.bitmap ?: return@staticChatDocument null
            withContext(htmlDispatcher) {
                val bytes = ByteArrayOutputStream()
                if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                    "data:image/png;base64," +
                        Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
                else null
            }
        } ?: return null
    return if (startup.await()) HtmlPage(html, managedImages) else null
}

@Composable
private fun HtmlPlaceholder(modifier: Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.small)
            .testTag("conversation_html_placeholder"),
    )
}

@Composable
private fun StaticChatDocument(page: HtmlPage) {
    // Measure at natural height behind a fixed slot. Neither interim Chromium layouts nor a
    // finished navigation can expose pixels or move the timeline before the visual callback.
    key(page) {
        AndroidView(
            modifier =
                Modifier.fillMaxWidth()
                    .wrapContentHeight(Alignment.Top, unbounded = true)
                    .heightIn(min = 1.dp, max = MaxPreviewHeight.dp)
                    .onSizeChanged { page.measured = it.height }
                    .drawWithContent { if (page.shown) { drawContent(); if (!page.loggedDraw) { page.loggedDraw = true; android.util.Log.i("HtmlTiming", "draw ${page.html.hashCode()}") } } }
                    .testTag("conversation_html_preview"),
            factory = { context ->
                android.util.Log.i("HtmlTiming", "mount ${page.html.hashCode()}")
                val preview =
                    object : WebView(context) {
                        // A drag starting on a static card belongs to the conversation.
                        override fun dispatchTouchEvent(event: MotionEvent) = false
                    }
                preview.apply {
                    layoutParams =
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                    setBackgroundColor(Color.TRANSPARENT)
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    settings.javaScriptEnabled = false
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    isFocusable = false
                    isLongClickable = false
                    webViewClient =
                        object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest,
                            ) = true

                            override fun onReceivedError(
                                view: WebView,
                                request: WebResourceRequest,
                                error: WebResourceError,
                            ) {
                                if (request.isForMainFrame) page.failed = true
                            }

                            override fun onRenderProcessGone(
                                view: WebView,
                                detail: RenderProcessGoneDetail,
                            ): Boolean {
                                page.failed = true
                                return true
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                if (page.failed) return
                                if (view.contentHeight > MaxPreviewHeight) {
                                    page.failed = true
                                    return
                                }
                                view.postVisualStateCallback(
                                    0,
                                    object : WebView.VisualStateCallback() {
                                        override fun onComplete(requestId: Long) {
                                            // This page may already have left composition.
                                            // Never access the released WebView here.
                                            android.util.Log.i("HtmlTiming", "drawable ${page.html.hashCode()}")
                                            page.drawable = true
                                        }
                                    },
                                )
                            }
                        }
                    android.util.Log.i("HtmlTiming", "load ${page.html.hashCode()}")
                    loadDataWithBaseURL(null, page.html, "text/html", "UTF-8", null)
                }
            },
            onRelease = { it.destroy() },
        )
    }
}

// Parse off the UI thread. Only native, authorized image bytes can supplement the static document.
internal suspend fun staticChatDocument(
    source: String,
    ink: Int = Color.BLACK,
    image: suspend (String) -> String?,
): String? {
    val (content, images) =
        withContext(htmlDispatcher) {
            val parsed = Jsoup.parse(source)
            parsed.outputSettings().prettyPrint(false)
            parsed
                .select(
                    "script,iframe,frame,object,embed,form,input,button,select,textarea,link,meta,base,foreignObject,animate,animateMotion,animateTransform,set,audio,video,source,track,template",
                )
                .remove()
            for (node in parsed.allElements) {
                val tag = node.normalName()
                for (attribute in node.attributes().asList()) {
                    val name = attribute.key.lowercase()
                    if (
                        name.startsWith("on") ||
                            name in blockedAttributes ||
                            (name == "src" && tag != "img") ||
                            (name in hrefAttributes &&
                                tag != "image" &&
                                (tag == "a" || !attribute.value.startsWith("#")))
                    )
                        node.removeAttr(attribute.key)
                }
            }
            parsed.select("img").removeAttr("loading")
            parsed to parsed.select("img[src],image[href],image[xlink:href]")
        }
    val replacements = mutableMapOf<String, String>()
    for (node in images) {
        for (attr in node.attributes().asList()) {
            if (attr.key != "src" && attr.key !in hrefAttributes) continue
            val url = attr.value
            if (url.startsWith("data:image/") || url.startsWith("#")) continue
            val data = replacements[url] ?: image(url) ?: return null
            replacements[url] = data
            node.attr(attr.key, data)
        }
    }
    return withContext(htmlDispatcher) {
        val styles = content.head().select("style").outerHtml()
        val body = content.body().html()
        if (body.isBlank()) return@withContext null
        """
        <!doctype html><html><head><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>
          html,body{margin:0;padding:0}body{font:16px/1.6 system-ui;background:transparent;color:#${(ink and 0xffffff).toString(16).padStart(6, '0')}}
          main{display:flow-root;overflow-wrap:anywhere}img,svg{max-width:100%}
          *{box-sizing:border-box;animation:none!important;transition:none!important}
        </style>$styles</head><body><main>$body</main></body></html>
        """
            .trimIndent()
    }
}

private val blockedAttributes =
    setOf("srcset", "ping", "autofocus", "contenteditable", "is", "target", "download")
private val hrefAttributes = setOf("href", "xlink:href")
