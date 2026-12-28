package ai.okou.android.api

import ai.okou.android.api.generated.AbortChatMultipartUploadRequest
import ai.okou.android.api.generated.CanonicalTrue
import ai.okou.android.api.generated.CompleteChatMultipartUploadRequest
import ai.okou.android.api.generated.CompleteChatUploadRequest
import ai.okou.android.api.generated.PrepareChatUploadRequest
import ai.okou.android.api.generated.PrepareChatUploadResultVariant1
import ai.okou.android.api.generated.PrepareChatUploadResultVariant2
import ai.okou.android.chat.ChatAttachmentReference
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.ProtocolException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody
import okio.BufferedSink

private const val MultipartThresholdBytes = 5L * 1024 * 1024
private const val MaxMultipartConcurrency = 4
private const val MaxTransferProgressPercent = 99
private val uploadTransferRetryDelays = listOf(500L, 1_000L, 1_500L, 2_500L)

// Reserve the final transfer attempt for a new upload, after the old workers drain.
private class RestartUpload(val delayMillis: Long, cause: IOException) : Exception(cause)

private class StagedAttachmentReadException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Uploads a staged chat attachment through prepare, storage transfer, and completion.
 *
 * The caller owns the staged file and keeps it immutable until the upload finishes. [progress]
 * reports `0..99` during byte transfer and `100` only after all storage PUTs succeed and server
 * completion begins.
 */
suspend fun uploadChatAttachment(
    api: ApiClient,
    transfers: SignedTransferClient,
    file: File,
    name: String,
    contentType: String,
    size: Long,
    requirePrivateArtifact: Boolean = false,
    progress: (Int) -> Unit,
): ChatAttachmentReference {
    require(size in 0..MaxChatAttachmentBytes)
    val request =
        PrepareChatUploadRequest(
            filename = name,
            contentType = contentType,
            size = size,
            requirePrivateArtifact = true.takeIf { requirePrivateArtifact },
            multipart = CanonicalTrue.takeIf { size >= MultipartThresholdBytes },
        )
    return try {
        uploadPreparedFile(api, transfers, file, request, restart = false, progress)
    } catch (restart: RestartUpload) {
        delay(restart.delayMillis)
        uploadPreparedFile(api, transfers, file, request, restart = true, progress)
    }
}

private suspend fun uploadPreparedFile(
    api: ApiClient,
    transfers: SignedTransferClient,
    file: File,
    request: PrepareChatUploadRequest,
    restart: Boolean,
    progress: (Int) -> Unit,
): ChatAttachmentReference {
    currentCoroutineContext().ensureActive()
    val size = request.size
    progress(0)
    return when (val prepared = retryUploadApi { api.write { prepareChatUpload(it, request) } }) {
        is PrepareChatUploadResultVariant1 -> {
            val uploadUrl =
                prepared.uploadUrl.toHttpUrlOrNull() ?: throw ApiFailure.IncompatibleResponse()
            val headers = mapOf("Content-Type" to prepared.contentType) + prepared.uploadHeaders
            val tracker = UploadProgressTracker(size, partCount = 1, onProgress = progress)
            retryUploadTransfer(restart) {
                transfers.upload(
                    uploadUrl,
                    file.uploadBody(0, size) { written -> tracker.reportPartBytes(0, written) },
                    headers,
                )
            }
            progress(100)
            val confirmed = retryUploadApi {
                api.write {
                    completeChatUpload(
                        it,
                        CompleteChatUploadRequest(prepared.id, prepared.contentType),
                    )
                }
            }
            if (confirmed.id != prepared.id || confirmed.size != size.toDouble()) {
                throw ApiFailure.IncompatibleResponse()
            }
            ChatAttachmentReference(
                confirmed.id,
                confirmed.filename,
                confirmed.contentType,
                size,
                confirmed.url,
            )
        }
        is PrepareChatUploadResultVariant2 -> {
            val multipart = prepared.multipart
            var partsUploaded = false
            try {
                val parts = multipart.parts.sortedBy { it.partNumber }
                if (
                    multipart.partSize !in 1..MaxChatAttachmentBytes ||
                        size == 0L ||
                        parts.size.toLong() != 1 + (size - 1) / multipart.partSize ||
                        parts.withIndex().any { (index, part) -> part.partNumber != index + 1L }
                ) {
                    throw ApiFailure.IncompatibleResponse()
                }
                val partUrls = parts.map { part ->
                    part.uploadUrl.toHttpUrlOrNull() ?: throw ApiFailure.IncompatibleResponse()
                }
                val headers = mapOf("Content-Type" to prepared.contentType)
                val tracker =
                    UploadProgressTracker(size, partCount = parts.size, onProgress = progress)
                val slots = Semaphore(MaxMultipartConcurrency)
                coroutineScope {
                    for ((index, uploadUrl) in partUrls.withIndex()) {
                        val offset = index * multipart.partSize
                        val length = minOf(multipart.partSize, size - offset)
                        launch {
                            slots.withPermit {
                                retryUploadTransfer(restart) {
                                    transfers.upload(
                                        uploadUrl,
                                        file.uploadBody(offset, length) { written ->
                                            tracker.reportPartBytes(index, written)
                                        },
                                        headers,
                                    )
                                }
                            }
                        }
                    }
                }
                partsUploaded = true
                progress(100)
                val confirmed = retryUploadApi {
                    api.write {
                        completeChatMultipartUpload(
                            it,
                            CompleteChatMultipartUploadRequest(
                                prepared.id,
                                prepared.filename,
                                multipart.uploadId,
                                parts.size.toLong(),
                            ),
                        )
                    }
                }
                if (confirmed.id != prepared.id) throw ApiFailure.IncompatibleResponse()
                ChatAttachmentReference(
                    confirmed.id,
                    prepared.filename,
                    prepared.contentType,
                    size,
                    confirmed.url,
                )
            } finally {
                // Once completion is attempted the server may already own the confirmed object.
                if (!partsUploaded) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        withTimeoutOrNull(5.seconds) {
                            try {
                                api.write {
                                    abortChatMultipartUpload(
                                        it,
                                        AbortChatMultipartUploadRequest(
                                            prepared.id,
                                            prepared.filename,
                                            multipart.uploadId,
                                        ),
                                    )
                                }
                            } catch (_: ApiFailure) {
                                // Storage expires an incomplete multipart upload.
                            }
                        }
                    }
                }
            }
        }
    }
}

private class UploadProgressTracker(
    private val totalBytes: Long,
    partCount: Int,
    private val onProgress: (Int) -> Unit,
) {
    private val lock = Any()
    private val partBytes = LongArray(partCount)
    private var highestPercent = 0

    fun reportPartBytes(partIndex: Int, written: Long) {
        synchronized(lock) {
            if (written <= partBytes[partIndex]) return
            partBytes[partIndex] = written
            if (totalBytes <= 0L) return
            val totalWritten = partBytes.sum().coerceAtMost(totalBytes)
            val nextPercent =
                ((totalWritten * MaxTransferProgressPercent) / totalBytes)
                    .toInt()
                    .coerceIn(0, MaxTransferProgressPercent)
            if (nextPercent > highestPercent) {
                highestPercent = nextPercent
                onProgress(nextPercent)
            }
        }
    }
}

private suspend fun <T> retryUploadApi(call: suspend () -> T): T {
    var retries = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            return call()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            val wait = error.uploadApiRetryDelayMillis(retries++) ?: throw error
            delay(wait)
        }
    }
}

private fun ApiFailure.uploadApiRetryDelayMillis(retries: Int): Long? =
    if (this is ApiFailure.Http && status == 425) boundedRetryDelayMillis(retries, this)
    else boundedApiRetryDelayMillis(retries)

private suspend fun retryUploadTransfer(restart: Boolean, upload: suspend () -> Unit) {
    var retries = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            upload()
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            if (restart) throw error
            val wait = error.uploadTransferRetryDelayMillis(retries++) ?: throw error
            if (retries == uploadTransferRetryDelays.size) throw RestartUpload(wait, error)
            delay(wait)
        }
    }
}

private fun IOException.uploadTransferRetryDelayMillis(retries: Int): Long? {
    if (!isRetryableUploadTransferFailure()) return null
    val defaultDelay = uploadTransferRetryDelays.getOrNull(retries) ?: return null
    return retryAfterDelayMillis(retryAfterSeconds()) ?: defaultDelay
}

private fun IOException.isRetryableUploadTransferFailure(): Boolean =
    when (this) {
        is SignedTransferHttpException -> isTransientHttpStatus(status) || status == 425
        is ResponseLimitExceeded,
        is StagedAttachmentReadException,
        is ProtocolException,
        is SSLPeerUnverifiedException -> false
        is SSLHandshakeException -> !hasCertificateExceptionCause()
        else -> true
    }

private fun Throwable.hasCertificateExceptionCause(): Boolean {
    var current = cause
    var depth = 0
    while (current != null && depth < 16) {
        if (current is CertificateException) return true
        current = current.cause
        depth++
    }
    return false
}

private suspend fun File.uploadBody(
    offset: Long,
    length: Long,
    progress: (Long) -> Unit,
): RequestBody {
    val context = currentCoroutineContext()
    return object : RequestBody() {
        override fun contentType() = null

        override fun contentLength() = length

        // Only the attachment retry policy may replay these bytes, with a new body per PUT.
        override fun isOneShot() = true

        override fun writeTo(sink: BufferedSink) {
            val input =
                try {
                    RandomAccessFile(this@uploadBody, "r")
                } catch (error: IOException) {
                    throw StagedAttachmentReadException(
                        "Chat attachment staging cannot be read",
                        error,
                    )
                }
            input.use { file ->
                try {
                    file.seek(offset)
                } catch (error: IOException) {
                    throw StagedAttachmentReadException(
                        "Chat attachment staging cannot be read",
                        error,
                    )
                }
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var written = 0L
                while (written < length) {
                    // OkHttp runs RequestBody on its executor and expects an IO failure.
                    if (!context.isActive) {
                        throw InterruptedIOException("Attachment upload cancelled")
                    }
                    val count =
                        try {
                            file.read(
                                buffer,
                                0,
                                minOf(buffer.size.toLong(), length - written).toInt(),
                            )
                        } catch (error: IOException) {
                            throw StagedAttachmentReadException(
                                "Chat attachment staging cannot be read",
                                error,
                            )
                        }
                    if (count < 0) {
                        throw StagedAttachmentReadException("Chat attachment staging ended early")
                    }
                    sink.write(buffer, 0, count)
                    written += count
                    progress(written)
                }
            }
        }
    }
}
