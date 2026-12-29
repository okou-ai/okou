package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import coil3.disk.DiskCache
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class PinnedDiskFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun openCache(fileSystem: FileSystem = FileSystem.SYSTEM) =
        DiskCache.Builder()
            .fileSystem(fileSystem)
            .directory(temporary.root.resolve("cache").toOkioPath())
            .maxSizeBytes(1024 * 1024)
            .build()

    @Test
    fun coldPreviewWritesNoPayloadToTheWorkingFileAndReopensFromDisk() {
        val staging = temporary.newFile()
        staging.inputStream().use { original ->
            withDownloads(createReadFile = { staging }) { files, _, server ->
                server.enqueue(MockResponse().setBody("complete"))
                val url = server.url("/preview")
                assertEquals("complete", files.withFile(url, "preview") { it.file.readText() })
                assertFalse(staging.exists())
                // Retain the descriptor so a deleted staging file cannot hide a second write.
                assertEquals(-1, original.read())
            }
        }
        val reopened = openCache()
        try {
            checkNotNull(reopened.openSnapshot("preview")).use {
                assertEquals("complete", it.data.toFile().readText())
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
    fun failedCommitServesTheDownloadOnceAndReleasesTheEditor() {
        val storage =
            object : ForwardingFileSystem(FileSystem.SYSTEM) {
                @Volatile var rejectMoves = false

                override fun atomicMove(source: Path, target: Path) {
                    if (rejectMoves) throw IOException("Cache promotion failed")
                    super.atomicMove(source, target)
                }
            }
        withDownloads(fileSystem = storage) { files, cache, server ->
            val url = server.url("/preview")
            assertEquals(0L, cache.size) // Initialize the journal before failing the edit.
            storage.rejectMoves = true
            server.enqueue(MockResponse().setBody("complete"))
            assertEquals("complete", files.withFile(url, "preview") { it.file.readText() })
            assertEquals(1, server.requestCount)
            assertNull(files.withFile(url, "preview", cachedOnly = true) { it.file })

            storage.rejectMoves = false
            server.enqueue(MockResponse().setBody("retry"))
            assertEquals("retry", files.withFile(url, "preview") { it.file.readText() })
            checkNotNull(cache.openSnapshot("preview")).use {
                assertEquals("retry", it.data.toFile().readText())
            }
        }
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
        createReadFile: () -> File = { temporary.newFile() },
        fileSystem: FileSystem = FileSystem.SYSTEM,
        block: suspend CoroutineScope.(PinnedDiskFiles, DiskCache, MockWebServer) -> Unit,
    ) = runBlocking {
        val cache = openCache(fileSystem)
        try {
            MockWebServer().use { server ->
                server.start()
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    PinnedDiskFiles(
                            diskCache = { cache },
                            createReadFile = createReadFile,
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
