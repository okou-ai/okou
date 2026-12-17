package ai.okou.android.artifacts

import ai.okou.android.OkouApplication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.imageVersion
import ai.okou.android.testImageContext
import coil3.disk.DiskCache
import java.io.File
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
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactPdfFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun freshDiskCacheReopensPdfBytesAcrossSignatureRotationAndMissesNewRevisions() = runBlocking {
        val directory = temporary.newFolder("pdf-reopen").toOkioPath()
        val workingDir = temporary.newFolder("pdf-reads")
        fun newCache() = DiskCache.Builder().directory(directory).maxSizeBytes(1024L * 1024).build()
        fun newReadFile() = File.createTempFile("read-", ".pdf", workingDir)

        var cache = newCache()
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("%PDF-1.7 first"))
                server.enqueue(MockResponse().setBody("%PDF-1.7 second"))
                val first = server.url("/doc.pdf?X-Amz-Signature=sig1")
                val rotated =
                    first.newBuilder().setQueryParameter("X-Amz-Signature", "sig2").build()
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactPdfFiles({ cache }, ::newReadFile, transfers).use { files ->
                        assertEquals(
                            "%PDF-1.7 first",
                            files.withFile(first, imageVersion("pdf-1", first)) {
                                it.file.readText()
                            },
                        )
                        val firstRequest = server.takeRequest(5, TimeUnit.SECONDS)
                        assertNotNull(firstRequest)
                        assertNull(firstRequest?.getHeader("Authorization"))
                        assertNull(firstRequest?.getHeader("Cookie"))
                    }
                }
                cache.shutdown()
                cache = newCache()
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactPdfFiles({ cache }, ::newReadFile, transfers).use { files ->
                        assertEquals(
                            "%PDF-1.7 first",
                            files.withFile(
                                rotated,
                                imageVersion("pdf-1", rotated),
                                cachedOnly = true,
                            ) {
                                it.file.readText()
                            },
                        )
                        assertEquals(1, server.requestCount)
                        val revision = imageVersion("pdf-2", rotated)
                        assertNull(files.withFile(rotated, revision, cachedOnly = true) { it.file })
                        assertEquals(
                            "%PDF-1.7 second",
                            files.withFile(rotated, revision) { it.file.readText() },
                        )
                        assertEquals(2, server.requestCount)
                    }
                }
            }
        } finally {
            cache.shutdown()
        }
    }

    @Test
    fun pinnedUnreadableBytesDoNotBlockFreshReads() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("corrupt-pdf"))
            server.enqueue(MockResponse().setBody("%PDF-healthy"))
            val url = server.url("/doc.pdf")
            val version = imageVersion("pdf-corrupt", url)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactPdfFiles(::testImageContext, transfers).use { files ->
                    files.withFile(url, version) { old ->
                        val pin = checkNotNull(old.pin())
                        try {
                            old.discardUnreadable()
                            assertNull(old.pin())
                            files.withFile(url, version) { fresh ->
                                // A late discard on the old handle must not evict the fresh copy.
                                old.discardUnreadable()
                                checkNotNull(fresh.pin()).use {
                                    assertEquals("%PDF-healthy", fresh.file.readText())
                                }
                            }
                            assertEquals("corrupt-pdf", old.file.readText())
                        } finally {
                            pin.close()
                        }
                    }
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test
    fun rejectsFilesExceedingMaxFileBytesWithoutPublishingToCache() = runBlocking {
        val cacheDir = temporary.newFolder("pdf-limit-cache").toOkioPath()
        val workingDir = temporary.newFolder("pdf-limit-reads")
        val cache = DiskCache.Builder().directory(cacheDir).maxSizeBytes(1024L * 1024).build()
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("X".repeat(64)))
                val url = server.url("/huge.pdf")
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactPdfFiles(
                            diskCache = { cache },
                            createReadFile = { File.createTempFile("read-", ".pdf", workingDir) },
                            transfers = transfers,
                            maxFileBytes = 32L,
                        )
                        .use { files ->
                            try {
                                files.withFile(url, "huge-key") {
                                    fail("Oversized PDF should fail")
                                }
                                fail("Expected ResponseLimitExceeded")
                            } catch (_: ResponseLimitExceeded) {}
                            assertNull(
                                files.withFile(url, "huge-key", cachedOnly = true) { it.file },
                            )
                            assertTrue(workingDir.listFiles().orEmpty().isEmpty())
                        }
                }
            }
        } finally {
            cache.shutdown()
        }
    }

    @Test
    fun cancelledTransferRetriesAndAnotherSessionReusesCompletedBytes() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/shared-workspace.pdf")
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("%PDF-workspace-1"))
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactPdfFiles(::testImageContext, transfers).use { files ->
                    val abandoned =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            files.withFile(url, imageVersion("v1", url)) {
                                fail("Cancelled file published")
                            }
                        }
                    assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                    abandoned.cancelAndJoin()
                    assertEquals(
                        "%PDF-workspace-1",
                        files.withFile(url, imageVersion("v1", url)) { it.file.readText() },
                    )
                }
                ArtifactPdfFiles(::testImageContext, transfers).use { other ->
                    assertEquals(
                        "%PDF-workspace-1",
                        other.withFile(url, imageVersion("v1", url), cachedOnly = true) {
                            it.file.readText()
                        },
                    )
                }
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun concurrentConsumersShareInFlightTransferWhenFirstLeaves() = runBlocking {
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
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactPdfFiles(::testImageContext, transfers).use { files ->
                    try {
                        val first =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, imageVersion("shared-v1", url)) {
                                    it.file.readText()
                                }
                            }
                        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        val second =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, imageVersion("shared-v1", url)) {
                                    it.file.readText()
                                }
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
    fun closeCancelsInFlightTransfersWhilePreservingDiskBytesForNextSession() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("%PDF-cached"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val urlCached = server.url("/cached.pdf")
            val urlSlow = server.url("/slow.pdf")
            val cachedVersion = imageVersion("c1", urlCached)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val files = ArtifactPdfFiles(::testImageContext, transfers)
                assertEquals(
                    "%PDF-cached",
                    files.withFile(urlCached, cachedVersion) { it.file.readText() },
                )

                val slow =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        files.withFile(urlSlow, imageVersion("c2", urlSlow)) { it.file.readText() }
                    }
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

                files.close()
                try {
                    slow.await()
                    fail("Expected CancellationException after close")
                } catch (_: CancellationException) {}
                try {
                    files.withFile(urlCached, cachedVersion) {
                        fail("Closed owner should reject reads")
                    }
                    fail("Expected CancellationException on closed owner")
                } catch (_: CancellationException) {}

                ArtifactPdfFiles(::testImageContext, transfers).use { nextSession ->
                    assertEquals(
                        "%PDF-cached",
                        nextSession.withFile(urlCached, cachedVersion, cachedOnly = true) {
                            it.file.readText()
                        },
                    )
                }
            }
        }
    }

    @Test
    fun partialTransfersAreDiscardedAndEvictedOrOsPurgedFilesAreReadAgain() = runBlocking {
        val pdfDiskCache = (testImageContext().applicationContext as OkouApplication).pdfDiskCache
        MockWebServer().use { server ->
            val url = server.url("/partial.pdf")
            server.enqueue(
                MockResponse()
                    .setBody("%PDF-partial")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            for (body in listOf("%PDF-complete", "%PDF-after-eviction", "%PDF-after-os-purge")) {
                server.enqueue(MockResponse().setBody(body))
            }
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactPdfFiles(::testImageContext, transfers).use { files ->
                    val v1 = imageVersion("p1", url)
                    try {
                        files.withFile(url, v1) { fail("Partial transfer published") }
                        fail("Expected IOException")
                    } catch (_: IOException) {}
                    assertNull(files.withFile(url, v1, cachedOnly = true) { it.file })

                    assertEquals("%PDF-complete", files.withFile(url, v1) { it.file.readText() })
                    assertTrue(testImageContext().cacheDir.resolve("pdf_reads").delete())

                    // Active reader stays readable even if the cache entry is removed mid-read.
                    assertEquals(
                        "%PDF-complete",
                        files.withFile(url, v1, cachedOnly = true) {
                            assertTrue(pdfDiskCache.remove(it.cacheKey))
                            it.file.readText()
                        },
                    )
                    val evictedFile =
                        checkNotNull(
                            files.withFile(url, v1) {
                                assertEquals("%PDF-after-eviction", it.file.readText())
                                it.file
                            },
                        )

                    // Simulate Android OS purging the backing file behind DiskCache's journal.
                    assertTrue(evictedFile.delete())
                    assertNull(files.withFile(url, v1, cachedOnly = true) { it.file })
                    assertEquals(
                        "%PDF-after-os-purge",
                        files.withFile(url, v1) { it.file.readText() },
                    )
                    assertEquals(4, server.requestCount)
                }
            }
        }
    }

    @Test
    fun diskCacheIoFailuresFallBackToWorkingFileAndDetachUnreadableReads() = runBlocking {
        val workingDir = temporary.newFolder("pdf-io-fallback-reads")
        val brokenDir = temporary.newFolder("pdf-io-broken-cache").toOkioPath()
        val brokenCache =
            object : DiskCache {
                override val size: Long = 0L
                override val maxSize: Long = 1024L * 1024
                override val directory: Path = brokenDir
                override val fileSystem: FileSystem = FileSystem.SYSTEM

                override fun openSnapshot(key: String): DiskCache.Snapshot? =
                    throw IOException("snapshot failed")

                override fun openEditor(key: String): DiskCache.Editor? =
                    throw IOException("editor failed")

                override fun remove(key: String): Boolean = throw IOException("remove failed")

                override fun clear() {}

                override fun shutdown() {}
            }

        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("%PDF-corrupt"))
            server.enqueue(MockResponse().setBody("%PDF-recovered"))
            val url = server.url("/fallback.pdf")
            val version = imageVersion("fallback-v1", url)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactPdfFiles(
                        diskCache = { brokenCache },
                        createReadFile = { File.createTempFile("read-", ".pdf", workingDir) },
                        transfers = transfers,
                    )
                    .use { files ->
                        assertNull(files.withFile(url, version, cachedOnly = true) { it.file })
                        assertEquals(0, server.requestCount)

                        files.withFile(url, version) { old ->
                            assertEquals("%PDF-corrupt", old.file.readText())
                            val pin = checkNotNull(old.pin())
                            try {
                                old.discardUnreadable()
                                assertNull(old.pin())
                                assertEquals(
                                    "%PDF-recovered",
                                    files.withFile(url, version) { it.file.readText() },
                                )
                                assertEquals("%PDF-corrupt", old.file.readText())
                            } finally {
                                pin.close()
                            }
                        }
                        assertEquals(2, server.requestCount)
                    }
            }
        }
    }

    @Test
    fun onReleaseFiresOnceWhenLastReaderLeavesOrOwnerCloses() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("%PDF-release"))
            val url = server.url("/release.pdf")
            val version = imageVersion("rel-1", url)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactPdfFiles(::testImageContext, transfers).use { files ->
                    var releaseCount = 0
                    lateinit var heldPin: java.io.Closeable
                    lateinit var captured: ArtifactPdfFile
                    files.withFile(url, version) { file ->
                        captured = file
                        file.onRelease { releaseCount++ }
                        heldPin = checkNotNull(file.pin())
                    }
                    // Still pinned by heldPin, so onRelease has not fired yet.
                    assertEquals(0, releaseCount)
                    heldPin.close()
                    assertEquals(1, releaseCount)
                    assertNull(captured.pin())

                    // Registering a listener after release fires immediately.
                    var lateCount = 0
                    captured.onRelease { lateCount++ }
                    assertEquals(1, lateCount)
                }

                // Closing the owner fires onRelease even while a reader still holds a pin.
                val owner = ArtifactPdfFiles(::testImageContext, transfers)
                var closeReleaseCount = 0
                lateinit var closePin: java.io.Closeable
                lateinit var closeFile: ArtifactPdfFile
                owner.withFile(url, version, cachedOnly = true) { file ->
                    closeFile = file
                    file.onRelease { closeReleaseCount++ }
                    closePin = checkNotNull(file.pin())
                }
                assertEquals(0, closeReleaseCount)
                owner.close()
                assertEquals(1, closeReleaseCount)
                assertNull(closeFile.pin())
                closePin.close()
                assertEquals(1, closeReleaseCount)
            }
        }
    }
}
