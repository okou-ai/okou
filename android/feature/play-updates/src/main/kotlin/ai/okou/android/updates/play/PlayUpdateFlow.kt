package ai.okou.android.updates.play

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallErrorCode
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.install.model.UpdatePrecondition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

internal enum class PlayPhase {
    Checking,
    Current,
    CheckFailed,
    Available,
    Confirming,
    Waiting,
    Downloading,
    DownloadFailed,
    Downloaded,
    Installing,
    InstallFailed,
    Store,
    Storage;

    val transferring
        get() = this == Waiting || this == Downloading

    val hasUpdate
        get() =
            when (this) {
                Checking,
                Current,
                CheckFailed,
                Store -> false
                else -> true
            }
}

// The activity owns consent and observation. Play owns the transfer across recreation.
internal class PlayUpdateFlow(private val manager: AppUpdateManager) {
    var phase by mutableStateOf(PlayPhase.Checking)
        private set

    var percent by mutableStateOf<Int?>(null)
        private set

    private var revision = 0
    private var declined = false

    private fun show(next: PlayPhase, progress: Int? = null) {
        revision++
        phase = next
        percent = progress
    }

    private val listener = InstallStateUpdatedListener { state ->
        when (state.installStatus()) {
            InstallStatus.PENDING -> show(PlayPhase.Waiting)
            InstallStatus.DOWNLOADING ->
                downloading(state.bytesDownloaded(), state.totalBytesToDownload())
            InstallStatus.DOWNLOADED -> show(PlayPhase.Downloaded)
            InstallStatus.INSTALLING -> show(PlayPhase.Installing)
            InstallStatus.INSTALLED -> show(PlayPhase.Current)
            InstallStatus.CANCELED -> show(PlayPhase.Available)
            InstallStatus.FAILED ->
                failure(
                    state.installErrorCode(),
                    if (phase == PlayPhase.Installing) PlayPhase.InstallFailed
                    else PlayPhase.DownloadFailed,
                )
        }
    }

    fun observe() = manager.registerListener(listener)

    fun stopObserving() = manager.unregisterListener(listener)

    fun confirmationResult(resultCode: Int) {
        // An install event can reach us before the consent activity returns.
        if (phase != PlayPhase.Confirming && phase != PlayPhase.Checking) return
        declined = resultCode != Activity.RESULT_OK
        when (resultCode) {
            Activity.RESULT_OK -> show(PlayPhase.Waiting)
            Activity.RESULT_CANCELED -> show(PlayPhase.Available)
            else -> show(PlayPhase.DownloadFailed)
        }
    }

    private fun downloading(bytes: Long, total: Long) {
        val percent = if (total > 0) (bytes.coerceIn(0, total) * 100.0 / total).toInt() else null
        show(PlayPhase.Downloading, percent)
    }

    private fun failure(code: Int?, fallback: PlayPhase) {
        show(
            when (code) {
                InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND,
                InstallErrorCode.ERROR_API_NOT_AVAILABLE,
                InstallErrorCode.ERROR_APP_NOT_OWNED,
                InstallErrorCode.ERROR_INSTALL_UNAVAILABLE -> PlayPhase.Store
                InstallErrorCode.ERROR_DOWNLOAD_NOT_PRESENT -> PlayPhase.DownloadFailed
                else -> fallback
            },
        )
    }

    // Fetch a new, single-use AppUpdateInfo before every user-initiated attempt.
    suspend fun refresh(
        required: Boolean,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
        requested: Boolean = false,
    ) {
        val previous = phase
        val installing = previous == PlayPhase.Downloaded || previous == PlayPhase.InstallFailed
        if (
            requested &&
                (previous.transferring ||
                    previous == PlayPhase.Confirming ||
                    previous == PlayPhase.Installing ||
                    previous == PlayPhase.Checking)
        )
            return
        if (requested || previous == PlayPhase.Current || previous == PlayPhase.CheckFailed)
            show(PlayPhase.Checking)
        val ticket = ++revision
        val info =
            try {
                manager.appUpdateInfo.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (ticket == revision)
                    failure((error as? InstallException)?.errorCode, PlayPhase.CheckFailed)
                return
            }
        if (revision != ticket) return
        val availability = info.updateAvailability()
        val inProgress = availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
        val resume = required && inProgress && !declined
        if (!resume || info.installStatus() == InstallStatus.DOWNLOADED) {
            when (info.installStatus()) {
                InstallStatus.DOWNLOADED -> {
                    if (requested && installing) complete()
                    else
                        show(
                            if (previous == PlayPhase.InstallFailed) previous
                            else PlayPhase.Downloaded,
                        )
                    return
                }
                InstallStatus.INSTALLING -> return show(PlayPhase.Installing)
                InstallStatus.DOWNLOADING ->
                    return downloading(info.bytesDownloaded(), info.totalBytesToDownload())
                InstallStatus.PENDING -> return show(PlayPhase.Waiting)
            }
            when (availability) {
                UpdateAvailability.UPDATE_NOT_AVAILABLE -> return show(PlayPhase.Current)
                UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS,
                UpdateAvailability.UPDATE_AVAILABLE -> Unit
                else -> return show(PlayPhase.CheckFailed)
            }
        }
        val type = if (required) AppUpdateType.IMMEDIATE else AppUpdateType.FLEXIBLE
        val options = AppUpdateOptions.newBuilder(type).build()
        if (!info.isUpdateTypeAllowed(options)) {
            val conditions = info.getFailedUpdatePreconditions(options)
            return show(
                if (UpdatePrecondition.INSUFFICIENT_STORAGE in conditions) PlayPhase.Storage
                else PlayPhase.Store,
            )
        }
        if (!requested && !resume) {
            return show(
                when {
                    previous == PlayPhase.DownloadFailed ||
                        info.installStatus() == InstallStatus.FAILED -> PlayPhase.DownloadFailed
                    else -> PlayPhase.Available
                },
            )
        }
        // If the download disappeared, show the new offer before starting another one.
        if (installing && !resume) return show(PlayPhase.Available)
        declined = false
        show(PlayPhase.Confirming)
        val started =
            try {
                manager.startUpdateFlowForResult(info, launcher, options)
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        if (!started) show(PlayPhase.Store)
    }

    private suspend fun complete() {
        show(PlayPhase.Installing)
        val ticket = revision
        try {
            manager.completeUpdate().await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (ticket == revision)
                failure((error as? InstallException)?.errorCode, PlayPhase.InstallFailed)
        }
    }
}
