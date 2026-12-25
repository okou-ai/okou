package ai.okou.android.artifacts

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.util.Size
import android.util.SparseArray
import android.view.Display
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.pdf.PdfDocument
import androidx.pdf.RenderParams
import androidx.pdf.content.PageMatchBounds
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.*

class FakePdfDocumentHandle(
    uri: Uri = "file:///tmp/sample.pdf".toUri(),
    pageCount: Int = 2,
    private val searchHandler: (String, IntRange) -> SparseArray<List<PageMatchBounds>> = { _, _ ->
        SparseArray()
    },
    private val pageInfoHandler: (Int) -> PdfDocument.PageInfo = { page ->
        PdfDocument.PageInfo(pageNum = page, height = 800, width = 600)
    },
) {
    val closed = AtomicBoolean(false)
    val closeCount = AtomicInteger(0)
    val searchedRanges = CopyOnWriteArrayList<Pair<String, IntRange>>()
    val pageInfoRequests = CopyOnWriteArrayList<Int>()
    val layoutPageInfoRequests = CopyOnWriteArrayList<Int>()

    val document: PdfDocument =
        Proxy.newProxyInstance(
            PdfDocument::class.java.classLoader,
            arrayOf(PdfDocument::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getUri" -> uri
                "getPageCount" -> pageCount
                "getLinearizationStatus" -> PdfDocument.LINEARIZATION_STATUS_NOT_LINEARIZED
                "getRenderParams" -> RenderParams(RenderParams.RENDER_MODE_FOR_DISPLAY)
                "getFormType" -> PdfDocument.PDF_FORM_TYPE_NONE
                "getPageInfo" -> {
                    val page = args!![0] as Int
                    if (args.size == 2) {
                        pageInfoRequests.add(page)
                    } else {
                        layoutPageInfoRequests.add(page)
                    }
                    pageInfoHandler(page)
                }
                "getPageInfos" -> (args!![0] as IntRange).map(pageInfoHandler)
                "getPageLinks" -> PdfDocument.PdfPageLinks(emptyList(), emptyList())
                "getPageContent",
                "getSelectionBounds",
                "getSelectAllSelectionBounds",
                "getTopPageObjectAtPosition" -> null
                "getAnnotationsForPage",
                "getPageObjects",
                "getFormWidgetInfos" -> emptyList<Any>()
                "searchDocument" -> {
                    val query = args!![0] as String
                    val pageRange = args[1] as IntRange
                    searchedRanges.add(query to pageRange)
                    searchHandler(query, pageRange)
                }
                "getPageBitmapSource" -> {
                    val page = args!![0] as Int
                    object : PdfDocument.BitmapSource {
                        override val pageNumber: Int = page

                        override suspend fun getBitmap(
                            scaledPageSizePx: Size,
                            tileRegion: Rect?,
                        ): Bitmap =
                            createBitmap(
                                scaledPageSizePx.width.coerceAtLeast(1),
                                scaledPageSizePx.height.coerceAtLeast(1),
                            )

                        override fun close() = Unit
                    }
                }
                "addOnPdfContentInvalidatedListener",
                "removeOnPdfContentInvalidatedListener",
                "addOnEditAppliedListener",
                "removeOnEditAppliedListener" -> Unit
                "close" -> {
                    closed.set(true)
                    closeCount.incrementAndGet()
                    Unit
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "FakePdfDocument($uri)"
                else ->
                    when {
                        method.name.startsWith("isFeatureSupported") -> false
                        method.returnType == Boolean::class.javaPrimitiveType -> false
                        method.returnType == Int::class.javaPrimitiveType -> 0
                        else -> null
                    }
            }
        } as PdfDocument
}

fun attachRobolectricDisplay(activity: Activity) {
    val display =
        checkNotNull(activity.getSystemService(DisplayManager::class.java))
            .getDisplay(Display.DEFAULT_DISPLAY)
    var current: Context? = activity
    while (current is ContextWrapper) {
        current = current.baseContext
    }
    val contextImpl = current ?: return
    val displayField = contextImpl.javaClass.getDeclaredField("mDisplay")
    displayField.isAccessible = true
    displayField.set(contextImpl, display)
    val contextTypeField =
        contextImpl.javaClass.declaredFields.firstOrNull { it.name == "mContextType" }
    if (contextTypeField != null) {
        contextTypeField.isAccessible = true
        contextTypeField.setInt(contextImpl, 2)
    }
}
