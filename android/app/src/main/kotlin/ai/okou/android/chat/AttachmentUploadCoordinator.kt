package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.auth.WorkspaceIdentity
import android.net.Uri
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Owns staged files and upload work for one shared workspace composer. */
internal class AttachmentUploadCoordinator(
    private val store: ComposerJournalStore,
    private val identity: WorkspaceIdentity,
    private val state: StateFlow<ComposerState>,
    private val localScope: CoroutineScope,
    private val uploadConnection: () -> ChatComposerOwner.Connection?,
    private val retainLocalWork: (Job) -> Unit,
    private val releaseLocalWork: (Job) -> Unit,
    private val updateAttachment:
        (
            ChatComposerOwner.Connection?,
            String,
            (DraftChatAttachment) -> DraftChatAttachment,
        ) -> DraftChatAttachment?,
    private val setProgress: (String, Int?) -> Unit,
    private val report: (ChatComposerOwner.Connection, Exception) -> Unit,
) {
    private class Work(val connection: ChatComposerOwner.Connection?, val job: Job)

    private val jobs = mutableMapOf<String, Work>()
    private val activeRetainers = mutableMapOf<String, Any>()
    private val slots = Semaphore(2)

    fun file(key: String): File =
        store.attachmentDirectory(identity).resolve(UUID.fromString(key).toString())

    fun retire(connection: ChatComposerOwner.Connection): List<Job> =
        jobs.values.filter { it.connection === connection }.map { it.job }.onEach { it.cancel() }

    fun resumeAfter(connection: ChatComposerOwner.Connection, retired: List<Job>) {
        if (retired.isEmpty()) return
        connection.scope.launch {
            retired.forEach { it.join() }
            resume(connection)
        }
    }

    fun retry(connection: ChatComposerOwner.Connection, attachment: DraftChatAttachment) {
        val key = attachment.key
        if (!connection.canUseRemote() || key in jobs) return
        if (attachment.failure != AttachmentFailure.UploadFailed) return
        val reset = updateAttachment(connection, key) { it.copy(failure = null) } ?: return
        start(connection, reset)
    }

    fun discard(key: String) {
        val work = jobs.remove(key)?.job
        work?.cancel()
        setProgress(key, null)
        localScope.launch {
            work?.join()
            withContext(Dispatchers.IO) { file(key).delete() }
        }
    }

    fun resume(connection: ChatComposerOwner.Connection) {
        if (!connection.canUseRemote()) return
        state.value.journal?.drafts?.values?.forEach { draft ->
            draft.attachments.forEach { start(connection, it) }
        }
    }

    fun stage(
        attachment: DraftChatAttachment,
        source: Uri,
        permissionRetainer: Any? = null,
        sniffStagedImage: Boolean = false,
    ) =
        stage(attachment, permissionRetainer, sniffStagedImage) { file ->
            store.contentResolver.stageChatAttachment(source, file)
        }

    fun stageVoice(attachment: DraftChatAttachment, wav: ByteArray) =
        stage(attachment, null, false) { file -> stageChatAttachment(file) { wav.inputStream() } }

    private fun stage(
        attachment: DraftChatAttachment,
        permissionRetainer: Any?,
        sniffStagedImage: Boolean,
        copy: suspend (File) -> Long,
    ) {
        val key = attachment.key
        if (attachment.reference != null || attachment.failure != null || key in jobs) return
        val job =
            localScope.launch(start = CoroutineStart.LAZY) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                fun active() = jobs[key]?.job === self
                // Keep platform URI grant objects (such as IME InputContentInfo) strongly
                // reachable until the bounded local copy completes.
                if (permissionRetainer != null) activeRetainers[key] = permissionRetainer
                try {
                    var stagedForUpload: DraftChatAttachment? = null
                    try {
                        val file = file(key)
                        if (!active()) return@launch
                        val size =
                            try {
                                copy(file)
                            } finally {
                                activeRetainers.remove(key)
                            }
                        if (size > MaxChatAttachmentBytes) throw AttachmentTooLarge()
                        if (!active()) return@launch
                        val finalized =
                            withContext(Dispatchers.IO) {
                                finalizeStagedAttachment(attachment, file, size, sniffStagedImage)
                            }
                        if (!active()) return@launch
                        stagedForUpload =
                            updateAttachment(null, key) {
                                it.copy(
                                    staged = true,
                                    size = finalized.size,
                                    contentType = finalized.contentType,
                                    filename = finalized.filename,
                                )
                            }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (active()) {
                            val _ =
                                updateAttachment(null, key) {
                                    it.copy(
                                        failure =
                                            when (error) {
                                                is AttachmentTooLarge -> AttachmentFailure.TooLarge
                                                is AttachmentSourceUnavailable ->
                                                    AttachmentFailure.SourceUnavailable
                                                else -> AttachmentFailure.UploadFailed
                                            },
                                    )
                                }
                            uploadConnection()?.let { report(it, error) }
                        }
                    } finally {
                        activeRetainers.remove(key)
                        if (jobs[key]?.job === self) {
                            jobs.remove(key)
                        }
                    }
                    val ready = stagedForUpload ?: return@launch
                    uploadConnection()?.let { start(it, ready) }
                } finally {
                    releaseLocalWork(self)
                }
            }
        jobs[key] = Work(null, job)
        retainLocalWork(job)
        job.start()
    }

    fun start(
        connection: ChatComposerOwner.Connection,
        attachment: DraftChatAttachment,
        source: Uri? = null,
        permissionRetainer: Any? = null,
        sniffStagedImage: Boolean = false,
    ) {
        if (source != null) {
            stage(attachment, source, permissionRetainer, sniffStagedImage)
            return
        }
        val service = connection.service.attachmentService ?: return
        val key = attachment.key
        if (attachment.reference != null || attachment.failure != null || key in jobs) return
        val job =
            connection.scope.launch(start = CoroutineStart.LAZY) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                fun current() = jobs[key]?.job === self && connection.current()
                try {
                    val file = file(key)
                    if (!current()) return@launch
                    val size =
                        withContext(Dispatchers.IO) {
                            if (!file.isFile) throw AttachmentSourceUnavailable()
                            file.length()
                        }
                    if (size > MaxChatAttachmentBytes) throw AttachmentTooLarge()
                    if (!current()) return@launch
                    val staged =
                        if (attachment.staged && attachment.size == size) attachment
                        else {
                            val finalized =
                                withContext(Dispatchers.IO) {
                                    finalizeStagedAttachment(attachment, file, size)
                                }
                            if (!current()) return@launch
                            updateAttachment(connection, key) {
                                it.copy(
                                    staged = true,
                                    size = finalized.size,
                                    contentType = finalized.contentType,
                                    filename = finalized.filename,
                                )
                            } ?: return@launch
                        }
                    val progress = MutableStateFlow<Int?>(null)
                    val observer = launch {
                        progress.collect { if (current()) setProgress(key, it) }
                    }
                    try {
                        var failures = 0
                        while (current()) {
                            try {
                                val reference = slots.withPermit {
                                    if (!current()) return@launch
                                    progress.value = 0
                                    service.uploadChatAttachment(file, staged) { bytes ->
                                        progress.value =
                                            if (size == 0L) 100
                                            else ((bytes.coerceIn(0, size) * 100) / size).toInt()
                                    }
                                }
                                if (current()) {
                                    val _ =
                                        updateAttachment(connection, key) {
                                            it.copy(
                                                reference =
                                                    if (staged.voice) voiceReference(reference.id)
                                                    else reference,
                                            )
                                        }
                                }
                                break
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                val wait = uploadRetryDelay(error, failures) ?: throw error
                                failures++
                                progress.value = null
                                delay(wait)
                            }
                        }
                    } finally {
                        observer.cancel()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (current()) {
                        val _ =
                            updateAttachment(connection, key) {
                                it.copy(
                                    failure =
                                        when (error) {
                                            is AttachmentTooLarge -> AttachmentFailure.TooLarge
                                            is AttachmentSourceUnavailable ->
                                                AttachmentFailure.SourceUnavailable
                                            else -> AttachmentFailure.UploadFailed
                                        },
                                )
                            }
                        report(connection, error)
                    }
                } finally {
                    if (jobs[key]?.job === self) {
                        jobs.remove(key)
                        setProgress(key, null)
                    }
                }
            }
        jobs[key] = Work(connection, job)
        job.start()
    }

    private fun uploadRetryDelay(error: Exception, retries: Int): Long? {
        val status =
            when (error) {
                is ApiFailure.Http -> error.status
                is SignedTransferHttpException -> error.status
                else -> null
            }
        // This upload can be repeated if the server refuses to process it as too early.
        if (status == 425) return boundedRetryDelayMillis(retries, error)
        return when (error) {
            is SignedTransferHttpException -> error.boundedTransportRetryDelayMillis(retries)
            is InterruptedIOException,
            is SocketException,
            is UnknownHostException -> boundedRetryDelayMillis(retries, error)
            else -> error.boundedApiRetryDelayMillis(retries)
        }
    }
}
