package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.browser.BrowserApi
import ai.okou.android.api.generated.browser.BrowserUserActionEmptyRequest
import ai.okou.android.api.generated.browser.BrowserUserActionFileUploadPrepareRequest
import ai.okou.android.api.isAllowedTransportUrl
import ai.okou.android.share.isAllowedSharedUri
import ai.okou.android.share.ownProviderAuthorities
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink

data class BrowserUserActionRequest(
    val token: String,
    val threadId: String,
    val callbackPrompt: String,
) : BrowserUserActionLink {
    fun matches(action: BrowserUserAction): Boolean =
        token == action.requestToken && threadId.equals(action.threadId, ignoreCase = true)

    override fun toString() = "BrowserUserActionRequest"
}

interface BrowserUserActionService {
    suspend fun read(request: BrowserUserActionRequest): BrowserUserAction

    suspend fun preflight(request: BrowserUserActionRequest): BrowserUserAction

    suspend fun apply(
        request: BrowserUserActionRequest,
        body: BrowserUserActionApplyPayload,
    ): BrowserUserAction

    suspend fun cancel(request: BrowserUserActionRequest): BrowserUserAction

    suspend fun inspectFiles(uris: List<Uri>, multiple: Boolean): List<PickedBrowserFile>

    suspend fun uploadFiles(
        request: BrowserUserActionRequest,
        key: String,
        selection: List<PickedBrowserFile>,
    )
}

class CanonicalBrowserUserActionService
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<BrowserApi>,
    private val transfers: SignedTransferClient,
    private val files: BrowserInputFileSource,
    private val allowLoopbackCleartext: Boolean = false,
) : BrowserUserActionService {
    constructor(
        transport: ApiTransport,
        transfers: SignedTransferClient,
        files: BrowserInputFileSource,
        allowLoopbackCleartext: Boolean = false,
    ) : this(
        transport,
        transport.createService<BrowserApi>(),
        transfers,
        files,
        allowLoopbackCleartext,
    )

    override suspend fun read(request: BrowserUserActionRequest): BrowserUserAction =
        verify(request, transport.read(service) { browserUserAction(it, request.token) }.toDomain())

    override suspend fun preflight(request: BrowserUserActionRequest): BrowserUserAction =
        verify(
            request,
            transport
                .write(service) {
                    preflightBrowserUserAction(it, request.token, BrowserUserActionEmptyRequest)
                }
                .toDomain(),
        )

    override suspend fun apply(
        request: BrowserUserActionRequest,
        body: BrowserUserActionApplyPayload,
    ): BrowserUserAction =
        verify(
            request,
            transport
                .write(service) { applyBrowserUserAction(it, request.token, body.toWire()) }
                .toDomain(),
        )

    override suspend fun cancel(request: BrowserUserActionRequest): BrowserUserAction =
        verify(
            request,
            transport
                .write(service) {
                    cancelBrowserUserAction(it, request.token, BrowserUserActionEmptyRequest)
                }
                .toDomain(),
        )

    override suspend fun inspectFiles(uris: List<Uri>, multiple: Boolean): List<PickedBrowserFile> =
        files.inspect(uris, multiple)

    override suspend fun uploadFiles(
        request: BrowserUserActionRequest,
        key: String,
        selection: List<PickedBrowserFile>,
    ) {
        for ((index, file) in selection.withIndex()) {
            val prepared =
                transport.write(service) {
                    prepareBrowserUserActionFileUpload(
                        it,
                        request.token,
                        BrowserUserActionFileUploadPrepareRequest(key, index.toLong(), file.size),
                    )
                }
            val url =
                prepared.uploadUrl.toHttpUrlOrNull()?.takeIf {
                    isAllowedTransportUrl(it, allowLoopbackCleartext = allowLoopbackCleartext)
                } ?: throw ApiFailure.IncompatibleResponse()
            transfers.upload(url, files.uploadBody(file), streamingBody = true)
        }
    }

    private fun verify(
        request: BrowserUserActionRequest,
        action: BrowserUserAction,
    ): BrowserUserAction {
        if (!request.matches(action)) throw BrowserActionMismatch()
        val ids = action.callbackIds
        if (
            action.fields.isEmpty() ||
                action.fields.distinctBy { it.key }.size != action.fields.size ||
                listOf(
                        ids.success.clientEventId,
                        ids.success.chatThreadSortEventId,
                        ids.cancellation.clientEventId,
                        ids.cancellation.chatThreadSortEventId,
                    )
                    .any { !isChatId(it) }
        )
            throw ApiFailure.IncompatibleResponse()
        return action
    }
}

class BrowserActionMismatch : IOException("Browser action identity did not match")

class BrowserFileRejected : IOException("Browser file could not be used")

private const val BrowserFileBufferSize = 8192

class BrowserInputFileSource(
    private val contextProvider: () -> Context,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun inspect(uris: List<Uri>, multiple: Boolean): List<PickedBrowserFile> =
        runInterruptible(dispatcher) {
            if (uris.size !in 1..(if (multiple) BrowserFileCountLimit else 1))
                throw BrowserFileRejected()
            val context = contextProvider()
            val ownAuthorities = ownProviderAuthorities(context)
            if (uris.any { !isAllowedSharedUri(context, it, ownAuthorities) })
                throw BrowserFileRejected()
            val content = context.contentResolver
            var remaining = BrowserFileByteLimit
            uris.map { uri ->
                val file = inspect(content, uri, remaining)
                remaining -= file.size
                file
            }
        }

    private fun inspect(content: ContentResolver, uri: Uri, remaining: Long): PickedBrowserFile {
        val metadata =
            try {
                content
                    .query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null,
                        null,
                        null,
                    )
                    ?.use { cursor ->
                        if (!cursor.moveToFirst()) return@use null
                        val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                        val fileName = if (name >= 0) cursor.getString(name) else null
                        val fileSize =
                            if (size >= 0 && !cursor.isNull(size)) cursor.getLong(size) else null
                        fileName?.let { it to fileSize }
                    }
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } ?: throw BrowserFileRejected()
        val (name, knownSize) = metadata
        if (!validBrowserFileName(name)) throw BrowserFileRejected()
        val size =
            knownSize?.takeIf { it >= 0 }
                ?: open(content, uri).use { countBrowserBytes(it, remaining) }
        if (size > remaining) throw BrowserFileRejected()
        val type =
            try {
                content
                    .getType(uri)
                    .orEmpty()
                    .lowercase(Locale.ROOT)
                    .takeIf { it.length <= 128 && it.all { character -> character in ' '..'~' } }
                    .orEmpty()
            } catch (_: SecurityException) {
                throw BrowserFileRejected()
            } catch (_: IllegalArgumentException) {
                throw BrowserFileRejected()
            }
        return PickedBrowserFile(uri.toString(), name, type, size)
    }

    suspend fun uploadBody(file: PickedBrowserFile): RequestBody {
        val owner = currentCoroutineContext()
        return object : RequestBody() {
            override fun contentType() = FALLBACK_BINARY_MIME_TYPE.toMediaType()

            override fun contentLength() = file.size

            override fun isOneShot() = true

            override fun writeTo(sink: BufferedSink) {
                // OkHttp runs RequestBody on its executor and expects an IO failure.
                if (!owner.isActive) throw InterruptedIOException("Browser file upload cancelled")
                val context = contextProvider()
                val uri = file.uri.toUri()
                if (!isAllowedSharedUri(context, uri)) throw BrowserFileRejected()
                open(context.contentResolver, uri).use { input ->
                    copyExactBrowserBytes(input, file.size, isActive = { owner.isActive }) {
                        bytes,
                        length ->
                        if (!owner.isActive)
                            throw InterruptedIOException("Browser file upload cancelled")
                        sink.write(bytes, 0, length)
                    }
                }
            }
        }
    }

    private fun open(content: ContentResolver, uri: Uri): InputStream =
        try {
            content.openInputStream(uri) ?: throw BrowserFileRejected()
        } catch (_: SecurityException) {
            throw BrowserFileRejected()
        } catch (_: IllegalArgumentException) {
            throw BrowserFileRejected()
        }
}

internal fun countBrowserBytes(input: InputStream, maximum: Long): Long {
    val buffer = ByteArray(BrowserFileBufferSize)
    var size = 0L
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val count =
            input.read(buffer, 0, (maximum - size + 1).coerceAtMost(buffer.size.toLong()).toInt())
        if (count < 0) return size
        size += count
        if (size > maximum) throw BrowserFileRejected()
    }
}

internal fun copyExactBrowserBytes(
    input: InputStream,
    expected: Long,
    isActive: () -> Boolean = { true },
    write: (ByteArray, Int) -> Unit,
) {
    val buffer = ByteArray(BrowserFileBufferSize)
    var remaining = expected
    while (remaining > 0) {
        if (!isActive() || Thread.currentThread().isInterrupted)
            throw InterruptedIOException("Browser file upload cancelled")
        val count = input.read(buffer, 0, remaining.coerceAtMost(buffer.size.toLong()).toInt())
        if (count < 0) throw BrowserFileRejected()
        write(buffer, count)
        remaining -= count
    }
    if (!isActive() || Thread.currentThread().isInterrupted)
        throw InterruptedIOException("Browser file upload cancelled")
    if (input.read() != -1) throw BrowserFileRejected()
}

private val safMimeType = Regex("[a-z0-9!#$&^_.+-]+/(?:[a-z0-9!#$&^_.+-]+|\\*)")

internal fun browserPickerMimeTypes(accept: String?): Array<String> {
    val types =
        accept
            .orEmpty()
            .split(',')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .flatMap { token ->
                if (!token.startsWith('.')) listOf(token)
                else {
                    // A MIME-only picker cannot represent an unknown but accepted extension.
                    val mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(token.drop(1))
                    when {
                        token == ".csv" -> listOfNotNull("text/csv", mapped)
                        mapped != null -> listOf(mapped)
                        else -> return arrayOf("*/*")
                    }
                }
            }
            .distinct()
    return if (types.isNotEmpty() && types.all { safMimeType.matches(it) }) types.toTypedArray()
    else arrayOf("*/*")
}
