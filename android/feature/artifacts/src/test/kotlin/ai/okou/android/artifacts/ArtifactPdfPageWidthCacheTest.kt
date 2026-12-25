package ai.okou.android.artifacts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ArtifactPdfPageWidthCacheTest {
    private fun alternatingWidths(pageCount: Int): List<Int> =
        List(pageCount) { page -> if (page % 2 == 0) 612 else 792 }

    private fun forwardOverlappingRanges(pageCount: Int): List<IntRange> = buildList {
        for (page in 0 until pageCount) {
            add(page..page)
            if (page + 1 < pageCount) add(page..(page + 1))
        }
    }

    private fun reverseOverlappingRanges(pageCount: Int): List<IntRange> = buildList {
        for (page in pageCount - 1 downTo 0) {
            add(page..page)
            if (page > 0) add((page - 1)..page)
        }
    }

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
    fun overlappingForwardReverseAndPinchViewportsReuseWidthsAndMatchLockDecisions() = runTest {
        val viewportWidthPx = 1_080
        val zoom = 1.6f
        for (pageCount in listOf(2, 20, 100)) {
            val widths = alternatingWidths(pageCount)
            val cache = PdfPageWidthCache()
            val requested = mutableListOf<Int>()

            val forwardRanges = forwardOverlappingRanges(pageCount)
            for (range in forwardRanges) {
                val cachedMax =
                    cache.resolveMaxWidth(range) { page ->
                        requested.add(page)
                        widths[page]
                    }
                val expectedMax = range.maxOf { widths[it] }
                assertEquals(expectedMax, cachedMax)
                assertEquals(
                    pdfZoomLocksPaging(zoom, viewportWidthPx, expectedMax),
                    pdfZoomLocksPaging(zoom, viewportWidthPx, cachedMax),
                )
            }
            assertEquals(
                "Expected one lookup per page on forward scroll",
                pageCount,
                requested.size,
            )

            // Reversing through overlapping ranges within cache capacity requires zero lookups.
            for (range in reverseOverlappingRanges(pageCount)) {
                val cachedMax =
                    cache.resolveMaxWidth(range) { page ->
                        requested.add(page)
                        widths[page]
                    }
                val expectedMax = range.maxOf { widths[it] }
                assertEquals(expectedMax, cachedMax)
                assertEquals(
                    pdfZoomLocksPaging(zoom, viewportWidthPx, expectedMax),
                    pdfZoomLocksPaging(zoom, viewportWidthPx, cachedMax),
                )
            }
            assertEquals("Expected zero extra lookups on reverse scroll", pageCount, requested.size)

            // Pinching in/out across mixed-width pages [0, 1] -> [0] -> [0, 1] reuses cached
            // widths.
            val overlapWidth =
                cache.resolveMaxWidth(0..1) { page ->
                    requested.add(page)
                    widths[page]
                }
            val singleNarrowWidth =
                cache.resolveMaxWidth(0..0) { page ->
                    requested.add(page)
                    widths[page]
                }
            val restoredOverlapWidth =
                cache.resolveMaxWidth(0..1) { page ->
                    requested.add(page)
                    widths[page]
                }
            assertEquals(792, overlapWidth)
            assertEquals(612, singleNarrowWidth)
            assertEquals(792, restoredOverlapWidth)
            assertTrue(pdfZoomLocksPaging(zoom, viewportWidthPx, overlapWidth))
            assertFalse(pdfZoomLocksPaging(zoom, viewportWidthPx, singleNarrowWidth))
            assertTrue(pdfZoomLocksPaging(zoom, viewportWidthPx, restoredOverlapWidth))
            assertEquals("Expected zero extra lookups during pinch", pageCount, requested.size)
        }
    }

    @Test
    fun boundedCacheEvictsLeastRecentlyUsedPagesAndReloadsWhenRevisited() = runTest {
        val widths = listOf(612, 792, 680)
        val cache = PdfPageWidthCache(maxEntries = 2)
        val requested = mutableListOf<Int>()

        assertEquals(
            792,
            cache.resolveMaxWidth(0..1) { page ->
                requested.add(page)
                widths[page]
            },
        )
        assertEquals(listOf(0, 1), requested)

        // Touch page 0 so page 1 becomes least recently used.
        assertEquals(
            612,
            cache.resolveMaxWidth(0..0) { page ->
                requested.add(page)
                widths[page]
            },
        )
        assertEquals(listOf(0, 1), requested)

        // Loading page 2 evicts page 1 while keeping pages 0 and 2.
        assertEquals(
            680,
            cache.resolveMaxWidth(2..2) { page ->
                requested.add(page)
                widths[page]
            },
        )
        assertEquals(listOf(0, 1, 2), requested)

        assertEquals(
            612,
            cache.resolveMaxWidth(0..0) { page ->
                requested.add(page)
                widths[page]
            },
        )
        assertEquals(listOf(0, 1, 2), requested)

        // Revisiting evicted page 1 triggers a fresh read and evicts page 2.
        assertEquals(
            792,
            cache.resolveMaxWidth(1..1) { page ->
                requested.add(page)
                widths[page]
            },
        )
        assertEquals(listOf(0, 1, 2, 1), requested)

        // A range wider than maxEntries still returns the true max while remaining bounded.
        assertEquals(
            792,
            cache.resolveMaxWidth(0..2) { page ->
                requested.add(page)
                widths[page]
            },
        )
        assertEquals(listOf(0, 1, 2, 1, 2), requested)

        // Pages 1 and 2 remain cached; page 0 was evicted by inserting page 2.
        assertEquals(
            792,
            cache.resolveMaxWidth(1..2) { page ->
                requested.add(page)
                widths[page]
            },
        )
        assertEquals(listOf(0, 1, 2, 1, 2), requested)
        assertEquals(
            612,
            cache.resolveMaxWidth(0..0) { page ->
                requested.add(page)
                widths[page]
            },
        )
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

        // Because the cancelled load was dropped, a subsequent read fetches the fresh value.
        val calls = mutableListOf<Int>()
        val freshWidth =
            cache.resolveMaxWidth(0..0) { page ->
                calls.add(page)
                612
            }
        assertEquals(612, freshWidth)
        assertEquals(listOf(0), calls)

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
        var failPage1 = true
        var zeroPage2 = true

        val partialMax =
            cache.resolveMaxWidth(0..1) { page ->
                calls.add(page)
                when (page) {
                    0 -> 612
                    1 ->
                        if (failPage1) throw IllegalStateException("PDF service unavailable")
                        else 792
                    else -> 600
                }
            }
        assertEquals(612, partialMax)
        assertEquals(listOf(0, 1), calls)

        // Page 1 recovers on the next query while page 0 stays cached.
        failPage1 = false
        val recoveredMax =
            cache.resolveMaxWidth(0..1) { page ->
                calls.add(page)
                if (page == 1) 792 else 612
            }
        assertEquals(792, recoveredMax)
        assertEquals(listOf(0, 1, 1), calls)

        // Non-positive widths are neither cached nor used to poison recovery.
        assertEquals(
            0,
            cache.resolveMaxWidth(2..2) { page ->
                calls.add(page)
                if (zeroPage2) 0 else 840
            },
        )
        zeroPage2 = false
        assertEquals(
            840,
            cache.resolveMaxWidth(2..2) { page ->
                calls.add(page)
                if (zeroPage2) 0 else 840
            },
        )
        assertEquals(listOf(0, 1, 1, 2, 2), calls)
    }

    @Test
    fun separateDocumentCachesIsolateIdenticalPageIndices() = runTest {
        val docACache = PdfPageWidthCache()
        val docBCache = PdfPageWidthCache()
        val docBCalls = mutableListOf<Int>()

        val docAWidth = docACache.resolveMaxWidth(0..1) { 792 }
        val docBWidth =
            docBCache.resolveMaxWidth(0..1) { page ->
                docBCalls.add(page)
                612
            }

        assertEquals(792, docAWidth)
        assertEquals(612, docBWidth)
        assertEquals(listOf(0, 1), docBCalls)
        assertTrue(
            pdfZoomLocksPaging(zoom = 1.6f, viewportWidthPx = 1_080, pageWidthPt = docAWidth),
        )
        assertFalse(
            pdfZoomLocksPaging(zoom = 1.6f, viewportWidthPx = 1_080, pageWidthPt = docBWidth),
        )
    }
}
