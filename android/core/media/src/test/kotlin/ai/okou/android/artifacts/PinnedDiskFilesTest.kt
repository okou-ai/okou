package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import coil3.disk.DiskCache
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import okio.Path.Companion.toOkioPath
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class PinnedDiskFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun openCache() =
        DiskCache.Builder()
            .directory(temporary.root.resolve("cache").toOkioPath())
            .maxSizeBytes(1024 * 1024)
            .build()

    @Test
    fun downloadUsesOneBackingFileAndReopensAfterWorkingNameIsRemoved() = runBlocking {
        val file = temporary.newFile()
        val bytes = ByteArray(16384) { it.toByte() }
        val cache = openCache()
        try {
            val snapshot = retainDiskCacheFile(cache, "preview", file) { file.writeBytes(bytes) }
            checkNotNull(snapshot).use {
                assertTrue(Files.isSameFile(file.toPath(), it.data.toFile().toPath()))
                assertTrue(file.delete())
                assertArrayEquals(bytes, it.data.toFile().readBytes())
            }
        } finally {
            cache.shutdown()
        }
        val reopened = openCache()
        try {
            checkNotNull(reopened.openSnapshot("preview")).use {
                assertArrayEquals(bytes, it.data.toFile().readBytes())
            }
        } finally {
            reopened.shutdown()
        }
    }

    @Test
    fun evictionDuringTransferLeavesTheWorkingFileReadableUntilTheLastPinCloses() =
        withDownloads { files, cache, server ->
            val url = server.url("/preview")
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        cache.remove("preview")
                        return MockResponse().setBody("complete")
                    }
                }

            val (file, pin) =
                checkNotNull(files.withFile(url, "preview") { it.file to checkNotNull(it.pin()) })
            pin.use {
                assertEquals("complete", file.readText())
                assertNull(cache.openSnapshot("preview"))
                assertEquals("complete", files.withFile(url, "preview") { it.file.readText() })
            }
            // A new lookup waits for the previous read's cleanup.
            assertNull(files.withFile(url, "preview", cachedOnly = true) { it.file })
            assertFalse(file.exists())
            assertEquals(1, server.requestCount)
        }

    @Test
    fun cancellingTheLastReaderReleasesTheEditorForTheNextTransfer() =
        withDownloads { files, cache, server ->
            val url = server.url("/preview")
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val pending =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    files.withFile(url, "preview") { fail("Cancelled read was published") }
                }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            pending.cancelAndJoin()
            assertNull(files.withFile(url, "preview", cachedOnly = true) { it.file })
            server.enqueue(MockResponse().setBody("retry"))
            assertEquals("retry", files.withFile(url, "preview") { it.file.readText() })
            checkNotNull(cache.openSnapshot("preview")).use {
                assertEquals("retry", it.data.toFile().readText())
            }
        }

    private fun withDownloads(
        block: suspend CoroutineScope.(PinnedDiskFiles, DiskCache, MockWebServer) -> Unit,
    ) = runBlocking {
        val cache = openCache()
        try {
            MockWebServer().use { server ->
                server.start()
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    PinnedDiskFiles(
                            diskCache = { cache },
                            createReadFile = { temporary.newFile() },
                            transfers = transfers,
                            maxFileBytes = 1024,
                            closeMessage = "Preview closed",
                        )
                        .use { block(it, cache, server) }
                }
            }
        } finally {
            cache.shutdown()
        }
    }
}
