package ai.okou.android.updates

import ai.okou.android.api.ApiFailure
import java.io.*
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred

fun updateRelease(version: String = "0.13.0") =
    UpdateRelease(
        version,
        24,
        1234,
        "a".repeat(64),
        "https://static.okou.io/android-updates/releases/$version/${"a".repeat(64)}.apk",
        "A useful update",
    )

class MemoryUpdateStore(var record: UpdateRecord? = null) : UpdateStore {
    var fail = false
    var heldLoad: CompletableDeferred<Unit>? = null
    var heldSave: CompletableDeferred<Unit>? = null
    var saveAttempts = 0
    var saves = 0

    override suspend fun load(): UpdateRecord? {
        heldLoad?.await()
        return record
    }

    override suspend fun save(record: UpdateRecord) {
        saveAttempts++
        heldSave?.await()
        if (fail) throw IOException("disk")
        this.record = record
        saves++
    }
}

class ControlledUpdates : UpdateService {
    override suspend fun initialize(retainedRelease: UpdateRelease?) {
        heldInitialization?.await()
    }

    var response = UpdateInfo(null, updateRelease())
    var heldInitialization: CompletableDeferred<Unit>? = null
    var heldCheck: CompletableDeferred<Unit>? = null
    var failCheck = false
    var timeoutCheck = false
    var checkRejection: ApiFailure.Http? = null
    var checks = 0
    var downloaded: File? = null
    var transfer = CompletableDeferred<File>()
    var progress: ((Long) -> Unit)? = null
    var recoverFailure: UpdateProblem? = null
    var heldRecovery: CompletableDeferred<Unit>? = null
    val downloadedReleases = mutableListOf<UpdateRelease>()
    val recoveredReleases = mutableListOf<UpdateRelease>()

    override suspend fun check(): UpdateInfo {
        checks++
        heldCheck?.await()
        checkRejection?.let { throw it }
        if (failCheck) throw IOException("network")
        if (timeoutCheck) throw SocketTimeoutException("discovery")
        return response
    }

    override suspend fun recover(release: UpdateRelease): File? {
        recoveredReleases += release
        heldRecovery?.await()
        recoverFailure?.let { throw UpdateException(it) }
        return downloaded
    }

    override suspend fun download(release: UpdateRelease, progress: (Long) -> Unit): File {
        downloadedReleases += release
        this.progress = progress
        return transfer.await().also { downloaded = it }
    }

    override fun close() = Unit
}
