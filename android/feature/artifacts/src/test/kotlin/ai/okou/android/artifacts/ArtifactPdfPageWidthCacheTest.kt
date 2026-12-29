package ai.okou.android.artifacts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ArtifactPdfPageWidthCacheTest {
    @Test
    fun visiblePageRangeClampsBoundsNormalizesZeroCountAndAvoidsOverflow() {
        assertEquals(IntRange.EMPTY, pdfVisiblePageRange(pageCount = 0, 0, 1))
        assertEquals(IntRange.EMPTY, pdfVisiblePageRange(pageCount = -3, 0, 1))
        assertEquals(0..0, pdfVisiblePageRange(pageCount = 3, firstVisiblePage = 0, 0))
        assertEquals(0..0, pdfVisiblePageRange(pageCount = 3, firstVisiblePage = 0, 1))
        assertEquals(0..1, pdfVisiblePageRange(pageCount = 3, firstVisiblePage = -5, 2))
        assertEquals(2..2, pdfVisiblePageRange(pageCount = 3, firstVisiblePage = 9, 2))
        assertEquals(2..2, pdfVisiblePageRange(pageCount = 3, firstVisiblePage = 2, Int.MAX_VALUE))
    }

    @Test
    fun boundedCacheEvictsLeastRecentlyUsedPagesAndReloadsWhenRevisited() = runTest {
        val widths = listOf(612, 792, 680)
        val cache = PdfPageWidthCache(maxEntries = 2)
        val requested = mutableListOf<Int>()
        suspend fun maxWidth(range: IntRange) =
            cache.resolveMaxWidth(range) { page ->
                requested.add(page)
                widths[page]
            }

        assertEquals(792, maxWidth(0..1))
        // Touch page 0 so page 1 becomes least recently used.
        assertEquals(612, maxWidth(0..0))
        // Loading page 2 evicts page 1 while keeping pages 0 and 2.
        assertEquals(680, maxWidth(2..2))
        assertEquals(listOf(0, 1, 2), requested)
        assertEquals(612, maxWidth(0..0))
        assertEquals(listOf(0, 1, 2), requested)

        // Revisiting evicted page 1 triggers a fresh read and evicts page 2.
        assertEquals(792, maxWidth(1..1))

        // A range wider than maxEntries still returns the true max while remaining bounded.
        assertEquals(792, maxWidth(0..2))

        // Pages 1 and 2 remain cached; page 0 was evicted by inserting page 2.
        assertEquals(792, maxWidth(1..2))
        assertEquals(listOf(0, 1, 2, 1, 2), requested)
        assertEquals(612, maxWidth(0..0))
        assertEquals(listOf(0, 1, 2, 1, 2, 0), requested)
    }

    @Test
    fun cancelledAndStaleLoadsAreDroppedWithoutPopulatingCache() = runTest {
        val cache = PdfPageWidthCache()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Int>()
        var returnedWidth: Int? = null

        val staleJob = launch {
            returnedWidth =
                cache.resolveMaxWidth(0..0) {
                    started.complete(Unit)
                    withContext(NonCancellable) { gate.await() }
                }
        }
        started.await()
        staleJob.cancel()
        gate.complete(999)
        staleJob.join()

        assertTrue(staleJob.isCancelled)
        assertEquals(null, returnedWidth)

        assertEquals(612, cache.resolveMaxWidth(0..0) { 612 })

        // Direct CancellationException from the loader propagates instead of being swallowed.
        var caughtCancellation = false
        try {
            cache.resolveMaxWidth(1..1) { throw CancellationException("Document closed") }
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
    }

    @Test
    fun failedAndNonPositiveReadsAreNotCachedAndRecoverWhilePreservingSiblingWidths() = runTest {
        val cache = PdfPageWidthCache()
        val calls = mutableListOf<Int>()
        suspend fun widths(range: IntRange, load: (Int) -> Int) =
            cache.resolveMaxWidth(range) { page ->
                calls.add(page)
                load(page)
            }

        assertEquals(612, widths(0..1) { if (it == 0) 612 else error("Unavailable") })
        assertEquals(792, widths(0..1) { 792 })
        assertEquals(listOf(0, 1, 1), calls)

        assertEquals(0, widths(2..2) { 0 })
        assertEquals(840, widths(2..2) { 840 })
        assertEquals(listOf(0, 1, 1, 2, 2), calls)
    }
}
