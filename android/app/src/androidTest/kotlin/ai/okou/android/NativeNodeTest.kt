package ai.okou.android

import ai.okou.android.remotedevices.NodeProbe
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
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
    fun transferCommitVerifiesUnchangedFilesAndPublishesNewEntriesViaSaf() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "transfer").toFile()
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
                NodeProbe.publishTransfer(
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
            val after = Os.stat(note.path)
            assertEquals(inode, after.st_ino)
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

// ContentResolver.wrap keeps the test grant local to this call without requiring MANAGE_DOCUMENTS.
private class LocalTree(private val root: File) : ContentProvider() {
    override fun onCreate() = true

    private fun resolve(documentId: String): File {
        val rel = documentId.removePrefix("root").removePrefix("/")
        return if (rel.isEmpty()) root else root.resolve(rel)
    }

    private fun MatrixCursor.addFile(id: String, file: File) {
        val dir = file.isDirectory
        val flags =
            if (dir) Document.FLAG_DIR_SUPPORTS_CREATE or Document.FLAG_SUPPORTS_DELETE
            else
                Document.FLAG_SUPPORTS_WRITE or
                    Document.FLAG_SUPPORTS_RENAME or
                    Document.FLAG_SUPPORTS_DELETE
        newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id)
            .add(Document.COLUMN_DISPLAY_NAME, if (id == "root") "Root" else file.name)
            .add(Document.COLUMN_MIME_TYPE, if (dir) Document.MIME_TYPE_DIR else "text/plain")
            .add(Document.COLUMN_FLAGS, flags)
            .add(Document.COLUMN_SIZE, if (dir) null else file.length())
            .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ) =
        MatrixCursor(requireNotNull(projection)).apply {
            val id = DocumentsContract.getDocumentId(uri)
            val file = resolve(id)
            if (uri.lastPathSegment == "children") {
                if (!file.isDirectory) return@apply
                for (child in checkNotNull(file.listFiles())) {
                    addFile("$id/${child.name}", child)
                }
            } else if (file.exists()) {
                addFile(id, file)
            }
        }

    @Suppress("DEPRECATION")
    private fun Bundle.parcelUri(key: String): Uri = requireNotNull(getParcelable(key))

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val input = requireNotNull(extras)
        return when (method) {
            "android:isChildDocument" -> {
                val parentId = DocumentsContract.getDocumentId(input.parcelUri("uri"))
                val childId =
                    DocumentsContract.getDocumentId(
                        input.parcelUri("android.content.extra.TARGET_URI"),
                    )
                Bundle().apply { putBoolean("result", childId.startsWith("$parentId/")) }
            }
            "android:createDocument" -> {
                val parentUri = input.parcelUri("uri")
                val parentId = DocumentsContract.getDocumentId(parentUri)
                val mimeType = requireNotNull(input.getString(Document.COLUMN_MIME_TYPE))
                val displayName = requireNotNull(input.getString(Document.COLUMN_DISPLAY_NAME))
                val created = resolve(parentId).resolve(displayName)
                if (mimeType == Document.MIME_TYPE_DIR) {
                    if (!created.mkdir()) throw IllegalStateException("Cannot create dir")
                } else {
                    if (!created.createNewFile()) throw IllegalStateException("Cannot create file")
                }
                val createdUri =
                    DocumentsContract.buildDocumentUriUsingTree(parentUri, "$parentId/$displayName")
                Bundle().apply { putParcelable("uri", createdUri) }
            }
            "android:deleteDocument" -> {
                val targetId = DocumentsContract.getDocumentId(input.parcelUri("uri"))
                if (!resolve(targetId).deleteRecursively())
                    throw IllegalStateException("Cannot delete")
                Bundle()
            }
            else -> throw UnsupportedOperationException(method)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val id = DocumentsContract.getDocumentId(uri)
        val file = resolve(id)
        if (!file.exists() || file.isDirectory) throw FileNotFoundException(id)
        val pfdMode =
            when (mode) {
                "r" -> ParcelFileDescriptor.MODE_READ_ONLY
                "wt" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
                "rw" -> ParcelFileDescriptor.MODE_READ_WRITE
                else -> throw IllegalArgumentException(mode)
            }
        return ParcelFileDescriptor.open(file, pfdMode)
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
