package ai.okou.android.chat

import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import android.net.Uri
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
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
    private val workspaceKey = identity.workspaceStorageKey()
    private val jobs = store.attachmentJobs
    private val activeRetainers = mutableMapOf<String, Any>()
    private val slots = Semaphore(2)
    private val voiceUploads = mutableMapOf<String, VoiceOpusUpload>()

    fun file(key: String): File =
        store.attachmentDirectory(identity).resolve(UUID.fromString(key).toString())

    fun retry(connection: ChatComposerOwner.Connection, attachment: DraftChatAttachment) {
        val key = attachment.key
        if (!connection.canUseRemote() || (workspaceKey to key) in jobs) return
        if (!attachment.canRetryUpload) return
        val reset = updateAttachment(connection, key) { it.copy(failure = null) } ?: return
        start(connection, reset)
    }

    fun discard(key: String) {
        voiceUploads.remove(key)?.discard()
        val work = jobs.remove(workspaceKey to key)
        work?.cancel()
        setProgress(key, null)
        localScope.launch {
            work?.join()
            withContext(store.dispatcher) { file(key).delete() }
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

    fun stageVoice(attachment: DraftChatAttachment, wav: ByteArray, upload: VoiceOpusUpload?) {
        if (upload != null) voiceUploads[attachment.key] = upload
        stage(attachment, null, false) { file -> stageChatAttachment(file) { wav.inputStream() } }
    }

    private fun stage(
        attachment: DraftChatAttachment,
        permissionRetainer: Any?,
        sniffStagedImage: Boolean,
        copy: suspend (File) -> Long,
    ) {
        val key = attachment.key
        val jobKey = workspaceKey to key
        if (attachment.reference != null || attachment.failure != null || jobKey in jobs) return
        val job =
            localScope.launch(start = CoroutineStart.LAZY) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                fun active() = jobs[jobKey] === self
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
                        jobs.remove(jobKey, self)
                    }
                    if (stagedForUpload == null) voiceUploads.remove(key)?.discard()
                    val ready = stagedForUpload ?: return@launch
                    uploadConnection()?.let { start(it, ready) }
                } finally {
                    releaseLocalWork(self)
                }
            }
        jobs[jobKey] = job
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
        if (attachment.reference != null || attachment.failure != null) return
        val jobKey = workspaceKey to key
        if (jobKey in jobs) return
        // Register the key and enter its cleanup before cancellation can skip the body.
        connection.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val self = checkNotNull(currentCoroutineContext()[Job])
            jobs[jobKey] = self
            fun current() = jobs[jobKey] === self && connection.current()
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
                    val reference = slots.withPermit {
                        if (!current()) return@launch
                        progress.value = 0
                        // Keep the exact final PATCH available for retries until acknowledged.
                        val voice = voiceUploads[key]?.finish(size)
                        if (voice != null) voiceReference(voice)
                        else
                            service.uploadChatAttachment(file, staged) { percent ->
                                progress.value = percent.coerceIn(0, 100)
                            }
                    }
                    if (current()) {
                        voiceUploads.remove(key)
                        val _ =
                            updateAttachment(connection, key) {
                                it.copy(
                                    reference =
                                        if (staged.voice) voiceReference(reference.id)
                                        else reference,
                                )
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
                if (jobs.remove(jobKey, self)) {
                    setProgress(key, null)
                    if (!connection.current()) {
                        voiceUploads.remove(key)?.discard()
                        store.resumeAttachment(workspaceKey, key)
                    }
                }
            }
        }
    }
}
