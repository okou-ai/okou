package ai.okou.android.artifacts

import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.imageVersion
import coil3.disk.DiskCache
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
@Config(sdk = [35], application = MediaTestApplication::class)
class ArtifactZipFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun diskCacheReusesZipAcrossSignatureRotationAndRespectsCachedOnly() = runBlocking {
        val directory = temporary.newFolder("zip-reopen").toOkioPath()
        val workingDir = temporary.newFolder("zip-reads")
        fun newCache() = DiskCache.Builder().directory(directory).maxSizeBytes(1024L * 1024).build()
        fun newReadFile() = File.createTempFile("read-", ".zip", workingDir)

        var cache = newCache()
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("PK-v1"))
                server.enqueue(MockResponse().setBody("PK-v2"))
                val first = server.url("/bundle.zip?X-Amz-Signature=sig1")
                val rotated =
                    first.newBuilder().setQueryParameter("X-Amz-Signature", "sig2").build()
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactZipFiles({ cache }, ::newReadFile, transfers).use { files ->
                        assertEquals(
                            "PK-v1",
                            files.withFile(first, imageVersion("zip-1", first)) {
                                it.file.readText()
                            },
                        )
                        val req = server.takeRequest(5, TimeUnit.SECONDS)
                        assertNotNull(req)
                        assertNull(req?.getHeader("Authorization"))
                        assertNull(req?.getHeader("Cookie"))
                    }
                }
                cache.shutdown()
                cache = newCache()
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactZipFiles({ cache }, ::newReadFile, transfers).use { files ->
                        assertEquals(
                            "PK-v1",
                            files.withFile(
                                rotated,
                                imageVersion("zip-1", rotated),
                                cachedOnly = true,
                            ) {
                                it.file.readText()
                            },
                        )
                        assertEquals(1, server.requestCount)
                        val revision = imageVersion("zip-2", rotated)
                        assertNull(files.withFile(rotated, revision, cachedOnly = true) { it.file })
                        assertEquals(
                            "PK-v2",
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
    fun rejectsOversizedZipStreamWithResponseLimitExceededWithoutCaching() = runBlocking {
        val cacheDir = temporary.newFolder("zip-limit-cache").toOkioPath()
        val workingDir = temporary.newFolder("zip-limit-reads")
        val cache = DiskCache.Builder().directory(cacheDir).maxSizeBytes(1024L * 1024).build()
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("Z".repeat(64)))
                val url = server.url("/huge.zip")
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactZipFiles(
                            diskCache = { cache },
                            createReadFile = { File.createTempFile("read-", ".zip", workingDir) },
                            transfers = transfers,
                            maxFileBytes = 32L,
                        )
                        .use { files ->
                            try {
                                files.withFile(url, "huge-zip-key") {
                                    fail("Oversized ZIP should fail")
                                }
                                fail("Expected ResponseLimitExceeded")
                            } catch (_: ResponseLimitExceeded) {}
                            assertNull(
                                files.withFile(url, "huge-zip-key", cachedOnly = true) { it.file },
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
    fun discardUnreadableEvictsCorruptZipAndAllowsFreshDownload() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("corrupt-zip"))
            server.enqueue(MockResponse().setBody("healthy-zip"))
            val url = server.url("/bundle.zip")
            val version = imageVersion("zip-corrupt", url)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactZipFiles(::mediaTestContext, transfers).use { files ->
                    files.withFile(url, version) { old ->
                        val pin = checkNotNull(old.pin())
                        try {
                            old.discardUnreadable()
                            assertNull(old.pin())
                            files.withFile(url, version) { fresh ->
                                old.discardUnreadable()
                                checkNotNull(fresh.pin()).use {
                                    assertEquals("healthy-zip", fresh.file.readText())
                                }
                            }
                            assertEquals("corrupt-zip", old.file.readText())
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
    fun pinnedHandleSurvivesCacheEvictionAndOnReleaseFiresOnClose() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("PK-release"))
            val url = server.url("/release.zip")
            val version = imageVersion("zip-rel-1", url)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val owner = ArtifactZipFiles(::mediaTestContext, transfers)
                var releaseCount = 0
                lateinit var pin: java.io.Closeable
                lateinit var captured: ArtifactZipFile
                owner.withFile(url, version) { file ->
                    captured = file
                    file.onRelease { releaseCount++ }
                    pin = checkNotNull(file.pin())
                }
                assertEquals(0, releaseCount)
                owner.close()
                assertEquals(1, releaseCount)
                assertNull(captured.pin())
                pin.close()
                assertEquals(1, releaseCount)
            }
        }
    }

    @Test
    fun concurrentConsumersShareSingleTransfer() = runBlocking {
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        check(release.await(10, TimeUnit.SECONDS))
                        return MockResponse().setBody("PK-shared")
                    }
                }
            val url = server.url("/shared.zip")
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactZipFiles(::mediaTestContext, transfers).use { files ->
                    try {
                        val first =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, imageVersion("zip-shared-1", url)) {
                                    it.file.readText()
                                }
                            }
                        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        val second =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, imageVersion("zip-shared-1", url)) {
                                    it.file.readText()
                                }
                            }
                        first.cancelAndJoin()
                        release.countDown()
                        assertEquals("PK-shared", second.await())
                        assertEquals(1, server.requestCount)
                    } finally {
                        release.countDown()
                    }
                }
            }
        }
    }
}
