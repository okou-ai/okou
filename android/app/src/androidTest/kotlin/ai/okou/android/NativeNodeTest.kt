package ai.okou.android

import ai.okou.android.remotedevices.NodeProbe
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeNodeTest {
    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun treeCommitChecksTheVersionBeforeTouchingAndPublishing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "tree").toFile()
        try {
            val storageAuthority = "com.android.externalstorage.documents"
            val provider = LocalTree(root)
            provider.attachInfo(context, ProviderInfo().apply { authority = storageAuthority })
            val resolver = ContentResolver.wrap(provider)
            val uri = DocumentsContract.buildTreeDocumentUri(storageAuthority, "root")
            val note = root.resolve("note")
            val copy = root.resolve("new/copy")
            val entries =
                """[
                    {"directory":["",[0,0,0,493]]},
                    {"file":["note",[4,1725000123,123456789,420]]},
                    {"directory":["new",[0,0,0,493]]},
                    {"file":["copy",[3,1725000123,0,420]]},"leave","leave"
                ]"""
            val commit = """{"skips":[],"touches":[0],"copies":[[1,3,null]],"last":true}"""
            fun publish(beforeCommit: () -> Unit) =
                NodeProbe.publishTree(
                    context,
                    resolver,
                    uri,
                    entries,
                    "new".encodeToByteArray(),
                    commit,
                    beforeCommit,
                )

            note.writeText("same")
            assertEquals(412, publish { note.writeText("concurrent") })
            assertEquals("concurrent", note.readText())
            assertFalse(copy.exists())

            note.writeText("same")
            val inode = Os.stat(note.path).st_ino
            assertEquals(200, publish {})
            val touched = Os.stat(note.path)
            assertEquals(inode, touched.st_ino)
            assertEquals(1725000123L, touched.st_mtim.tv_sec)
            assertEquals(123456789L, touched.st_mtim.tv_nsec)
            assertEquals("same", note.readText())
            assertEquals("new", copy.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun viewerCancellationAndHostRestartKeepTheNativeTransportUsable() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withTimeout(60_000) {
            repeat(2) { assertEquals("protocol_error", NodeProbe.roundTrip(context)) }
        }
    }
}

// ContentResolver.wrap keeps the test grant local to this call. Only the opaque
// IDs and listings are simulated. The descriptor refers to the app's real cache.
private class LocalTree(private val root: File) : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        assertEquals("root", DocumentsContract.getDocumentId(uri))
        return ParcelFileDescriptor.open(root, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ) =
        MatrixCursor(requireNotNull(projection)).apply {
            if (uri.lastPathSegment == "children") {
                newRow()
                    .add(Document.COLUMN_DOCUMENT_ID, "file-id")
                    .add(Document.COLUMN_DISPLAY_NAME, "note")
                    .add(Document.COLUMN_MIME_TYPE, "text/plain")
                    .add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_WRITE)
            } else {
                newRow()
                    .add(Document.COLUMN_DOCUMENT_ID, "root")
                    .add(Document.COLUMN_DISPLAY_NAME, "Root")
                    .add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                    .add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE)
            }
        }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}
