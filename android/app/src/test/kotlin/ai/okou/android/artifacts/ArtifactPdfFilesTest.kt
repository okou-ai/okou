package ai.okou.android.artifacts

import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.SignedTransferClient
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtifactPdfFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun downloadsWithoutCredentialsAndReusesAcrossPresignedSignatureRotation() = runBlocking {
        val dir = temporary.newFolder("pdf-scope-a")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("%PDF-1.7 first"))
            server.enqueue(MockResponse().setBody("%PDF-1.7 second"))
            val first = server.url("/doc.pdf?X-Amz-Signature=sig1")
            val rotated = first.newBuilder().setQueryParameter("X-Amz-Signature", "sig2").build()
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers).use { files ->
                    val content =
                        files.withFile(first, imageVersion("pdf-1", first)) { it.file.readText() }
                    assertEquals("%PDF-1.7 first", content)
                    val firstRequest = server.takeRequest(5, TimeUnit.SECONDS)
                    assertNotNull(firstRequest)
                    assertNull(firstRequest?.getHeader("Authorization"))
                    assertNull(firstRequest?.getHeader("Cookie"))

                    val reused =
                        files.withFile(
                            rotated,
                            imageVersion("pdf-1", rotated),
                            cachedOnly = true,
                        ) {
                            it.file.readText()
                        }
                    assertEquals("%PDF-1.7 first", reused)
                    assertEquals(1, server.requestCount)

                    val miss =
                        files.withFile(
                            rotated,
                            imageVersion("pdf-2", rotated),
                            cachedOnly = true,
                        ) {
                            it.file.readText()
                        }
                    assertNull(miss)
                    val updated =
                        files.withFile(rotated, imageVersion("pdf-2", rotated)) {
                            it.file.readText()
                        }
                    assertEquals("%PDF-1.7 second", updated)
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test
    fun lruEvictsOldestUnpinnedFilesAndProtectsActivePinnedReaders() = runBlocking {
        val dir = temporary.newFolder("pdf-lru")
        MockWebServer().use { server ->
            val bodyA = "A".repeat(60)
            val bodyB = "B".repeat(60)
            val bodyC = "C".repeat(60)
            server.enqueue(MockResponse().setBody(bodyA))
            server.enqueue(MockResponse().setBody(bodyB))
            server.enqueue(MockResponse().setBody(bodyC))
            val urlA = server.url("/a.pdf")
            val urlB = server.url("/b.pdf")
            val urlC = server.url("/c.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers, maxBytes = 100L).use { files ->
                    val pinA =
                        checkNotNull(
                            files.withFile(urlA, "k-a") { fileA ->
                                assertEquals(bodyA, fileA.file.readText())
                                checkNotNull(fileA.pin())
                            },
                        )
                    try {
                        // Writing B exceeds 100 bytes, but A is actively pinned so A survives.
                        assertEquals(bodyB, files.withFile(urlB, "k-b") { it.file.readText() })
                        assertEquals(
                            bodyA,
                            files.withFile(urlA, "k-a", cachedOnly = true) { it.file.readText() },
                        )
                        // Writing C evicts unpinned B while keeping pinned A and new C.
                        assertEquals(bodyC, files.withFile(urlC, "k-c") { it.file.readText() })
                        assertNull(
                            files.withFile(urlB, "k-b", cachedOnly = true) { it.file.readText() },
                        )
                        assertEquals(
                            bodyA,
                            files.withFile(urlA, "k-a", cachedOnly = true) { it.file.readText() },
                        )
                    } finally {
                        pinA.close()
                    }
                    // Wait for post-release eviction on background dispatcher to bring total <=
                    // 100.
                    files.awaitMaintenance()
                    val remainingBytes =
                        dir.listFiles()?.filter { it.name.endsWith(".pdf") }?.sumOf { it.length() }
                            ?: 0L
                    assertTrue(
                        "Expected total <= 100 bytes, got $remainingBytes",
                        remainingBytes <= 100L,
                    )
                }
            }
        }
    }

    @Test
    fun rejectsFilesExceedingMaxFileBytesWithoutLeavingTempOrCommittedFiles() = runBlocking {
        val dir = temporary.newFolder("pdf-limit")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("X".repeat(64)))
            val url = server.url("/huge.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers, maxBytes = 128L, maxFileBytes = 32L).use {
                    files ->
                    try {
                        files.withFile(url, "huge-key") { fail("Oversized PDF should fail") }
                        fail("Expected ResponseLimitExceeded")
                    } catch (_: ResponseLimitExceeded) {}
                    assertTrue(dir.listFiles().orEmpty().isEmpty())
                }
            }
        }
    }

    @Test
    fun concurrentConsumersShareInFlightTransferWhenFirstLeaves() = runBlocking {
        val dir = temporary.newFolder("pdf-shared")
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        check(release.await(10, TimeUnit.SECONDS))
                        return MockResponse().setBody("%PDF-shared")
                    }
                }
            val url = server.url("/shared.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers).use { files ->
                    try {
                        val first =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, "shared-v1") { it.file.readText() }
                            }
                        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        val second =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, "shared-v1") { it.file.readText() }
                            }
                        first.cancelAndJoin()
                        release.countDown()
                        assertEquals("%PDF-shared", second.await())
                        assertEquals(1, server.requestCount)
                    } finally {
                        release.countDown()
                    }
                }
            }
        }
    }

    @Test
    fun discardUnreadableRemovesCorruptFileSoSubsequentReadRefetches() = runBlocking {
        val dir = temporary.newFolder("pdf-corrupt")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("corrupt-bytes"))
            server.enqueue(MockResponse().setBody("%PDF-healthy"))
            val url = server.url("/doc.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers).use { files ->
                    files.withFile(url, "doc-v1") { corrupt ->
                        assertEquals("corrupt-bytes", corrupt.file.readText())
                        corrupt.discardUnreadable()
                    }
                    assertNull(
                        files.withFile(url, "doc-v1", cachedOnly = true) { it.file.readText() },
                    )
                    assertEquals(
                        "%PDF-healthy",
                        files.withFile(url, "doc-v1") { it.file.readText() },
                    )
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test
    fun evictAndEvictAllDeleteTargetedAndAllCachedFiles() = runBlocking {
        val dir = temporary.newFolder("pdf-evict")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("%PDF-1"))
            server.enqueue(MockResponse().setBody("%PDF-2"))
            val url1 = server.url("/1.pdf")
            val url2 = server.url("/2.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers).use { files ->
                    assertEquals("%PDF-1", files.withFile(url1, "k1") { it.file.readText() })
                    assertEquals("%PDF-2", files.withFile(url2, "k2") { it.file.readText() })

                    files.evict(listOf("k1"))
                    assertNull(files.withFile(url1, "k1", cachedOnly = true) { it.file })
                    files.awaitMaintenance()
                    assertEquals(
                        "%PDF-2",
                        files.withFile(url2, "k2", cachedOnly = true) { it.file.readText() },
                    )

                    files.evictAll()
                    assertNull(files.withFile(url2, "k2", cachedOnly = true) { it.file })
                    files.awaitMaintenance()
                    assertNull(files.withFile(url2, "k2", cachedOnly = true) { it.file })
                }
            }
        }
    }

    @Test
    fun immediateReadAfterEvictRefetchesFreshCopyWithoutClobber() = runBlocking {
        val dir = temporary.newFolder("pdf-evict-race")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("%PDF-old"))
            server.enqueue(MockResponse().setBody("%PDF-fresh"))
            val url = server.url("/race.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers).use { files ->
                    assertEquals("%PDF-old", files.withFile(url, "race-k") { it.file.readText() })
                    files.evict(listOf("race-k"))
                    // Immediately re-read without awaiting background eviction.
                    assertEquals("%PDF-fresh", files.withFile(url, "race-k") { it.file.readText() })
                    // Once maintenance finishes, the fresh copy must still be cached intact.
                    files.awaitMaintenance()
                    assertEquals(
                        "%PDF-fresh",
                        files.withFile(url, "race-k", cachedOnly = true) { it.file.readText() },
                    )
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test
    fun closeDeletesScopedDirectoryAndCancelsInFlightTransfers() = runBlocking {
        val dir = temporary.newFolder("pdf-close")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("%PDF-cached"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val urlCached = server.url("/cached.pdf")
            val urlSlow = server.url("/slow.pdf")
            SignedTransferClient().use { transfers ->
                val files = ArtifactPdfFiles({ dir }, transfers)
                assertEquals("%PDF-cached", files.withFile(urlCached, "c1") { it.file.readText() })
                assertTrue(dir.listFiles().orEmpty().isNotEmpty())

                val slow =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        files.withFile(urlSlow, "c2") { it.file.readText() }
                    }
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

                files.close()
                files.awaitClosed()
                try {
                    slow.await()
                    fail("Expected CancellationException after close")
                } catch (_: CancellationException) {}
                assertFalse("Expected scoped cache directory deleted", dir.exists())
                try {
                    files.withFile(urlCached, "c1") { fail("Closed cache should reject reads") }
                    fail("Expected CancellationException on closed cache")
                } catch (_: CancellationException) {}
            }
        }
    }

    @Test
    fun partialTransferIsDiscardedWithoutPublishingCorruptCache() = runBlocking {
        val dir = temporary.newFolder("pdf-partial")
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setBody("%PDF-partial")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            server.enqueue(MockResponse().setBody("%PDF-complete"))
            val url = server.url("/partial.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers).use { files ->
                    try {
                        files.withFile(url, "p1") { fail("Partial transfer published") }
                        fail("Expected IOException")
                    } catch (_: IOException) {}
                    assertNull(files.withFile(url, "p1", cachedOnly = true) { it.file })
                    assertEquals("%PDF-complete", files.withFile(url, "p1") { it.file.readText() })
                }
            }
        }
    }

    @Test
    fun repinRestoresHoldAfterReadersDropToZeroAndBlocksStaleHandlesAfterEvictOrDiscard() =
        runBlocking {
            val dir = temporary.newFolder("pdf-repin")
            MockWebServer().use { server ->
                val bodyA = "A".repeat(60)
                val bodyB = "B".repeat(60)
                val bodyFresh = "F".repeat(60)
                server.enqueue(MockResponse().setBody(bodyA))
                server.enqueue(MockResponse().setBody(bodyB))
                server.enqueue(MockResponse().setBody(bodyFresh))
                val urlA = server.url("/a.pdf")
                val urlB = server.url("/b.pdf")
                SignedTransferClient().use { transfers ->
                    ArtifactPdfFiles({ dir }, transfers, maxBytes = 100L).use { files ->
                        val handleA = checkNotNull(files.withFile(urlA, "k-a") { it })
                        assertTrue(handleA.generation > 0L)

                        // Original withFile exited (readers == 0, job cancelled), simulating
                        // pause + Activity recreate; re-pinning the cached handle must succeed.
                        val repin = checkNotNull(handleA.pin())
                        try {
                            // While re-pinned, writing B (> maxBytes total) must not evict A.
                            assertEquals(bodyB, files.withFile(urlB, "k-b") { it.file.readText() })
                            assertTrue(handleA.file.isFile)
                            val cachedGen =
                                files.withFile(urlA, "k-a", cachedOnly = true) { it.generation }
                            assertEquals(handleA.generation, cachedGen)
                        } finally {
                            repin.close()
                        }

                        // Evicting k-a blocks the old handle from ever re-pinning — even after a
                        // brand-new download repopulates k-a with a fresh generation!
                        files.evict(listOf("k-a"))
                        assertNull(handleA.pin())

                        val freshHandle = checkNotNull(files.withFile(urlA, "k-a") { it })
                        assertTrue(freshHandle.generation > handleA.generation)
                        assertEquals(bodyFresh, freshHandle.file.readText())
                        assertNull(handleA.pin())

                        // Stale discardUnreadable on handleA must NOT delete freshHandle's file.
                        handleA.discardUnreadable()
                        assertTrue(freshHandle.file.isFile)
                        assertEquals(
                            bodyFresh,
                            files.withFile(urlA, "k-a", cachedOnly = true) { it.file.readText() },
                        )

                        // Discarding freshHandle after re-pinning deletes disk file and blocks pin.
                        val freshPin = checkNotNull(freshHandle.pin())
                        try {
                            freshHandle.discardUnreadable()
                            assertFalse(freshHandle.file.exists())
                            assertNull(freshHandle.pin())
                        } finally {
                            freshPin.close()
                        }
                    }
                }
            }
        }

    @Test
    fun repinAfterOsCachePurgeEvictsStaleHoldAndRecoversOnSubsequentRead() = runBlocking {
        val dir = temporary.newFolder("pdf-os-purge")
        MockWebServer().use { server ->
            val bodyFirst = "%PDF-1.7 original"
            val bodyRecovered = "%PDF-1.7 recovered"
            server.enqueue(MockResponse().setBody(bodyFirst))
            server.enqueue(MockResponse().setBody(bodyRecovered))
            val url = server.url("/trimmed.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers).use { files ->
                    val firstHandle = checkNotNull(files.withFile(url, "k-trim") { it })
                    assertTrue(firstHandle.file.isFile)
                    assertEquals(1, server.requestCount)

                    // Readers dropped to 0; simulate Android OS reclaiming cacheDir.
                    assertTrue(firstHandle.file.delete())
                    val repin = checkNotNull(firstHandle.pin())
                    try {
                        // Cache-only read detects missing file, evicts stale hold, and misses.
                        assertNull(files.withFile(url, "k-trim", cachedOnly = true) { it })
                        assertFalse(files.isValid(firstHandle))
                        assertNull(firstHandle.pin())

                        // Full read re-downloads cleanly with a higher generation.
                        val recovered = checkNotNull(files.withFile(url, "k-trim") { it })
                        assertTrue(recovered.generation > firstHandle.generation)
                        assertEquals(bodyRecovered, recovered.file.readText())
                        assertEquals(2, server.requestCount)
                    } finally {
                        repin.close()
                    }

                    // Releasing the evicted repin must leave the newly recovered copy intact.
                    files.awaitMaintenance()
                    assertEquals(
                        bodyRecovered,
                        files.withFile(url, "k-trim", cachedOnly = true) { it.file.readText() },
                    )
                }
            }
        }
    }

    @Test
    fun evictDuringInFlightDownloadAbortsCommitWithoutPublishingStaleFile() = runBlocking {
        val dir = temporary.newFolder("pdf-evict-inflight")
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        check(release.await(10, TimeUnit.SECONDS))
                        return MockResponse().setBody("%PDF-1.7 stale")
                    }
                }
            val url = server.url("/inflight.pdf")
            SignedTransferClient().use { transfers ->
                ArtifactPdfFiles({ dir }, transfers).use { files ->
                    try {
                        val download =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, "k-inflight") { it.file.readText() }
                            }
                        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        files.evict(listOf("k-inflight"))
                        release.countDown()
                        try {
                            download.await()
                            fail("Expected CancellationException when evicted mid-download")
                        } catch (_: CancellationException) {}
                        files.awaitMaintenance()
                        assertNull(files.withFile(url, "k-inflight", cachedOnly = true) { it })
                        assertTrue(
                            dir.listFiles()?.none { it.name.endsWith(".pdf") } ?: true,
                        )
                    } finally {
                        release.countDown()
                    }
                }
            }
        }
    }
}
