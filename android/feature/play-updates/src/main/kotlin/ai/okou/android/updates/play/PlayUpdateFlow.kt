package ai.okou.android.updates.play

import ai.okou.android.UpdateProgress
import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await

internal enum class PlayRequest {
    Reconcile,
    Check,
    Download,
    Install,
}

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

    val confirmsUpdate
        get() =
            when (this) {
                Checking,
                Current,
                CheckFailed,
                Store -> false
                else -> true
            }
}

internal data class PlayUpdateStatus(
    val phase: PlayPhase,
    val progress: UpdateProgress? = null,
    val hasUpdate: Boolean = phase.confirmsUpdate,
    val deliveryFailed: Boolean =
        phase == PlayPhase.DownloadFailed || phase == PlayPhase.InstallFailed,
)

// The activity owns consent and observation. Play owns the transfer across recreation.
internal class PlayUpdateFlow(private val manager: AppUpdateManager) {
    var status by mutableStateOf(PlayUpdateStatus(PlayPhase.Checking))
        private set

    val phase
        get() = status.phase

    private var revision = 0
    private var declined = false

    private fun show(phase: PlayPhase) = show(PlayUpdateStatus(phase))

    private fun show(next: PlayUpdateStatus) {
        revision++
        status = next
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
            // An unrecognized event is not evidence of installation or a completed check.
            else -> show(PlayPhase.CheckFailed)
        }
    }

    fun observe() = manager.registerListener(listener)

    fun stopObserving() = manager.unregisterListener(listener)

    fun confirmationResult(result: ActivityResult) {
        // An install event can reach us before the consent activity returns.
        if (phase != PlayPhase.Confirming && phase != PlayPhase.Checking) return
        declined = result.resultCode != Activity.RESULT_OK
        when {
            result.resultCode == Activity.RESULT_OK -> show(PlayPhase.Waiting)
            // AndroidX also reports RESULT_CANCELED when the intent sender could not start.
            result.data?.hasExtra(StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true ->
                confirmationUnavailable()
            result.resultCode == Activity.RESULT_CANCELED -> show(PlayPhase.Available)
            else -> show(PlayPhase.DownloadFailed)
        }
    }

    private fun downloading(bytes: Long, total: Long) {
        show(PlayUpdateStatus(PlayPhase.Downloading, UpdateProgress(bytes, total)))
    }

    private fun confirmationUnavailable() {
        show(PlayUpdateStatus(PlayPhase.Store, hasUpdate = true, deliveryFailed = true))
    }

    private fun failure(code: Int?, fallback: PlayPhase, delivery: Boolean = true) {
        val outcome =
            when (code) {
                InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND,
                InstallErrorCode.ERROR_API_NOT_AVAILABLE,
                InstallErrorCode.ERROR_APP_NOT_OWNED,
                InstallErrorCode.ERROR_INSTALL_UNAVAILABLE -> PlayPhase.Store
                InstallErrorCode.ERROR_DOWNLOAD_NOT_PRESENT -> PlayPhase.DownloadFailed
                else -> fallback
            }
        show(PlayUpdateStatus(outcome, deliveryFailed = delivery))
    }

    // Fetch a new, single-use AppUpdateInfo before every user-initiated attempt.
    suspend fun refresh(
        required: Boolean,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
        request: PlayRequest = PlayRequest.Reconcile,
    ) {
        val previous = phase
        when (request) {
            PlayRequest.Download ->
                if (previous != PlayPhase.Available && previous != PlayPhase.DownloadFailed) return
            PlayRequest.Install -> if (previous != PlayPhase.Downloaded) return
            PlayRequest.Check -> if (previous == PlayPhase.Checking) return
            PlayRequest.Reconcile -> Unit
        }
        if (
            request != PlayRequest.Reconcile ||
                previous == PlayPhase.Current ||
                previous == PlayPhase.CheckFailed
        )
            show(PlayUpdateStatus(PlayPhase.Checking, hasUpdate = status.hasUpdate))
        val delivery = request == PlayRequest.Download || request == PlayRequest.Install
        val ticket = ++revision
        val info =
            try {
                manager.appUpdateInfo.await()
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (ticket == revision)
                    failure(
                        (error as? InstallException)?.errorCode,
                        PlayPhase.CheckFailed,
                        delivery,
                    )
                return
            }
        if (revision != ticket) return
        val availability = info.updateAvailability()
        val inProgress = availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
        val resume = required && inProgress && !declined
        val installStatus = info.installStatus()
        if (!resume || installStatus == InstallStatus.DOWNLOADED) {
            when (installStatus) {
                InstallStatus.INSTALLING -> return show(PlayPhase.Installing)
                InstallStatus.DOWNLOADING ->
                    return downloading(info.bytesDownloaded(), info.totalBytesToDownload())
                InstallStatus.PENDING -> return show(PlayPhase.Waiting)
                // With no ongoing transfer, availability determines the next action.
                else -> Unit
            }
            // Play may still offer the same update when its installation UI closes.
            if (
                request == PlayRequest.Reconcile &&
                    previous == PlayPhase.InstallFailed &&
                    (availability == UpdateAvailability.UPDATE_AVAILABLE ||
                        installStatus == InstallStatus.DOWNLOADED)
            )
                return
            if (installStatus == InstallStatus.DOWNLOADED) {
                if (request == PlayRequest.Install) complete() else show(PlayPhase.Downloaded)
                return
            }
            when (availability) {
                UpdateAvailability.UPDATE_NOT_AVAILABLE -> return show(PlayPhase.Current)
                UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS,
                UpdateAvailability.UPDATE_AVAILABLE -> Unit
                else ->
                    return show(PlayUpdateStatus(PlayPhase.CheckFailed, deliveryFailed = delivery))
            }
        }
        val type = if (required) AppUpdateType.IMMEDIATE else AppUpdateType.FLEXIBLE
        val options = AppUpdateOptions.newBuilder(type).build()
        if (!info.isUpdateTypeAllowed(options)) {
            val conditions = info.getFailedUpdatePreconditions(options)
            val outcome =
                when {
                    UpdatePrecondition.INSUFFICIENT_STORAGE in conditions -> PlayPhase.Storage
                    UpdatePrecondition.NEED_STORE_TO_PROCEED in conditions ||
                        conditions.isEmpty() -> PlayPhase.Store
                    else -> PlayPhase.CheckFailed
                }
            // Play confirmed an offer, even when this type of in-app flow is unavailable.
            return show(PlayUpdateStatus(outcome, hasUpdate = true, deliveryFailed = delivery))
        }
        // A retry can only do what the user selected. A missing download requires a new tap.
        if (request != PlayRequest.Download && !resume) {
            return show(
                when {
                    request == PlayRequest.Install ||
                        previous == PlayPhase.DownloadFailed ||
                        installStatus == InstallStatus.FAILED -> PlayPhase.DownloadFailed
                    else -> PlayPhase.Available
                },
            )
        }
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
        if (!started) confirmationUnavailable()
    }

    private suspend fun complete() {
        show(PlayPhase.Installing)
        val ticket = revision
        try {
            manager.completeUpdate().await()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (ticket == revision)
                failure((error as? InstallException)?.errorCode, PlayPhase.InstallFailed)
        }
    }
}
