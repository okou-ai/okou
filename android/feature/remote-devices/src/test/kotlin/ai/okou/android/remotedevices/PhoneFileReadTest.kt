package ai.okou.android.remotedevices

import android.content.ContentResolver
import android.content.Intent
import android.content.UriPermission
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.test.StandardTestDispatcher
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

@Implements(ContentResolver::class)
class CountingDocumentResolver : ShadowContentResolver() {
    var queries = 0

    @Implementation
    override fun getPersistedUriPermissions(): List<UriPermission> {
        queries++
        return super.getPersistedUriPermissions()
    }
}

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

    @Implementation
    fun openFileDescriptor(
        uri: Uri,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor? {
        val asset = resolver.openAssetFileDescriptor(uri, mode, signal) ?: return null
        return object : ParcelFileDescriptor(asset.parcelFileDescriptor) {
            override fun getStatSize() = -1L

            override fun canDetectErrors() = true

            override fun checkError() {
                failure?.let { throw it }
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class PhoneFileReadTest : PhoneFileFixture() {
    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun largeRangeChecksTheGrantTwicePerBlockAndStopsAtTheRequestedEnd() = runTest {
        installProvider()
        val bytes = ByteArray(512 * 1024 + 7) { (it / 997).toByte() }
        File(context.cacheDir, "note.txt").writeBytes(bytes)
        val phone = PhoneFolders({ context }, "large-range")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val read = checkNotNull(phone.session).transfer()
            assertEquals(200, read.open("read", path).status)
            assertEquals(200, read.selectRange(1, bytes.size - 2L))
            val resolver = Shadow.extract<CountingDocumentResolver>(phone.resolver)
            resolver.queries = 0
            val received = generateSequence { read.read() }.toList()
            assertEquals(6, resolver.queries)
            assertArrayEquals(
                bytes.copyOfRange(1, bytes.lastIndex),
                received.reduce(ByteArray::plus),
            )
        } finally {
            phone.deactivate()
        }
    }

    @Test
    @Config(shadows = [RevokingDocumentStream::class])
    fun readDiscardsBytesWhenTheGrantIsLostDuringProviderIo() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "revoked-read")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val read = checkNotNull(phone.session).transfer()
            assertEquals(200, read.open("read", path).status)
            assertThrows(SecurityException::class.java) { read.read() }
            assertFalse(phone.resolver.persistedUriPermissions.any { it.isReadPermission })
        } finally {
            phone.deactivate()
        }
    }

    @Test
    @Config(shadows = [StreamingDocumentResolver::class])
    fun unknownLengthStreamDeliversIndependentChunksUntilEofDespiteAShorterListing() = runTest {
        installProvider(listedSize = 2)
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "stream.preferences_pb")
                },
            )
        val phone =
            PhoneFolders({ context }, "one", StandardTestDispatcher(testScheduler)) { store }
        val selection = phone.inspectSelection(tree, flags, null)
        phone.add(selection, true)
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        val path = "/${selection.entry.folder.mount}/Reports/note.txt"
        try {
            val read = session.transfer()
            val result = read.open("read", path)
            assertEquals(200, result.status)
            assertFalse("length" in result)
            // Make each batch available only after the previous read returns.
            val note = File(context.cacheDir, "note.txt")
            val first = read.read()
            note.appendText("!")
            val second = read.read()
            val full = ByteArray(64 * 1024) { it.toByte() }
            note.appendBytes(full)
            val third = read.read()
            note.appendText("end")
            assertArrayEquals("end".encodeToByteArray(), read.read())
            assertNull(read.read())
            assertArrayEquals("hello".encodeToByteArray(), first)
            assertArrayEquals("!".encodeToByteArray(), second)
            assertArrayEquals(full, third)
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
    fun folderListingRejectsAnInterruptedNameCheckAndFiltersDuplicatesOnRetry() = runTest {
        val directory = DocumentsContract.Document.MIME_TYPE_DIR
        installProvider(
            siblings = listOf("note.txt" to directory, "Work" to directory),
            siblingParent = "sub",
        )
        val phone = PhoneFolders({ context }, "list-retry")
        val path = "/${phone.addReadOnly(tree)}/Reports"
        phone.activate(Long.MAX_VALUE)
        try {
            val session = checkNotNull(phone.session)
            val normalCursor = childCursor
            childCursor = { parent, columns ->
                object : MatrixCursor(columns) {
                    override fun onMove(oldPosition: Int, newPosition: Int): Boolean {
                        // Fail only when revisiting the file named note.txt in the first row.
                        if (parent == "sub" && oldPosition > 0 && newPosition == 0) return false
                        return super.onMove(oldPosition, newPosition)
                    }
                }
            }
            assertEquals(500, session.transfer().open("list", path).status)

            childCursor = normalCursor
            val retry = session.transfer().open("list", path)
            assertEquals(200, retry.status)
            val folders = retry.body.getValue("directories").jsonArray
            assertEquals("Work", folders.single().jsonPrimitive.content)
            assertTrue(retry.body.getValue("truncated").jsonPrimitive.boolean)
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
    fun unstampedLocalSnapshotDetectsDirectoryReplacementAtTheSameUri() = runTest {
        val root = context.cacheDir.resolve("coarse").apply { mkdir() }
        root.resolve("a").writeText("a")
        root.resolve("b").writeText("b")
        installProvider(localRoot = root)
        var identity = 1L to 2L
        val phone =
            PhoneFolders(
                { context },
                "entry-identity",
                pinDirectory = { _, _, _ ->
                    PhoneDirectory(root, identity, AutoCloseable {}, { root.path }) { _, _, _ ->
                        error("Unexpected move")
                    }
                },
            )
        val uri = DocumentsContract.buildTreeDocumentUri(localAuthority, "r")
        val path = "/${phone.addReadOnly(uri)}"
        phone.activate(Long.MAX_VALUE)
        try {
            val session = checkNotNull(phone.session)
            fun key(snapshot: Boolean) =
                session
                    .transfer()
                    .open("entries", path) { put("snapshot", snapshot) }
                    .body
                    .getValue("directory")

            val original = key(false)
            assertEquals(original, key(true))
            identity = 1L to 3L
            assertNotEquals(original, key(true))
            assertEquals(key(false), key(true))
            identity = 2L to 2L
            assertNotEquals(original, key(false))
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
            assertEquals(403, cached(path).status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun aReadOnlyDescriptorCanSeekBeyondTwoGiBWithoutReadingThePrefix() = runTest {
        installProvider()
        val offset = (1L shl 31) + 37
        val note = File(context.cacheDir, "note.txt")
        RandomAccessFile(note, "rw").use {
            it.seek(offset)
            it.writeBytes("tail")
        }
        val phone = PhoneFolders({ context }, "test-large-range")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        val read = checkNotNull(phone.session).transfer()
        try {
            assertEquals(200, read.open("read", path).status)
            assertEquals(200, read.selectRange(offset, 3))
            assertEquals("tai", checkNotNull(read.read()).decodeToString())
            assertNull(read.read())
        } finally {
            read.cancel()
            phone.deactivate()
        }
    }
}
