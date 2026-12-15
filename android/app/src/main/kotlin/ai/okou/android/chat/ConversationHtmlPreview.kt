package ai.okou.android.chat

import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.parsePreviewTarget
import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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

@Composable
internal fun ConversationHtmlPreview(
    source: ConversationCodeSource,
    artifacts: ChatArtifactActions?,
    modifier: Modifier,
    fallback: @Composable () -> Unit,
) {
    if (!source.closed) {
        HtmlPlaceholder(modifier)
        return
    }
    // The document belongs to the fence. Streaming more text below it must not reload WebView.
    key(source.text, artifacts?.images, artifacts?.threadId) {
        var document by remember { mutableStateOf<String?>(null) }
        var failed by remember { mutableStateOf(false) }
        val beforeResize by rememberUpdatedState(LocalBeforeRichContentResize.current)
        LaunchedEffect(Unit) {
            val html =
                staticChatDocument(source.text) { url ->
                    val images = artifacts?.images ?: return@staticChatDocument null
                    val managed =
                        inlineImageSource(url)?.takeUnless {
                            parsePreviewTarget(it) is PreviewTarget.ExternalMedia
                        } ?: return@staticChatDocument null
                    val image =
                        images
                            .observe(InlineImageRequest(artifacts.threadId, managed, 800))
                            .filterNotNull()
                            .first { it.status != InlineImageStatus.Loading }
                    val bitmap = image.bitmap ?: return@staticChatDocument null
                    withContext(Dispatchers.Default) {
                        val bytes = ByteArrayOutputStream()
                        if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                            "data:image/png;base64," +
                                Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
                        else null
                    }
                }
            beforeResize?.invoke()
            if (html == null) failed = true else document = html
        }
        val html = document
        when {
            failed -> fallback()
            html == null -> HtmlPlaceholder(modifier)
            else ->
                StaticChatDocument(html, modifier, { beforeResize?.invoke() }, { failed = true })
        }
    }
}

@Composable
private fun HtmlPlaceholder(modifier: Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(96.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.small)
            .testTag("conversation_html_placeholder"),
    )
}

@Composable
private fun StaticChatDocument(
    html: String,
    modifier: Modifier,
    beforeResize: () -> Unit,
    onFailure: () -> Unit,
) {
    var ready by remember { mutableStateOf(false) }
    Box(modifier.fillMaxWidth()) {
        AndroidView(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(max = MaxPreviewHeight.dp)
                    .testTag("conversation_html_preview"),
            factory = { context ->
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
                                if (request.isForMainFrame) onFailure()
                            }

                            override fun onRenderProcessGone(
                                view: WebView,
                                detail: RenderProcessGoneDetail,
                            ): Boolean {
                                onFailure()
                                return true
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                beforeResize()
                                if (view.contentHeight > MaxPreviewHeight) onFailure()
                                else ready = true
                            }
                        }
                    loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                }
            },
            onRelease = {
                it.destroy()
            },
        )
        if (!ready) HtmlPlaceholder(Modifier)
    }
}

// Parse off the UI thread. Only native, authorized image bytes can supplement the static document.
internal suspend fun staticChatDocument(
    source: String,
    image: suspend (String) -> String?,
): String? {
    val content =
        withContext(Dispatchers.Default) {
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
            parsed
        }
    val replacements = mutableMapOf<String, String>()
    for (node in content.select("img[src],image[href],image[xlink:href]")) {
        for (attr in node.attributes().asList()) {
            if (attr.key != "src" && attr.key !in hrefAttributes) continue
            val url = attr.value
            if (url.startsWith("data:image/") || url.startsWith("#")) continue
            val data = replacements[url] ?: image(url) ?: return null
            replacements[url] = data
            node.attr(attr.key, data)
        }
    }
    return withContext(Dispatchers.Default) {
        val styles = content.head().select("style").outerHtml()
        val body = content.body().html()
        if (body.isBlank()) return@withContext null
        """
        <!doctype html><html><head><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>
          html,body{margin:0;padding:0}body{font:16px/1.6 system-ui;background:white;color:black}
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
