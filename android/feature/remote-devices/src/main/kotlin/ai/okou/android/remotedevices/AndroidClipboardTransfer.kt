package ai.okou.android.remotedevices

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.view.View
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class DesktopClipboardFileProvider : FileProvider()

internal fun ClipData.singleClipboardItem(): ClipData.Item {
    require(itemCount == 1)
    require(description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") != true)
    return getItemAt(0).also { require(it.intent == null) }
}

/**
 * One explicit action from the focused clipboard sheet. File IO stays on the session dispatcher.
 */
internal class AndroidClipboardTransfer(
    private val view: View,
    private val active: () -> Boolean,
) : PhoneClipboard {
    private val context = view.context.applicationContext
    private val resolver = context.contentResolver
    private val authority = context.packageName + ".desktop-clipboard"

    private suspend fun <T> clipboard(block: (ClipboardManager) -> T) =
        withContext(Dispatchers.Main.immediate) {
            ensureActive()
            check(active() && view.hasWindowFocus())
            block(checkNotNull(context.getSystemService(ClipboardManager::class.java)))
        }

    override suspend fun send(stream: ComputerStream) {
        val item = clipboard { checkNotNull(it.primaryClip).singleClipboardItem() }
        val uri = item.uri
        if (uri == null) {
            check(active())
            stream.sendClipboardText(requireNotNull(item.text).toString())
            return
        }
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val source = requireNotNull(uri.authority).substringAfterLast('@')
        require(source == authority || !source.startsWith(context.packageName + "."))
        val (name, size) = fileDetails(uri)
        val png = resolver.getType(uri) == "image/png"
        val encoded = clipboardName(name)
        require(size in 0L..(if (png) PngLimit else FileLimit).toLong())
        checkNotNull(resolver.openInputStream(uri)).use { input ->
            check(active())
            var left = size.toInt()
            if (png) {
                require(left >= PngMagic.size)
                val signature = ByteArray(PngMagic.size)
                java.io.DataInputStream(input).readFully(signature)
                require(signature.contentEquals(PngMagic))
                check(active())
                stream.clipboardHeader(2, left)
                stream.write(signature)
                left -= signature.size
            } else {
                stream.clipboardHeader(5, left + encoded.size + 1)
                stream.write(byteArrayOf(encoded.size.toByte()) + encoded)
            }
            val buffer = ByteArray(ClipboardBlock)
            while (left > 0) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer, 0, minOf(left, buffer.size))
                require(count > 0 && active())
                stream.write(if (count == buffer.size) buffer else buffer.copyOf(count))
                left -= count
            }
        }
    }

    private fun fileDetails(uri: Uri): Pair<String, Long> {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return checkNotNull(resolver.query(uri, columns, null, null, null)).use { cursor ->
            require(cursor.moveToFirst())
            val index = cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)
            require(!cursor.isNull(index))
            val name = cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            requireNotNull(name) to cursor.getLong(index)
        }
    }

    override suspend fun receive(offer: ClipboardOffer, stream: ComputerStream) {
        if (offer is ClipboardOffer.Text) {
            clipboard { it.setPrimaryClip(ClipData.newPlainText(null, offer.value)) }
            return
        }
        val name = if (offer is ClipboardOffer.File) offer.name else "clipboard.png"
        val directory = File(context.cacheDir, "desktop-clipboard")
        check(directory.isDirectory || directory.mkdirs())
        val suffix =
            name.substringAfterLast('.', "").takeIf {
                it.length in 1..12 && it.all(Char::isLetterOrDigit)
            } ?: "bin"
        // Never resolve a remote basename as a local path. Only its display label is shared.
        val file = File.createTempFile("clip-", "." + suffix, directory)
        var committed = false
        try {
            file.outputStream().use { output ->
                if (offer is ClipboardOffer.Image) output.write(offer.png)
                else {
                    var left = (offer as ClipboardOffer.File).size
                    while (left > 0) {
                        currentCoroutineContext().ensureActive()
                        check(active())
                        val chunk = stream.read(minOf(left, ClipboardBlock))
                        output.write(chunk)
                        left -= chunk.size
                    }
                }
            }
            val uri = FileProvider.getUriForFile(context, authority, file, name)
            val data = ClipData.newUri(resolver, name, uri)
            clipboard {
                it.setPrimaryClip(data)
                committed = true
            }
            directory
                .listFiles()
                ?.filter { it != file && it.lastModified() < file.lastModified() }
                ?.forEach { it.delete() }
        } finally {
            if (!committed) file.delete()
        }
    }
}
