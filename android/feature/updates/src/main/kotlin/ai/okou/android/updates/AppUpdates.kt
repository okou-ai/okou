package ai.okou.android.updates

import ai.okou.android.ContentReadFreshnessDuration
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.InterruptibleRetryWait
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.httpRejection
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.isTransientHttpStatus
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import ai.okou.android.api.retryBoundedRead
import androidx.annotation.MainThread
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

enum class UpdateCheck {
    Unknown,
    Checking,
    Checked,
    Failed,
    Waiting,
}

sealed interface UpdateTransfer {
    data class Recovering(val release: UpdateRelease?) : UpdateTransfer

    data object Idle : UpdateTransfer

    data class Downloading(val release: UpdateRelease, val downloadedBytes: Long? = null) :
        UpdateTransfer

    data class Waiting(val release: UpdateRelease) : UpdateTransfer

    data class Ready(val release: UpdateRelease) : UpdateTransfer

    data object Failed : UpdateTransfer

    data object Interrupted : UpdateTransfer
}

enum class UpdateProblem {
    Check,
    Download,
    Integrity,
    Identity,
    Storage,
    Interrupted,
    Install,
}

class UpdateException(val problem: UpdateProblem, cause: IOException? = null) :
    IOException("App update failed: $problem", cause)

data class UpdateUiState(
    val installedVersion: String,
    val info: UpdateInfo? = null,
    val check: UpdateCheck = UpdateCheck.Unknown,
    val required: Boolean = false,
    val minimum: String? = null,
    val transfer: UpdateTransfer = UpdateTransfer.Recovering(null),
    internal val packageProblem: UpdateProblem? = null,
    val sdk: Int,
    val rejected: UpdateRejection? = null,
    internal val recordSaveProblem: UpdateProblem? = null,
) {
    val problem
        get() = packageProblem ?: recordSaveProblem

    val candidate
        get() = info?.release

    val selectedRelease
        get() =
            when (val transfer = transfer) {
                is UpdateTransfer.Recovering -> transfer.release
                is UpdateTransfer.Downloading -> transfer.release
                is UpdateTransfer.Waiting -> transfer.release
                is UpdateTransfer.Ready -> transfer.release
                UpdateTransfer.Idle,
                UpdateTransfer.Failed,
                UpdateTransfer.Interrupted -> null
            }

    /** Presentation only; actions bind either the discovery candidate or a selected package. */
    val displayedRelease
        get() = selectedRelease ?: candidate

    val preparing
        get() = transfer is UpdateTransfer.Recovering

    val available
        get() =
            displayedRelease?.let {
                checkNotNull(compareAndroidVersions(it.version, installedVersion)) > 0
            } == true

    internal val offeredRelease
        get() = displayedRelease?.takeIf(::meetsVersionRequirement)

    private fun meetsVersionRequirement(release: UpdateRelease) =
        checkNotNull(compareAndroidVersions(release.version, installedVersion)) > 0 &&
            (minimum == null || checkNotNull(compareAndroidVersions(release.version, minimum)) >= 0)

    fun isEligible(release: UpdateRelease) =
        meetsVersionRequirement(release) && release.minimumSdk <= sdk

    fun isRejected(release: UpdateRelease): Boolean = rejected?.matches(release) == true

    internal val candidateRejected
        get() =
            when (transfer) {
                UpdateTransfer.Idle,
                UpdateTransfer.Failed,
                UpdateTransfer.Interrupted ->
                    candidate?.let { isEligible(it) && isRejected(it) } == true
                is UpdateTransfer.Recovering,
                is UpdateTransfer.Downloading,
                is UpdateTransfer.Waiting,
                is UpdateTransfer.Ready -> false
            }

    private fun canUse(release: UpdateRelease) = isEligible(release) && !isRejected(release)

    val canDownload
        get() =
            when (transfer) {
                UpdateTransfer.Idle,
                UpdateTransfer.Failed,
                UpdateTransfer.Interrupted ->
                    packageProblem != UpdateProblem.Identity && candidate?.let(::canUse) == true
                is UpdateTransfer.Recovering,
                is UpdateTransfer.Downloading,
                is UpdateTransfer.Waiting,
                is UpdateTransfer.Ready -> false
            }

    val canInstall
        get() = (transfer as? UpdateTransfer.Ready)?.release?.let(::canUse) == true
}

private val UpdateUiState.needsRequiredRelease: Boolean
    get() = required && displayedRelease?.let(::isEligible) != true

private fun UpdateUiState.withRequirement(blocked: Boolean, floor: String?): UpdateUiState {
    val updated = copy(required = required || blocked, minimum = higherMinimum(minimum, floor))
    val target = (transfer as? UpdateTransfer.Recovering)?.release ?: return updated
    // Keep downloads disabled until startup has finished working in the APK directory.
    return if (updated.isEligible(target)) updated
    else updated.copy(transfer = UpdateTransfer.Recovering(null))
}

private fun UpdateUiState.canRetryPackage(release: UpdateRelease?): Boolean {
    val current = candidate ?: return false
    return release != null &&
        current.version == release.version &&
        current.sha256 == release.sha256 &&
        isEligible(current)
}

private fun UpdateUiState.withRejectedCandidate(): UpdateUiState =
    if (candidateRejected)
        copy(transfer = UpdateTransfer.Failed, packageProblem = UpdateProblem.Identity)
    else this

private fun UpdateUiState.withoutObsoleteFailure(previous: UpdateRelease?): UpdateUiState {
    val cleared =
        if (
            (transfer == UpdateTransfer.Failed || transfer == UpdateTransfer.Interrupted) &&
                !canRetryPackage(previous)
        )
            copy(transfer = UpdateTransfer.Idle, packageProblem = null)
        else this
    return cleared.withRejectedCandidate()
}

private fun UpdateUiState.withDownloadFailure(
    release: UpdateRelease,
    failure: UpdateProblem,
    phase: UpdateTransfer = UpdateTransfer.Failed,
): UpdateUiState {
    val recorded =
        if (failure == UpdateProblem.Identity) copy(rejected = UpdateRejection(release)) else this
    val updated =
        if (recorded.canRetryPackage(release))
            recorded.copy(transfer = phase, packageProblem = failure)
        else recorded.copy(transfer = UpdateTransfer.Idle, packageProblem = null)
    return updated.withRejectedCandidate()
}

@Serializable
data class UpdateRelease(
    val version: String,
    val minimumSdk: Long,
    val size: Long,
    val sha256: String,
    val url: String,
    val notes: String,
)

@Serializable
data class UpdateInfo(val minimumSupportedVersion: String?, val release: UpdateRelease)

@Serializable
data class UpdateRejection(val version: String, val sha256: String) {
    constructor(release: UpdateRelease) : this(release.version, release.sha256)

    fun matches(release: UpdateRelease): Boolean =
        version == release.version && sha256 == release.sha256
}

@Serializable
data class UpdateRecord(
    val installedVersion: String,
    val info: UpdateInfo? = null,
    val blocked: Boolean = false,
    val minimum: String? = null,
    val checkedAt: Long = 0,
    val target: UpdateRelease? = null,
    val rejected: UpdateRejection? = null,
)

interface UpdateStore {
    suspend fun load(): UpdateRecord?

    suspend fun save(record: UpdateRecord)
}

interface UpdateService : Closeable {
    suspend fun initialize(retainedRelease: UpdateRelease?)

    suspend fun check(): UpdateInfo

    suspend fun recover(release: UpdateRelease): File?

    suspend fun download(release: UpdateRelease, progress: (Long) -> Unit): File
}

/** Application-owned discovery and transfer, shared across visible activities. */
class AppUpdates(
    private val service: UpdateService,
    private val store: UpdateStore,
    private val version: String,
    sdk: Int,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val now: () -> Long = System::currentTimeMillis,
    private val clock: TimeSource = TimeSource.Monotonic,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutable = MutableStateFlow(UpdateUiState(version, sdk = sdk))
    val state = mutable.asStateFlow()
    val installation by lazy { UpdateInstallation(this, scope) }
    val required = state.map { it.required }.stateIn(scope, SharingStarted.Eagerly, false)
    private val initialized = CompletableDeferred<Unit>()
    // A live rejection can update state immediately, but saves must wait for restoreRecord.
    private val persistence = Mutex(locked = true)
    private var persistedRecord: UpdateRecord? = null
    private var checkedAt = 0L
    private var nextVisibleCheck: TimeMark? = null
    private var serverRetryAfter: TimeMark? = null
    private var visibleWindows = 0
    private var windowCheckJob: Job? = null
    private var checkJob: Job? = null
    private var completedChecks = 0L
    private var transferJob: Job? = null
    private val checkRetry = InterruptibleRetryWait()
    private val downloadRetry = InterruptibleRetryWait()
    @Volatile private var transferTicket = 0L

    init {
        scope.launch {
            var target: UpdateRelease? = null
            try {
                restoreRecord()
                service.initialize(mutable.value.selectedRelease)
                target = mutable.value.selectedRelease
                val file = target?.let { service.recover(it) }
                mutable.update {
                    when {
                        target == null || it.selectedRelease != target ->
                            it.copy(transfer = UpdateTransfer.Idle).withRejectedCandidate()
                        file != null -> it.copy(transfer = UpdateTransfer.Ready(target))
                        else ->
                            it.withDownloadFailure(
                                target,
                                UpdateProblem.Interrupted,
                                UpdateTransfer.Interrupted,
                            )
                    }
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val failure = classify(error, UpdateProblem.Storage)
                val previous = mutable.getAndUpdate {
                    val selected = it.selectedRelease
                    when {
                        target != null && selected != target ->
                            it.copy(transfer = UpdateTransfer.Idle).withRejectedCandidate()
                        selected == null || failure == UpdateProblem.Storage ->
                            it.copy(transfer = UpdateTransfer.Failed, packageProblem = failure)
                        else -> it.withDownloadFailure(selected, failure)
                    }
                }
                if (
                    failure == UpdateProblem.Identity &&
                        target != null &&
                        previous.selectedRelease == target
                ) {
                    persistBestEffort()
                }
            } finally {
                val elapsed = now() - checkedAt
                // A restored mandatory update still needs discovery when no usable release is
                // known.
                if (
                    checkedAt > 0 &&
                        elapsed in 0 until ContentReadFreshnessDuration.inWholeMilliseconds &&
                        !mutable.value.needsRequiredRelease
                ) {
                    nextVisibleCheck =
                        clock.markNow() + (ContentReadFreshnessDuration - elapsed.milliseconds)
                }
                initialized.complete(Unit)
            }
        }
    }

    private suspend fun restoreRecord() {
        try {
            val saved = store.load()?.takeIf { it.installedVersion == version } ?: return
            checkedAt = saved.checkedAt
            val target = saved.target?.takeUnless { saved.rejected?.matches(it) == true }
            mutable.update {
                it.copy(
                        info = saved.info,
                        check =
                            if (saved.info != null) UpdateCheck.Checked else UpdateCheck.Unknown,
                        transfer = UpdateTransfer.Recovering(target),
                        rejected = it.rejected ?: saved.rejected,
                    )
                    .withRequirement(saved.blocked, saved.minimum)
            }
            persistedRecord = saved
        } finally {
            persistence.unlock()
        }
    }

    @MainThread
    fun windowStarted() {
        visibleWindows++
        if (visibleWindows == 1) scheduleVisibleCheck()
    }

    @MainThread
    fun windowStopped() {
        visibleWindows--
        if (visibleWindows == 0) cancelVisibleCheck()
    }

    private fun scheduleVisibleCheck() {
        if (visibleWindows == 0 || checkJob != null) return
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                initialized.await()
                val deadline = nextVisibleCheck
                while (deadline?.hasNotPassedNow() == true) {
                    delay(-deadline.elapsedNow())
                }
                windowCheckJob = null
                startCheck()
            }
        windowCheckJob = job
        job.start()
    }

    private fun cancelVisibleCheck() {
        windowCheckJob?.cancel()
        windowCheckJob = null
    }

    @MainThread
    fun check() {
        if (checkJob == null) startCheck() else checkRetry.advance()
    }

    private fun startCheck() {
        cancelVisibleCheck()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    initialized.await()
                    discoverRelease()
                } finally {
                    checkJob = null
                }
                scheduleVisibleCheck()
            }
        checkJob = job
        job.start()
    }

    private suspend fun discoverRelease() {
        val info = readRelease()
        completedChecks++
        if (info == null) return
        val floor = higherMinimum(mutable.value.minimum, info.minimumSupportedVersion)
        val blocked =
            mutable.value.required ||
                floor?.let { checkNotNull(compareAndroidVersions(it, version)) > 0 } == true
        checkedAt = now()
        nextVisibleCheck = clock.markNow() + ContentReadFreshnessDuration
        mutable.update {
            it.copy(info = info, minimum = floor, required = blocked, check = UpdateCheck.Checked)
                .withoutObsoleteFailure(it.candidate)
        }
        retireUnsuitableTransfer()
        persistBestEffort()
    }

    private suspend fun readRelease(): UpdateInfo? {
        serverRetryAfter = null
        var result: UpdateInfo? = null
        val error =
            retryBoundedRead(
                canRead = { true },
                retryDelay = { failure, retries -> failure.updateRetryDelayMillis(retries) },
                awaitRetry = { wait, _ ->
                    checkRetry.await(wait) {
                        mutable.update { it.copy(check = UpdateCheck.Waiting) }
                    }
                },
            ) {
                mutable.update { it.copy(check = UpdateCheck.Checking) }
                try {
                    result = service.check().also { currentCoroutineContext().ensureActive() }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    classify(error, UpdateProblem.Check)
                    error
                }
            }
        if (error != null) {
            val finishedAt = clock.markNow()
            val retryAfter = retryAfterDelayMillis(error.retryAfterSeconds())?.milliseconds
            nextVisibleCheck =
                finishedAt +
                    maxOf(
                        ContentReadFreshnessDuration,
                        retryAfter ?: ContentReadFreshnessDuration,
                    )
            if (error.isTemporaryNetworkFailure()) {
                serverRetryAfter = retryAfter?.let { finishedAt + it }
            }
            mutable.update { it.copy(check = UpdateCheck.Failed) }
            return null
        }
        return result
    }

    fun requireUpdate(requirement: RequiredUpdate) {
        scope.launch {
            val checksAtRejection = completedChecks
            mutable.update {
                it.withRequirement(blocked = true, floor = requirement.minimumSupportedVersion)
                    .withoutObsoleteFailure(it.candidate)
            }
            retireUnsuitableTransfer()
            persistBestEffort()
            initialized.await()
            // A visible or manual check can finish while the rejection is being saved.
            if (
                completedChecks == checksAtRejection &&
                    mutable.value.needsRequiredRelease &&
                    checkJob == null &&
                    serverRetryAfter?.hasNotPassedNow() != true
            ) {
                startCheck()
            }
        }
    }

    fun download(release: UpdateRelease, advanceRetry: Boolean = false): Boolean {
        val offered = mutable.value
        if (transferJob?.isActive == true) {
            return advanceRetry &&
                (offered.transfer as? UpdateTransfer.Waiting)?.release == release &&
                downloadRetry.advance()
        }
        if (!offered.canDownload || offered.candidate != release) return false
        transferJob = scope.launch {
            val snapshot = mutable.value
            if (!snapshot.canDownload || snapshot.candidate != release) return@launch
            val ticket = ++transferTicket
            mutable.update {
                it.copy(transfer = UpdateTransfer.Downloading(release), packageProblem = null)
            }
            downloadSelected(release, ticket)
        }
        return true
    }

    private suspend fun downloadSelected(release: UpdateRelease, ticket: Long) {
        try {
            persistence.withLock { saveCurrentRecordLocked() }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val failure = classify(error, UpdateProblem.Storage)
            if (ticket == transferTicket)
                mutable.update { it.withDownloadFailure(release, failure) }
            return
        }

        var retrying = false
        val error =
            retryBoundedRead(
                canRead = { ticket == transferTicket },
                retryDelay = { failure, retries -> failure.updateRetryDelayMillis(retries) },
                awaitRetry = { wait, failure ->
                    val problem = classify(failure, UpdateProblem.Download)
                    downloadRetry.await(wait) {
                        if (ticket == transferTicket) {
                            mutable.update {
                                it.copy(
                                    transfer = UpdateTransfer.Waiting(release),
                                    packageProblem = problem,
                                )
                            }
                        }
                    }
                },
            ) {
                if (retrying) {
                    mutable.update {
                        it.copy(
                            transfer = UpdateTransfer.Downloading(release),
                            packageProblem = null,
                        )
                    }
                }
                retrying = true
                try {
                    service.download(release) { bytes ->
                        mutable.update {
                            val transfer = it.transfer
                            if (ticket == transferTicket && transfer is UpdateTransfer.Downloading)
                                it.copy(transfer = transfer.copy(downloadedBytes = bytes))
                            else it
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (ticket == transferTicket)
                        mutable.update {
                            it.copy(transfer = UpdateTransfer.Ready(release), packageProblem = null)
                        }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (ticket != transferTicket) return@retryBoundedRead null
                    classify(error, UpdateProblem.Download)
                    error
                }
            }
        if (error != null && ticket == transferTicket) {
            val failure = classify(error, UpdateProblem.Download)
            mutable.update { it.withDownloadFailure(release, failure) }
            if (failure == UpdateProblem.Identity) persistBestEffort()
        }
    }

    suspend fun installationFile(release: UpdateRelease): File? {
        val snapshot = mutable.value
        val selected = snapshot.transfer as? UpdateTransfer.Ready ?: return null
        if (selected.release != release || !snapshot.canInstall) return null
        return try {
            val file = service.recover(release) ?: throw UpdateException(UpdateProblem.Download)
            val current = mutable.value
            if (current.transfer == selected && current.canInstall) file else null
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val failure = classify(error, UpdateProblem.Download)
            val previous = mutable.getAndUpdate {
                if (it.transfer == selected) it.withDownloadFailure(release, failure) else it
            }
            if (failure == UpdateProblem.Identity && previous.transfer == selected) {
                scope.launch { persistBestEffort() }.join()
            }
            null
        }
    }

    fun installFailed(release: UpdateRelease) {
        mutable.update {
            if ((it.transfer as? UpdateTransfer.Ready)?.release == release)
                it.copy(packageProblem = UpdateProblem.Install)
            else it
        }
    }

    fun clearInstallFailure(release: UpdateRelease) {
        mutable.update {
            if (it.packageProblem == UpdateProblem.Install && it.selectedRelease == release)
                it.copy(packageProblem = null)
            else it
        }
    }

    private fun retireUnsuitableTransfer() {
        val snapshot = mutable.value
        val selected = snapshot.selectedRelease ?: return
        if (snapshot.isEligible(selected)) return
        ++transferTicket
        transferJob?.cancel()
        transferJob = null
        mutable.update {
            it.copy(transfer = UpdateTransfer.Idle, packageProblem = null).withRejectedCandidate()
        }
    }

    private fun currentRecord(value: UpdateUiState) =
        UpdateRecord(
            installedVersion = version,
            info = value.info,
            blocked = value.required,
            minimum = value.minimum,
            checkedAt = checkedAt,
            target = value.selectedRelease,
            rejected = value.rejected,
        )

    private suspend fun saveCurrentRecordLocked() {
        val record = currentRecord(mutable.value)
        if (record != persistedRecord) {
            store.save(record)
            persistedRecord = record
        }
        // A stronger minimum or a new target can arrive while the write is suspended.
        if (mutable.value.recordSaveProblem != null) {
            mutable.update {
                if (currentRecord(it) == record) it.copy(recordSaveProblem = null) else it
            }
        }
    }

    private suspend fun persistBestEffort() {
        persistence.withLock {
            try {
                saveCurrentRecordLocked()
            } catch (error: Exception) {
                val problem = classify(error, UpdateProblem.Storage)
                mutable.update { it.copy(recordSaveProblem = problem) }
            }
        }
    }

    private fun classify(error: Exception, fallback: UpdateProblem): UpdateProblem =
        when (error) {
            is UpdateException -> error.problem
            is ApiFailure.Http -> fallback
            is ApiFailure.Network -> fallback
            is IOException,
            is SerializationException -> fallback
            else -> throw error
        }

    override fun close() {
        scope.cancel()
        service.close()
    }
}

private fun Exception.updateRetryDelayMillis(retries: Int): Long? =
    if (isTemporaryNetworkFailure()) boundedRetryDelayMillis(retries, this) else null

private fun Exception.isTemporaryNetworkFailure(): Boolean =
    isTransientApiFailure() ||
        this is SignedTransferHttpException && isTransientHttpStatus(status) ||
        this is IOException && httpRejection()?.let { isTransientHttpStatus(it.status) } == true ||
        this is InterruptedIOException ||
        this is SocketException ||
        this is UnknownHostException ||
        this is EOFException

private fun higherMinimum(first: String?, second: String?): String? =
    listOfNotNull(first, second).filter(::isAndroidVersion).maxWithOrNull { left, right ->
        checkNotNull(compareAndroidVersions(left, right))
    }
