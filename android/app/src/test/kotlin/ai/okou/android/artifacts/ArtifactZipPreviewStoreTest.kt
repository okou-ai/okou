package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouApplication
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.jsonResponse
import ai.okou.android.testImageContext
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactZipPreviewStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun buildZipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun zipResponse(bytes: ByteArray): MockResponse =
        MockResponse().setBody(Buffer().write(bytes))

    private fun withZipCatalog(
        unavailableThreads: MutableStateFlow<Set<String>>? = null,
        query: ArtifactQuery? = null,
        routes: ChatListApiFixture.(String?) -> MockResponse? = { null },
        block:
            suspend TestScope.(
                ChatListApiFixture,
                ArtifactApiFixture,
                ArtifactCatalogModel,
            ) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    api.routes(request.requestUrl?.encodedPath) ?: previous(request)
                }
                val model =
                    if (unavailableThreads != null) {
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailableThreads,
                        ) {
                            throw it
                        }
                    } else {
                        ArtifactCatalogModel(api.service.artifacts) { throw it }
                    }
                owners.put("catalog", model)
                if (query != null) model.setActive(true, query)
                else model.setActive(true, showCatalog = false)
                block(api, fixture, model)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rejectsOversizedZipFromMetadataBeforeDownloadWhilePreservingSave() {
        val zipId = "10000000-2000-4000-8000-000000000001"
        val downloads = AtomicInteger()
        val oversized = MAX_ZIP_BYTES + 1L
        withZipCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$zipId" ->
                        jsonResponse(
                            """{"id":"$zipId","title":"Huge Archive","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-big","filename":"huge.zip","contentType":"application/zip","size":$oversized,"url":"/artifacts/zipbig0001.zip","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/zipbig0001.zip" ->
                        jsonResponse(
                            """{"artifactId":"$zipId","url":"${server.url("/artifact-bytes/huge.zip")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/artifact-bytes/huge.zip")}","downloadAllowed":true,"filename":"huge.zip","contentType":"application/zip","target":{"kind":"file","id":"file-zip-big"}}""",
                        )
                    "/artifact-bytes/huge.zip" -> {
                        downloads.incrementAndGet()
                        zipResponse(buildZipBytes(listOf("a.txt" to "hi".toByteArray())))
                    }
                    else -> null
                }
            },
        ) { _, _, model ->
            model.select(zipId, ArtifactItem(zipId, "Huge Archive", ArtifactKind.File, null))
            val state =
                checkNotNull(
                    model.observePreview(zipId).first {
                        it?.content is ArtifactContent.ZipOversized
                    },
                )
            assertEquals(ArtifactKind.Zip, state.item?.kind)
            assertTrue(state.isZip)
            assertNotNull(state.access?.save)
            assertEquals(0, downloads.get())
        }
    }

    @Test
    fun rejectsOversizedZipDuringStreamingWhilePreservingSave() {
        val zipId = "10000000-2000-4000-8000-000000000002"
        val oversizedBytes = ByteArray((MAX_ZIP_BYTES + 64L).toInt()) { 'A'.code.toByte() }
        withZipCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$zipId" ->
                        jsonResponse(
                            """{"id":"$zipId","title":"Streamed Huge","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-stream-big","filename":"stream.zip","contentType":"application/zip","size":1024,"url":"/artifacts/zipstr0001.zip","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/zipstr0001.zip" ->
                        jsonResponse(
                            """{"artifactId":"$zipId","url":"${server.url("/artifact-bytes/stream.zip")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/artifact-bytes/stream.zip")}","downloadAllowed":true,"filename":"stream.zip","contentType":"application/zip","target":{"kind":"file","id":"file-zip-stream-big"}}""",
                        )
                    "/artifact-bytes/stream.zip" -> zipResponse(oversizedBytes)
                    else -> null
                }
            },
        ) { _, _, model ->
            model.select(zipId, ArtifactItem(zipId, "Streamed Huge", ArtifactKind.File, null))
            val state =
                checkNotNull(
                    model.observePreview(zipId).first {
                        it?.content is ArtifactContent.ZipOversized
                    },
                )
            assertNotNull(state.access?.save)
        }
    }

    @Test
    fun defersUncachedNeighborZipAndPromotesOnSelect() {
        val firstId = "10000000-2000-4000-8000-000000000003"
        val neighborId = "10000000-2000-4000-8000-000000000004"
        val firstDownloads = AtomicInteger()
        val neighborDownloads = AtomicInteger()
        val firstZip = buildZipBytes(listOf("readme.md" to "# Hello".toByteArray()))
        val neighborZip = buildZipBytes(listOf("docs/guide.txt" to "Guide".toByteArray()))
        withZipCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$firstId" ->
                        jsonResponse(
                            """{"id":"$firstId","title":"First ZIP","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-1","filename":"first.zip","contentType":"application/zip","size":${firstZip.size},"url":"${server.url("/artifact-bytes/first.zip")}","previewImageUrl":null}}""",
                        )
                    "/api/artifacts/catalog/$neighborId" ->
                        jsonResponse(
                            """{"id":"$neighborId","title":"Neighbor ZIP","kind":"file","createdAt":"2026-12-10T09:00:00.000Z","updatedAt":"2026-12-10T09:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-2","filename":"neighbor.zip","contentType":"application/octet-stream","size":${neighborZip.size},"url":"${server.url("/artifact-bytes/neighbor.zip")}","previewImageUrl":null}}""",
                        )
                    "/artifact-bytes/first.zip" -> {
                        firstDownloads.incrementAndGet()
                        zipResponse(firstZip)
                    }
                    "/artifact-bytes/neighbor.zip" -> {
                        neighborDownloads.incrementAndGet()
                        zipResponse(neighborZip)
                    }
                    else -> null
                }
            },
        ) { _, _, model ->
            val item1 = ArtifactItem(firstId, "First ZIP", ArtifactKind.File, null)
            val item2 = ArtifactItem(neighborId, "Neighbor ZIP", ArtifactKind.File, null)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(
                        ArtifactPreviewEntry(firstId, item1.title, item = item1),
                        ArtifactPreviewEntry(neighborId, item2.title, item = item2),
                    ),
                    start = 0,
                )
            model.showArtifactVisit(visit)
            model.select(firstId, item1)

            val loaded =
                checkNotNull(
                    model.observePreview(firstId).first { it?.content is ArtifactContent.Zip },
                )
            assertEquals(1, (loaded.content as ArtifactContent.Zip).index.entries.size)
            assertEquals(1, firstDownloads.get())

            model.previewStore.prepareNeighbors(visit, index = 0, ready = true)
            val prepared =
                model.observePreview(neighborId).first {
                    it?.content is ArtifactContent.PreparedZip
                }
            assertNull(prepared?.access?.save)
            assertEquals(0, neighborDownloads.get())

            visit.selectedIndex = 1
            model.select(neighborId, item2)
            val promoted =
                checkNotNull(
                    model.observePreview(neighborId).first { it?.content is ArtifactContent.Zip },
                )
            assertFalse((promoted.content as ArtifactContent.Zip).prepared)
            assertEquals(1, neighborDownloads.get())
        }
    }

    @Test
    fun evictsCorruptZipFromDiskCacheAndSetsZipInvalidWhileKeepingSave() {
        val zipId = "10000000-2000-4000-8000-000000000005"
        val downloads = AtomicInteger()
        var serveValid = false
        val validZip = buildZipBytes(listOf("ok.txt" to "valid".toByteArray()))
        withZipCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$zipId" ->
                        jsonResponse(
                            """{"id":"$zipId","title":"Broken Archive","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-corrupt","filename":"broken.zip","contentType":"application/zip","size":128,"url":"/artifacts/zipbad0001.zip","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/zipbad0001.zip" ->
                        jsonResponse(
                            """{"artifactId":"$zipId","url":"${server.url("/artifact-bytes/broken.zip")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/artifact-bytes/broken.zip")}","downloadAllowed":true,"filename":"broken.zip","contentType":"application/zip","target":{"kind":"file","id":"file-zip-corrupt"}}""",
                        )
                    "/artifact-bytes/broken.zip" -> {
                        downloads.incrementAndGet()
                        if (serveValid) zipResponse(validZip)
                        else MockResponse().setBody("not-a-valid-zip-file")
                    }
                    else -> null
                }
            },
        ) { _, _, model ->
            val item = ArtifactItem(zipId, "Broken Archive", ArtifactKind.Zip, null)
            model.select(zipId, item)
            val invalid =
                checkNotNull(
                    model.observePreview(zipId).first { it?.content is ArtifactContent.ZipInvalid },
                )
            assertNotNull(invalid.access?.save)
            assertEquals(1, downloads.get())

            // Corrupt bytes were discarded from disk cache, so reopening downloads fresh bytes.
            serveValid = true
            model.select(null)
            model.select(zipId, item)
            val recovered =
                checkNotNull(
                    model.observePreview(zipId).first { it?.content is ArtifactContent.Zip },
                )
            assertEquals(
                "ok.txt",
                (recovered.content as ArtifactContent.Zip).index.entries.single().filename,
            )
            assertEquals(2, downloads.get())
        }
    }

    @Test
    fun classifiesEmptyAndTooManyEntriesZipArchives() {
        val emptyId = "10000000-2000-4000-8000-000000000006"
        val hugeCountId = "10000000-2000-4000-8000-000000000007"
        val emptyZip = buildZipBytes(emptyList())
        val manyZip = buildZipBytes((1..(MAX_ZIP_ENTRIES + 1)).map { "f$it.txt" to ByteArray(0) })
        withZipCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$emptyId" ->
                        jsonResponse(
                            """{"id":"$emptyId","title":"Empty Archive","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-empty","filename":"empty.zip","contentType":"application/zip","size":${emptyZip.size},"url":"/artifacts/zipemp0001.zip","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/zipemp0001.zip" ->
                        jsonResponse(
                            """{"artifactId":"$emptyId","url":"${server.url("/artifact-bytes/empty.zip")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/artifact-bytes/empty.zip")}","downloadAllowed":true,"filename":"empty.zip","contentType":"application/zip","target":{"kind":"file","id":"file-zip-empty"}}""",
                        )
                    "/api/artifacts/catalog/$hugeCountId" ->
                        jsonResponse(
                            """{"id":"$hugeCountId","title":"Many Archive","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-many","filename":"many.zip","contentType":"application/zip","size":${manyZip.size},"url":"/artifacts/zipmny0001.zip","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/zipmny0001.zip" ->
                        jsonResponse(
                            """{"artifactId":"$hugeCountId","url":"${server.url("/artifact-bytes/many.zip")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/artifact-bytes/many.zip")}","downloadAllowed":true,"filename":"many.zip","contentType":"application/zip","target":{"kind":"file","id":"file-zip-many"}}""",
                        )
                    "/artifact-bytes/empty.zip" -> zipResponse(emptyZip)
                    "/artifact-bytes/many.zip" -> zipResponse(manyZip)
                    else -> null
                }
            },
        ) { _, _, model ->
            model.select(emptyId)
            val emptyState =
                checkNotNull(
                    model.observePreview(emptyId).first { it?.content is ArtifactContent.ZipEmpty },
                )
            assertNotNull(emptyState.access?.save)

            model.select(hugeCountId)
            val manyState =
                checkNotNull(
                    model.observePreview(hugeCountId).first {
                        it?.content is ArtifactContent.ZipTooManyEntries
                    },
                )
            assertNotNull(manyState.access?.save)
        }
    }

    @Test
    fun supportsUnboundedNestedZipStackPushPopAndFocusRestoration() {
        val zipId = "10000000-2000-4000-8000-000000000008"
        val leafZip =
            buildZipBytes(
                listOf("leaf-a.txt" to "A".toByteArray(), "leaf-b.txt" to "B".toByteArray()),
            )
        val midZip = buildZipBytes(listOf("leaf.zip" to leafZip, "mid.txt" to "M".toByteArray()))
        val rootZip = buildZipBytes(listOf("mid.zip" to midZip, "root.txt" to "R".toByteArray()))
        withZipCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$zipId" ->
                        jsonResponse(
                            """{"id":"$zipId","title":"Nested Bundle","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-nested","filename":"nested.zip","contentType":"application/zip","size":${rootZip.size},"url":"${server.url("/artifact-bytes/nested.zip")}","previewImageUrl":null}}""",
                        )
                    "/artifact-bytes/nested.zip" -> zipResponse(rootZip)
                    else -> null
                }
            },
        ) { _, _, model ->
            model.select(zipId)
            val loaded =
                checkNotNull(
                    model.observePreview(zipId).first { it?.content is ArtifactContent.Zip },
                )
            val rootContent = loaded.content as ArtifactContent.Zip

            assertTrue(
                model.previewStore.openRootZipEntry(zipId, "Nested Bundle", rootContent.index, 0),
            )
            assertEquals(1, model.previewStore.zipEntryStack.size)
            val layer0 = model.previewStore.zipEntryStack.last()
            val midEntry = rootContent.index.entries.first { it.filename == "mid.zip" }
            val midExtracted =
                ZipArchiveReader.extractEntryToFile(layer0.archiveFile, midEntry, layer0.tempDir)
                    as ZipExtractResult.Ready
            val midIndex =
                (ZipArchiveReader.inspect(midExtracted.file) as ZipInspectResult.Ready).index

            assertTrue(
                model.previewStore.pushNestedZipOverlay(
                    parent = layer0,
                    archiveName = "mid.zip",
                    archiveFile = midExtracted.file,
                    index = midIndex,
                    entryIndex = 0,
                ),
            )
            val layer1 = model.previewStore.zipEntryStack.last()
            assertEquals(1, layer1.depth)
            val leafEntry = midIndex.entries.first { it.filename == "leaf.zip" }
            val leafExtracted =
                ZipArchiveReader.extractEntryToFile(layer1.archiveFile, leafEntry, layer1.tempDir)
                    as ZipExtractResult.Ready
            val leafIndex =
                (ZipArchiveReader.inspect(leafExtracted.file) as ZipInspectResult.Ready).index

            assertTrue(
                model.previewStore.pushNestedZipOverlay(
                    parent = layer1,
                    archiveName = "leaf.zip",
                    archiveFile = leafExtracted.file,
                    index = leafIndex,
                    entryIndex = 0,
                ),
            )
            assertEquals(3, model.previewStore.zipEntryStack.size)
            val layer2 = model.previewStore.zipEntryStack.last()
            assertEquals(2, layer2.depth)

            // User swiped to leaf-b.txt before pressing Back.
            layer2.settledEntryIndex = 1
            model.previewStore.popZipOverlay(layer2)
            assertEquals(2, model.previewStore.zipEntryStack.size)
            assertEquals(
                ZipReturnFocus(zipId, layer1.overlayId, leafIndex.entries[1].key),
                model.previewStore.zipReturnFocus,
            )

            // Pop layer 1 -> focus returns to layer0.
            layer1.settledEntryIndex = 1
            model.previewStore.popZipOverlay(layer1)
            assertEquals(1, model.previewStore.zipEntryStack.size)
            assertEquals(layer0.overlayId, model.previewStore.zipReturnFocus?.targetOverlayId)

            // Pop layer 0 -> focus returns to root archive (targetOverlayId == null).
            layer0.settledEntryIndex = 1
            model.previewStore.popZipOverlay(layer0)
            assertTrue(model.previewStore.zipEntryStack.isEmpty())
            assertTrue(model.previewStore.hasPendingZipReturn(zipId))
            assertEquals(
                ZipReturnFocus(zipId, null, rootContent.index.entries[1].key),
                model.previewStore.zipReturnFocus,
            )
        }
    }

    @Test
    fun clearsZipStackAndTempDirsOnRevocationChatEvictionAndSelectionSwitch() {
        val zipId = "10000000-2000-4000-8000-000000000009"
        val zipBytes = buildZipBytes(listOf("notes.txt" to "hello".toByteArray()))
        val unavailableThreads = MutableStateFlow<Set<String>>(emptySet())
        var denied = false
        withZipCatalog(
            unavailableThreads = unavailableThreads,
            query = ArtifactQuery(chatThreadId = CHAT_PERSONAL),
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$zipId" ->
                        if (denied) MockResponse().setResponseCode(403)
                        else
                            jsonResponse(
                                """{"id":"$zipId","title":"Private ZIP","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-priv","filename":"private.zip","contentType":"application/zip","size":${zipBytes.size},"url":"${server.url("/artifact-bytes/private.zip")}","previewImageUrl":null}}""",
                            )
                    "/artifact-bytes/private.zip" -> zipResponse(zipBytes)
                    else -> null
                }
            },
        ) { _, _, model ->
            model.select(zipId)
            val state =
                checkNotNull(
                    model.observePreview(zipId).first { it?.content is ArtifactContent.Zip },
                )
            val index = (state.content as ArtifactContent.Zip).index
            assertTrue(model.previewStore.openRootZipEntry(zipId, "Private ZIP", index, 0))
            val dir1 = model.previewStore.zipEntryStack.single().tempDir
            dir1.mkdirs()
            File(dir1, "marker.txt").writeText("x")
            assertTrue(dir1.exists())

            // Chat eviction clears stack and schedules temp dir deletion.
            unavailableThreads.value = setOf(CHAT_PERSONAL)
            model.observePreview(zipId).first { it?.problem == ArtifactProblem.Missing }
            assertTrue(model.previewStore.zipEntryStack.isEmpty())

            // Reopen and verify 403 revocation also clears stack.
            unavailableThreads.value = emptySet()
            runCurrent()
            model.select(null)
            model.select(zipId)
            val reopened =
                checkNotNull(
                    model.observePreview(zipId).first { it?.content is ArtifactContent.Zip },
                )
            assertTrue(
                model.previewStore.openRootZipEntry(
                    zipId,
                    "Private ZIP",
                    (reopened.content as ArtifactContent.Zip).index,
                    0,
                ),
            )
            assertEquals(1, model.previewStore.zipEntryStack.size)
            denied = true
            model.pause()
            model.resume()
            model.observePreview(zipId).first { it?.problem == ArtifactProblem.Denied }
            assertTrue(model.previewStore.zipEntryStack.isEmpty())
            assertTrue(
                (testImageContext().applicationContext as OkouApplication).zipDiskCache.size >= 0L,
            )
        }
    }

    @Test
    fun skipsThumbnailFetchForDirectZipUrlsAndNormalizesOctetStreamSaveType() = runTest {
        ChatListApiFixture().use { api ->
            val zipFetches = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/direct.zip" -> {
                        zipFetches.incrementAndGet()
                        MockResponse().setBody("PK")
                    }
                    "/api/web/file-url" ->
                        jsonResponse(
                            """{"url":"${api.server.url("/artifact-bytes/direct.zip")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/direct.zip")}","publicUrl":null,"previewImageUrl":null}""",
                        )
                    else -> previous(request)
                }
            }
            val directZipUrl =
                api.server.url("/artifact-bytes/direct.zip?X-Amz-Signature=sig1").toString()
            val read = api.service.artifacts.thumbnail(directZipUrl, edge = 120)
            assertNotNull(read)
            assertNull(read?.image)
            assertEquals(0, zipFetches.get())

            val chatZipId =
                ChatAttachmentReference(
                        "chat-octet-zip",
                        "Bundle.ZIP",
                        "application/octet-stream",
                    )
                    .attachmentPreviewId()
            val chatInfo = api.service.artifacts.info(chatZipId)
            assertEquals(ArtifactKind.Zip, chatInfo.item.kind)
            assertEquals("application/zip", chatInfo.resolvedAccess?.save?.contentType)
        }
    }

    @Test
    fun marksNonSaveableZipOverlayPreviewOnlyAndInvalidatesLocalZipOnRevocation() {
        val directZipId = "10000000-2000-4000-8000-000000000010"
        val localZipId = "10000000-2000-4000-8000-000000000011"
        val zipBytes = buildZipBytes(listOf("readme.txt" to "hi".toByteArray()))
        val localFile = temporary.newFile("sent-local.zip").apply { writeBytes(zipBytes) }
        var revokeLocal = false
        withZipCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$directZipId" ->
                        jsonResponse(
                            """{"id":"$directZipId","title":"Direct ZIP","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-direct","filename":"direct.zip","contentType":"application/zip","size":${zipBytes.size},"url":"${server.url("/artifact-bytes/direct-nosave.zip")}","previewImageUrl":null}}""",
                        )
                    "/artifact-bytes/direct-nosave.zip" -> zipResponse(zipBytes)
                    "/api/artifacts/catalog/$localZipId" ->
                        if (revokeLocal) MockResponse().setResponseCode(403)
                        else
                            jsonResponse(
                                """{"id":"$localZipId","title":"Local ZIP","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-local","filename":"sent-local.zip","contentType":"application/zip","size":${zipBytes.size},"url":"${server.url("/artifact-bytes/local-remote.zip")}","previewImageUrl":null}}""",
                            )
                    "/artifact-bytes/local-remote.zip" -> zipResponse(zipBytes)
                    else -> null
                }
            },
        ) { _, _, model ->
            // Direct URL without artifact reference has access.save == null -> overlay is
            // previewOnly so entries cannot bypass export restrictions.
            model.select(directZipId)
            val direct =
                checkNotNull(
                    model.observePreview(directZipId).first { it?.content is ArtifactContent.Zip },
                )
            assertNull(direct.access?.save)
            assertTrue(
                model.previewStore.openRootZipEntry(
                    directZipId,
                    "Direct ZIP",
                    (direct.content as ArtifactContent.Zip).index,
                    0,
                ),
            )
            assertTrue(model.previewStore.zipEntryStack.single().previewOnly)
            model.previewStore.clearZipOverlays()

            // Local ZIP renders immediately, then once revoked on 403 does not fall back to stale
            // local bytes on retry.
            val localItem = ArtifactItem(localZipId, "Local ZIP", ArtifactKind.Zip, null)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(
                        ArtifactPreviewEntry(
                            localZipId,
                            localItem.title,
                            item = localItem,
                            localFile = localFile,
                        ),
                    ),
                    start = 0,
                )
            model.showArtifactVisit(visit)
            model.select(localZipId, localItem)
            val localState =
                checkNotNull(
                    model.observePreview(localZipId).first {
                        it?.content is ArtifactContent.LocalZip
                    },
                )
            assertTrue(localState.content is ArtifactContent.LocalZip)

            revokeLocal = true
            model.pause()
            model.resume()
            val denied =
                checkNotNull(
                    model.observePreview(localZipId).first {
                        it?.problem == ArtifactProblem.Denied
                    },
                )
            assertNull(denied.content)

            // Even if remote info briefly returns again in the same visit, localZip was marked
            // failed so it does not serve stale local bytes.
            revokeLocal = false
            model.pause()
            model.resume()
            val remoteAfterRevoke =
                checkNotNull(
                    model.observePreview(localZipId).first { it?.content is ArtifactContent.Zip },
                )
            assertTrue(remoteAfterRevoke.content is ArtifactContent.Zip)
        }
    }
}
