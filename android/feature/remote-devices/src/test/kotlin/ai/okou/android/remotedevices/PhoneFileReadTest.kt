package ai.okou.android.remotedevices

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import java.io.EOFException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContentResolver

// Lose the grant while the provider holds the read, before it returns a positive byte count.
@Implements(ParcelFileDescriptor.AutoCloseInputStream::class)
class RevokingDocumentStream {
    @Implementation
    fun read(data: ByteArray, offset: Int, length: Int): Int {
        require(length > 0)
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val uri = resolver.persistedUriPermissions.single().uri
        resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        data[offset] = 1
        return 1
    }
}

// Robolectric backs pipes with regular files. Model an unknown size only on the
// descriptor handed to the caller, after ContentResolver wraps the provider's file.
@Implements(ContentResolver::class)
class StreamingDocumentResolver : ShadowContentResolver() {
    @RealObject private lateinit var resolver: ContentResolver
    var failure: IOException? = null
    val readStarted = CompletableDeferred<Unit>()
    val pipeClosed = CompletableDeferred<Unit>()

    @Implementation
    fun openFileDescriptor(
        uri: Uri,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor? {
        val asset = resolver.openAssetFileDescriptor(uri, mode, signal) ?: return null
        return object : ParcelFileDescriptor(asset.parcelFileDescriptor) {
            override fun close() {
                pipeClosed.complete(Unit)
                super.close()
            }

            override fun getStatSize() = -1L

            override fun canDetectErrors() = true

            override fun checkError() {
                failure?.let { throw it }
            }
        }
    }
}

// A provider that stops producing bytes until its descriptor is closed.
@Implements(ParcelFileDescriptor.AutoCloseInputStream::class)
class BlockedDocumentStream {
    @Implementation
    fun read(data: ByteArray): Int {
        require(data.isNotEmpty())
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val provider = Shadow.extract<StreamingDocumentResolver>(resolver)
        provider.readStarted.complete(Unit)
        runBlocking { provider.pipeClosed.await() }
        throw IOException("Pipe closed")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class PhoneFileReadTest : PhoneFileFixture() {
    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun largeRangeChecksAccessOnceAndStopsAtTheRequestedEnd() = runTest {
        installProvider()
        val bytes = ByteArray(512 * 1024 + 7) { (it / 997).toByte() }
        File(context.cacheDir, "note.txt").writeBytes(bytes)
        val phone = PhoneFolders({ context }, "large-range")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val read = checkNotNull(phone.session).transfer()
            val resolver = Shadow.extract<CountingDocumentResolver>(phone.resolver)
            resolver.queries = 0
            assertEquals(200, read.open("read", path).status)
            assertEquals(200, read.selectRange(1, bytes.size - 2L))
            val received = generateSequence { read.read() }.toList()
            assertEquals(1, resolver.queries)
            assertArrayEquals(
                bytes.copyOfRange(1, bytes.lastIndex),
                received.reduce(ByteArray::plus),
            )
        } finally {
            phone.deactivate()
        }
    }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun transferWalkReadsOnlyGrantedChildrenAndRejectsAmbiguousOrIncompleteListings() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "transfer-read")
        val path = "/${phone.addReadOnly(tree)}/Reports"
        phone.activate(Long.MAX_VALUE)
        try {
            val session = checkNotNull(phone.session)
            val resolver = Shadow.extract<CountingDocumentResolver>(phone.resolver)
            val read = session.transfer()
            resolver.queries = 0
            assertEquals(200, read.open("transferDownload", path).status)
            val page = read.open("transferNext").body
            assertTrue(page.getValue("done").jsonPrimitive.boolean)
            val entries = page.getValue("entries").jsonArray
            assertEquals(3, entries.size)
            assertEquals(
                "note.txt",
                entries[1].jsonObject.getValue("file").jsonArray[0].jsonPrimitive.content,
            )
            assertEquals(200, read.open("transferRead") { put("index", 0) }.status)
            assertArrayEquals("hello".encodeToByteArray(), read.read())
            assertNull(read.read())
            assertEquals(1, resolver.queries)
            read.cancel()
            assertEquals(403, session.transfer().open("transferUpload", path).status)
            duplicate = true
            val ambiguous = session.transfer()
            assertEquals(200, ambiguous.open("transferDownload", path).status)
            assertEquals(409, ambiguous.open("transferNext").status)
            duplicate = false
            loadingDirectory = "sub"
            val incomplete = session.transfer()
            assertEquals(200, incomplete.open("transferDownload", path).status)
            assertEquals(500, incomplete.open("transferNext").status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun transferReadsPreserveFullBlocksAndShortTailsAfterAnEmptyFile() = runTest {
        val bytes = ByteArray(64 * 1024 + 3) { (it / 997).toByte() }
        val ignore = File(context.cacheDir, "project.gitignore").apply { writeBytes(bytes) }
        installProvider(ignore = ignore)
        File(context.cacheDir, "note.txt").writeText("")
        val phone = PhoneFolders({ context }, "transfer-empty")
        val path = "/${phone.addReadOnly(tree)}"
        phone.activate(Long.MAX_VALUE)
        try {
            val transfer = checkNotNull(phone.session).transfer()
            assertEquals(200, transfer.open("transferDownload", path).status)
            // The unlisted length of .gitignore starts a new window after Reports/note.txt.
            assertFalse(transfer.open("transferNext").body.getValue("done").jsonPrimitive.boolean)
            assertEquals(200, transfer.open("transferRead") { put("index", 0) }.status)
            assertNull(transfer.read())
            assertTrue(transfer.open("transferNext").body.getValue("done").jsonPrimitive.boolean)
            assertEquals(200, transfer.open("transferRead") { put("index", 0) }.status)
            val chunks = generateSequence { transfer.read() }.toList()
            assertArrayEquals(bytes, chunks.reduce(ByteArray::plus))
        } finally {
            phone.deactivate()
        }
    }

    @Test
    @Config(shadows = [StreamingDocumentResolver::class])
    fun unknownLengthTransferSourceMeasuresOnePipeForComparisonAndCopy() = runTest {
        installProvider(listedSize = -1)
        val phone = PhoneFolders({ context }, "transfer-stream")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val transfer = checkNotNull(phone.session).transfer()
            assertEquals(200, transfer.open("transferDownload", path).status)
            val offer =
                transfer.open("transferNext").body.getValue("entries").jsonArray.single().jsonObject
            assertEquals(5L, offer.getValue("file").jsonArray[1].jsonArray[0].jsonPrimitive.long)
            repeat(2) {
                assertEquals(200, transfer.open("transferRead") { put("index", 0) }.status)
                assertArrayEquals("hello".encodeToByteArray(), transfer.read())
                assertNull(transfer.read())
            }
            transfer.cancel()
            val failed = checkNotNull(phone.session).transfer()
            Shadow.extract<StreamingDocumentResolver>(phone.resolver).failure =
                IOException("Pipe failed")
            assertEquals(200, failed.open("transferDownload", path).status)
            assertEquals(500, failed.open("transferNext").status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    @Config(shadows = [StreamingDocumentResolver::class, BlockedDocumentStream::class])
    fun cancellationClosesAPipeWhileTheTransferIsMeasuringIt() = runTest {
        installProvider(listedSize = -1)
        val phone = PhoneFolders({ context }, "blocked-pipe")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        val provider = Shadow.extract<StreamingDocumentResolver>(phone.resolver)
        try {
            val transfer = checkNotNull(phone.session).transfer()
            assertEquals(200, transfer.open("transferDownload", path).status)
            val scan = async(Dispatchers.IO) { transfer.open("transferNext").status }
            provider.readStarted.await()
            transfer.cancel()
            assertEquals(500, scan.await())
        } finally {
            provider.pipeClosed.complete(Unit)
            phone.deactivate()
        }
    }

    @Test
    @Config(shadows = [RevokingDocumentStream::class])
    fun systemOnlyRevocationAppliesToTheNextRequestWhenTheDescriptorStillWorks() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "revoked-read")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val read = checkNotNull(phone.session).transfer()
            assertEquals(200, read.open("read", path).status)
            assertArrayEquals(byteArrayOf(1), read.read())
            assertFalse(phone.resolver.persistedUriPermissions.any { it.isReadPermission })
            assertEquals(403, checkNotNull(phone.session).transfer().open("read", path).status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    @Config(shadows = [StreamingDocumentResolver::class])
    fun unknownLengthReadPropagatesProviderFailureAtEof() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "stream-error")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val read = checkNotNull(phone.session).transfer()
            assertEquals(200, read.open("read", path).status)
            assertArrayEquals("hello".encodeToByteArray(), read.read())
            val failure = IOException("Provider failed")
            Shadow.extract<StreamingDocumentResolver>(phone.resolver).failure = failure
            assertSame(failure, assertThrows(IOException::class.java) { read.read() })
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun knownLengthReadRejectsPrematureEofAfterAShortRead() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "truncated-file")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val read = checkNotNull(phone.session).transfer()
            assertEquals(200, read.open("read", path).status)
            File(context.cacheDir, "note.txt").writeText("he")
            assertArrayEquals("he".encodeToByteArray(), read.read())
            assertThrows(EOFException::class.java) { read.read() }
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun entriesStreamOneCompleteProviderCursorInBatchesWithoutPerFileQueries() = runTest {
        installProvider(listedSize = 0)
        val phone = PhoneFolders({ context }, "test-entries")
        val mount = phone.addReadOnly(tree)
        val path = "/$mount/Reports"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        fun listing() = session.transfer().open("entries", path).body
        try {
            documentQueries = 0
            val entries = listing()
            assertEquals(1, documentQueries)
            assertFalse(entries.toString().contains(authority))
            assertEquals(listOf("note.txt"), entries.names)
            val item = entries.getValue("entries").jsonArray.single().jsonObject
            assertEquals("$path/note.txt", item.getValue("path").jsonPrimitive.content)
            assertEquals(0, item.getValue("size").jsonPrimitive.int)
            assertEquals(0L, item.getValue("modifiedAt").jsonPrimitive.long)
            assertTrue(item.getValue("readOnly").jsonPrimitive.boolean)
            assertEquals(item, session.transfer().open("stat", "$path/note.txt").body)
            assertEquals(JsonNull, session.transfer().open("stat", path).body["modifiedAt"])
            for (op in listOf("mkdir", "remove")) {
                assertEquals(403, session.transfer().open(op, "$path/note.txt").status)
            }
            assertEquals(403, session.transfer().openWrite("$path/note.txt").status)
            assertEquals(403, session.transfer().rename("$path/note.txt", "$path/changed").status)
            duplicate = true
            // The shared Rust pager resolves duplicates across all batches.
            extraRows = 8191
            documentQueries = 0
            val transfer = session.transfer()
            var batch = transfer.open("entries", path).body
            val names = mutableListOf<String>()
            while (true) {
                names += batch.names
                if (batch["more"] == null) break
                batch = transfer.open("nextEntries").body
            }
            assertEquals(1, documentQueries)
            assertEquals(8193, names.size)
            assertEquals(listOf("note.txt", "note.txt"), names.takeLast(2))
            val ambiguous = session.transfer().open("stat", "$path/note.txt")
            assertEquals(409, ambiguous.status)
            assertEquals("ambiguous_name", ambiguous.getValue("reason").jsonPrimitive.content)
            duplicate = false
            loadingDirectory = "sub"
            assertTrue(listing().getValue("incomplete").jsonPrimitive.boolean)
            assertTrue(listing().names.isEmpty())
            loadingDirectory = null
            val reading = session.transfer()
            assertTrue(reading.open("entries", path).body.getValue("more").jsonPrimitive.boolean)
            phone.remove(mount)
            assertEquals(403, reading.open("nextEntries").status)
            assertEquals(403, session.transfer().open("stat", "$path/note.txt").status)
            assertEquals(403, session.transfer().open("entries", path).status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun cachedDirectoryChecksTheLivePathAndGrantWithoutListingItsChildren() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "entry-snapshot")
        val root = "/${phone.addReadOnly(tree)}"
        val path = "$root/Reports"
        phone.activate(Long.MAX_VALUE)
        try {
            val session = checkNotNull(phone.session)
            val first = session.transfer().open("entries", path).body
            fun cached(target: String) =
                session.transfer().open("entries", target) { put("snapshot", true) }

            loadingDirectory = "sub"
            val hit = cached(path).body
            assertEquals(first.getValue("directory"), hit.getValue("directory"))
            assertTrue(hit.names.isEmpty())
            assertFalse(hit.getValue("incomplete").jsonPrimitive.boolean)
            loadingDirectory = null
            assertEquals(400, cached("$path/note.txt").status)
            assertNotEquals(first.getValue("directory"), cached(root).body.getValue("directory"))

            extraRows = 1
            assertEquals(
                listOf("other-0", "note.txt"),
                session.transfer().open("entries", path).body.names,
            )
            onRootQuery = {
                onRootQuery = null
                phone.resolver.releasePersistableUriPermission(
                    tree,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            assertEquals(200, cached(path).status)
            assertEquals(403, cached(path).status)
        } finally {
            phone.deactivate()
        }
    }
}
