package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.pdf.PdfDocument
import androidx.pdf.view.PdfView
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w1080dp-h1920dp-mdpi")
internal class ArtifactPdfPagingLockTest : ArtifactPreviewFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun pdfHandle(
        name: String,
        widths: List<Int>,
        pageInfoHandler: (Int) -> PdfDocument.PageInfo = { page ->
            PdfDocument.PageInfo(pageNum = page, height = PagingPageHeightPt, width = widths[page])
        },
    ): Pair<File, FakePdfDocumentHandle> {
        val file = temporary.tempPdf(name)
        val uri = Uri.fromFile(file)
        val handle =
            FakePdfDocumentHandle(uri, pageCount = widths.size, pageInfoHandler = pageInfoHandler)
        return file to handle
    }

    private fun awaitInitialPdfLayout(
        handle: FakePdfDocumentHandle,
        pageCount: Int,
        minLayoutCalls: Int = pageCount,
        previousPdfView: PdfView? = null,
    ): PdfView {
        val expectedPages = (0 until pageCount).toList()
        var settledView: PdfView? = null
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                val pdfView = findPdfView(compose.activity.window.decorView)
                val ready =
                    pdfView != null &&
                        pdfView !== previousPdfView &&
                        pdfView.pdfDocument === handle.document &&
                        handle.pageInfoRequests.isNotEmpty() &&
                        handle.layoutPageInfoRequests.size >= minLayoutCalls &&
                        handle.layoutPageInfoRequests.containsAll(expectedPages)
                if (ready) settledView = pdfView
                ready
            }
        }
        compose.waitForIdle()
        return checkNotNull(settledView)
    }

    private fun showPdf(
        opener: PdfDocumentOpener,
        file: () -> File,
        dark: () -> Boolean = { false },
        viewport: () -> Modifier = { Modifier.fillMaxSize() },
    ): List<Boolean> {
        attachRobolectricDisplay(compose.activity)
        val lockStates = mutableListOf<Boolean>()
        compose.setContent {
            OkouTheme(dark = dark()) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalPdfDocumentOpener provides opener,
                ) {
                    Box(viewport()) {
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file())),
                            description = "Test PDF",
                            modifier = Modifier.fillMaxSize(),
                            onLockPagingChanged = { lockStates.add(it) },
                        )
                    }
                }
            }
        }
        return lockStates
    }

    private fun waitForLock(expected: Boolean, lockStates: List<Boolean>) {
        compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == expected } }
    }

    @Test
    fun failedPageWidthReadRecoversAndDarkModeToggleReusesCachedWidths() {
        val widths = listOf(612, 792)
        val failPage1 = AtomicBoolean(false)
        val (file, handle) =
            pdfHandle("recover.pdf", widths) { page ->
                if (page == 1 && failPage1.get()) {
                    throw IllegalStateException("Transient isolated service error")
                }
                PdfDocument.PageInfo(
                    pageNum = page,
                    height = PagingPageHeightPt,
                    width = widths[page],
                )
            }
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        var darkMode by mutableStateOf(false)
        val lockStates = showPdf(opener, { file }, { darkMode })

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val lightView = awaitInitialPdfLayout(handle, widths.size)
        waitForLock(false, lockStates)
        assertEquals(listOf(0), handle.pageInfoRequests.toList())

        failPage1.set(true)
        dispatchViewport(lightView, firstVisiblePage = 0, visiblePagesCount = 2, widths)
        compose.waitUntil(5_000) { compose.runOnIdle { handle.pageInfoRequests.size == 2 } }
        assertEquals(listOf(0, 1), handle.pageInfoRequests.toList())
        waitForLock(false, lockStates)

        // Clearing the transient error allows page 1 to recover and lock paging.
        failPage1.set(false)
        dispatchViewport(lightView, firstVisiblePage = 1, visiblePagesCount = 1, widths)
        waitForLock(true, lockStates)
        assertEquals(listOf(0, 1, 1), handle.pageInfoRequests.toList())

        // Toggling dark mode keeps the document open and reuses cached widths with zero extra
        // lookups.
        val layoutCallsBeforeDark = handle.layoutPageInfoRequests.size
        updateAndSettle { darkMode = true }
        val darkView =
            awaitInitialPdfLayout(
                handle,
                widths.size,
                minLayoutCalls = layoutCallsBeforeDark + widths.size,
                previousPdfView = lightView,
            )
        assertFalse(handle.closed.get())
        dispatchViewport(darkView, firstVisiblePage = 0, visiblePagesCount = 2, widths)
        waitForLock(true, lockStates)
        assertEquals(listOf(0, 1, 1), handle.pageInfoRequests.toList())
    }
}
