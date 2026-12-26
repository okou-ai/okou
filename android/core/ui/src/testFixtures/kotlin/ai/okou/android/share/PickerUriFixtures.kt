package ai.okou.android.share

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Process
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver

/** Any metadata or stream access fails the test, even if the consumer handles read errors. */
fun rejectedPickerUris(context: Context): List<Uri> {
    val sameUid =
        ProviderInfo().apply {
            name = "com.other.InternalProvider"
            authority = "com.other.internal"
            packageName = "com.other"
            applicationInfo = ApplicationInfo().apply { uid = Process.myUid() }
        }
    shadowOf(context.packageManager).addOrUpdateProvider(sameUid)
    val uris =
        listOf(
            Uri.fromFile(context.filesDir.resolve("private.png")),
            Uri.parse("content://${context.packageName}.chat-attachments/private.png"),
            Uri.parse("content://10@${context.packageName}.artifact-shares/private.png"),
            Uri.parse("content://${sameUid.authority}/private.png"),
        )
    val resolver = shadowOf(context.contentResolver)
    for (uri in uris) {
        uri.authority?.let { ShadowContentResolver.registerProviderInternal(it, PrivateProvider()) }
        resolver.registerInputStreamSupplier(uri) { throw AssertionError("Opened $uri") }
    }
    return uris
}

private class PrivateProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String = throw AssertionError("Probed $uri")

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor = throw AssertionError("Queried $uri")

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}
