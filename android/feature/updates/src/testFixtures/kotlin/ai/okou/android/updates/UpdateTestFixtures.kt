package ai.okou.android.updates

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.AndroidUpdatesRelease
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred

fun updateRelease(version: String = "0.13.0") =
    AndroidUpdatesRelease(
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

    override suspend fun load(): UpdateRecord? {
        heldLoad?.await()
        return record
    }

    override suspend fun save(record: UpdateRecord) {
        heldSave?.await()
        if (fail) throw IOException("disk")
        this.record = record
    }
}

class ControlledUpdates : UpdateService {
    override suspend fun initialize(retainedRelease: AndroidUpdatesRelease?) {
        heldInitialization?.await()
    }

    var response = AndroidUpdates(null, updateRelease())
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
    val downloadedReleases = mutableListOf<AndroidUpdatesRelease>()
    val recoveredReleases = mutableListOf<AndroidUpdatesRelease>()

    override suspend fun check(): AndroidUpdates {
        checks++
        heldCheck?.await()
        checkRejection?.let { throw it }
        if (failCheck) throw IOException("network")
        if (timeoutCheck) throw SocketTimeoutException("discovery")
        return response
    }

    override suspend fun recover(release: AndroidUpdatesRelease): File? {
        recoveredReleases += release
        heldRecovery?.await()
        recoverFailure?.let { throw UpdateException(it) }
        return downloaded
    }

    override suspend fun download(release: AndroidUpdatesRelease, progress: (Long) -> Unit): File {
        downloadedReleases += release
        this.progress = progress
        return transfer.await().also { downloaded = it }
    }

    override fun close() = Unit
}
