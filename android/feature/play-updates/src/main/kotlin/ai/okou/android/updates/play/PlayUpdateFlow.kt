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
import com.google.android.gms.tasks.Task
import com.google.android.play.core.appupdate.AppUpdateInfo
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

// A lookup describes what Play offers. A delivery describes the user's ongoing or failed attempt.
internal sealed interface PlayStep

internal enum class PlayCheck : PlayStep {
    Checking,
    Current,
    Available,
    Failed,
    Store,
    Storage,
}

internal enum class PlayDelivery(val failed: Boolean = false) : PlayStep {
    Confirming,
    Waiting,
    Downloading,
    Downloaded,
    Installing,
    DownloadFailed(failed = true),
    InstallFailed(failed = true),
    StoreRequired(failed = true),
}

internal data class PlayUpdateStatus(
    val check: PlayCheck = PlayCheck.Checking,
    val versionCode: Int? = null,
    val delivery: PlayDelivery? = null,
    val progress: UpdateProgress? = null,
    val request: PlayRequest = PlayRequest.Reconcile,
) {
    val step: PlayStep
        get() = delivery ?: check

    val hasUpdate
        get() = versionCode != null || delivery != null || check == PlayCheck.Available

    val deliveryFailed
        get() =
            delivery?.failed
                ?: ((request == PlayRequest.Download || request == PlayRequest.Install) &&
                    (check == PlayCheck.Failed ||
                        check == PlayCheck.Store ||
                        check == PlayCheck.Storage))

    val checkOnOpen
        get() = delivery == null && check != PlayCheck.Checking && !deliveryFailed

    fun accepts(action: PlayRequest) =
        when (action) {
            PlayRequest.Reconcile -> true
            PlayRequest.Check -> checkOnOpen || deliveryFailed
            PlayRequest.Download ->
                step == PlayCheck.Available || delivery == PlayDelivery.DownloadFailed
            PlayRequest.Install -> delivery == PlayDelivery.Downloaded
        }
}

private fun needsStore(code: Int?) =
    code == InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND ||
        code == InstallErrorCode.ERROR_API_NOT_AVAILABLE ||
        code == InstallErrorCode.ERROR_APP_NOT_OWNED ||
        code == InstallErrorCode.ERROR_INSTALL_UNAVAILABLE

private fun AppUpdateInfo.offer(options: AppUpdateOptions): PlayCheck {
    if (isUpdateTypeAllowed(options)) return PlayCheck.Available
    val conditions = getFailedUpdatePreconditions(options)
    return when {
        UpdatePrecondition.INSUFFICIENT_STORAGE in conditions -> PlayCheck.Storage
        UpdatePrecondition.NEED_STORE_TO_PROCEED in conditions || conditions.isEmpty() ->
            PlayCheck.Store
        else -> PlayCheck.Failed
    }
}

// An automatic lookup can resolve an attempt only with evidence from Play. A user retry
// already cleared the previous attempt before requesting a new, single-use AppUpdateInfo.
private fun PlayUpdateStatus.reconcile(
    info: AppUpdateInfo,
    options: AppUpdateOptions,
    request: PlayRequest,
    resume: Boolean,
): PlayUpdateStatus {
    // Play only defines installStatus for an update in progress. A withdrawn offer
    // can still carry the previous download's status.
    val install =
        when (info.updateAvailability()) {
            UpdateAvailability.UPDATE_NOT_AVAILABLE -> return PlayUpdateStatus(PlayCheck.Current)
            UpdateAvailability.UPDATE_AVAILABLE -> null
            UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> info.installStatus()
            else -> return copy(check = PlayCheck.Failed, request = request)
        }
    val version = info.availableVersionCode()
    val offer = PlayUpdateStatus(PlayCheck.Available, version)
    // After recreation a result may arrive before we know which version it belongs to.
    val failure = delivery?.takeIf { it.failed && (versionCode == null || versionCode == version) }
    if (install == InstallStatus.DOWNLOADED) {
        return offer.copy(
            delivery =
                if (failure == PlayDelivery.InstallFailed) failure else PlayDelivery.Downloaded,
        )
    }
    if (resume) return offer
    when (install) {
        InstallStatus.INSTALLING -> return offer.copy(delivery = PlayDelivery.Installing)
        InstallStatus.DOWNLOADING ->
            return offer.copy(
                delivery = PlayDelivery.Downloading,
                progress = UpdateProgress(info.bytesDownloaded(), info.totalBytesToDownload()),
            )
        InstallStatus.PENDING -> return offer.copy(delivery = PlayDelivery.Waiting)
        else -> Unit
    }
    val check = info.offer(options)
    val attempt =
        when {
            failure == PlayDelivery.InstallFailed || failure == PlayDelivery.StoreRequired ->
                failure
            check != PlayCheck.Available || request == PlayRequest.Download -> null
            request == PlayRequest.Install || install == InstallStatus.FAILED ->
                PlayDelivery.DownloadFailed
            else -> failure
        }
    return PlayUpdateStatus(check, version, attempt, request = request)
}

// The activity owns consent and observation. Play owns the transfer across recreation.
internal class PlayUpdateFlow(private val manager: AppUpdateManager) {
    var status by mutableStateOf(PlayUpdateStatus())
        private set

    private var revision = 0
    private var declined = false
    private var pendingInstall: Task<Void>? = null

    private fun publish(next: PlayUpdateStatus) {
        revision++
        pendingInstall = null
        status = next
    }

    private fun delivery(step: PlayDelivery, progress: UpdateProgress? = null) =
        publish(PlayUpdateStatus(PlayCheck.Available, status.versionCode, step, progress))

    private fun failed(code: Int?, installing: Boolean) {
        delivery(
            when {
                needsStore(code) -> PlayDelivery.StoreRequired
                code == InstallErrorCode.ERROR_DOWNLOAD_NOT_PRESENT -> PlayDelivery.DownloadFailed
                installing -> PlayDelivery.InstallFailed
                else -> PlayDelivery.DownloadFailed
            },
        )
    }

    private val listener = InstallStateUpdatedListener { state ->
        when (state.installStatus()) {
            InstallStatus.PENDING -> delivery(PlayDelivery.Waiting)
            InstallStatus.DOWNLOADING ->
                delivery(
                    PlayDelivery.Downloading,
                    UpdateProgress(state.bytesDownloaded(), state.totalBytesToDownload()),
                )
            InstallStatus.DOWNLOADED -> delivery(PlayDelivery.Downloaded)
            InstallStatus.INSTALLING -> delivery(PlayDelivery.Installing)
            InstallStatus.INSTALLED -> publish(PlayUpdateStatus(PlayCheck.Current))
            InstallStatus.CANCELED ->
                publish(PlayUpdateStatus(PlayCheck.Available, status.versionCode))
            InstallStatus.FAILED ->
                failed(
                    state.installErrorCode(),
                    installing = status.delivery == PlayDelivery.Installing,
                )
            else -> publish(status.copy(check = PlayCheck.Failed))
        }
    }

    fun observe() = manager.registerListener(listener)

    fun stopObserving() = manager.unregisterListener(listener)

    fun confirmationResult(result: ActivityResult) {
        // An install event can reach us before the consent activity returns.
        if (status.step != PlayDelivery.Confirming && status.step != PlayCheck.Checking) return
        declined = result.resultCode != Activity.RESULT_OK
        when {
            result.resultCode == Activity.RESULT_OK -> delivery(PlayDelivery.Waiting)
            // AndroidX also reports RESULT_CANCELED when the intent sender could not start.
            result.data?.hasExtra(StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true ->
                delivery(PlayDelivery.StoreRequired)
            result.resultCode == Activity.RESULT_CANCELED ->
                publish(PlayUpdateStatus(PlayCheck.Available, status.versionCode))
            else -> delivery(PlayDelivery.DownloadFailed)
        }
    }

    // Fetch a new, single-use AppUpdateInfo before every user-initiated attempt.
    suspend fun refresh(
        required: Boolean,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
        request: PlayRequest = PlayRequest.Reconcile,
    ) {
        if (!status.accepts(request)) return
        // A foreground return can rejoin a submitted restart. After acceptance, read back
        // the latest install state in case Play finished while the app was paused.
        if (pendingInstall != null && !submitOrAwaitInstall()) return
        if (request != PlayRequest.Reconcile) {
            publish(PlayUpdateStatus(versionCode = status.versionCode, request = request))
        }
        val ticket = ++revision
        val info =
            try {
                manager.appUpdateInfo.await()
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (ticket == revision)
                    lookupFailed(request, (error as? InstallException)?.errorCode)
                return
            }
        if (revision != ticket) return

        val type = if (required) AppUpdateType.IMMEDIATE else AppUpdateType.FLEXIBLE
        val options = AppUpdateOptions.newBuilder(type).build()
        // A required gate can appear while Play is still delivering a flexible update.
        val resume =
            required &&
                !declined &&
                info.updateAvailability() ==
                    UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS &&
                info.isUpdateTypeAllowed(options)
        val next = status.reconcile(info, options, request, resume)
        // A stale download tap must never authorize installation, or vice versa.
        when {
            next.delivery == PlayDelivery.Downloaded && request == PlayRequest.Install -> {
                publish(next.copy(delivery = PlayDelivery.Installing))
                submitOrAwaitInstall()
            }
            next.step == PlayCheck.Available && (request == PlayRequest.Download || resume) -> {
                publish(next.copy(delivery = PlayDelivery.Confirming))
                confirm(info, launcher, options)
            }
            else -> publish(next)
        }
    }

    private fun lookupFailed(request: PlayRequest, code: Int?) {
        if (code == InstallErrorCode.ERROR_DOWNLOAD_NOT_PRESENT && request == PlayRequest.Install) {
            delivery(PlayDelivery.DownloadFailed)
            return
        }
        val check = if (needsStore(code)) PlayCheck.Store else PlayCheck.Failed
        publish(status.copy(check = check, request = request))
    }

    private fun confirm(
        info: AppUpdateInfo,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
        options: AppUpdateOptions,
    ) {
        declined = false
        val started =
            try {
                manager.startUpdateFlowForResult(info, launcher, options)
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        if (!started) {
            declined = true
            delivery(PlayDelivery.StoreRequired)
        }
    }

    private suspend fun submitOrAwaitInstall(): Boolean {
        val ticket = revision
        try {
            val task = pendingInstall ?: manager.completeUpdate()
            if (ticket != revision) return false
            pendingInstall = task
            task.await()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (ticket == revision)
                failed((error as? InstallException)?.errorCode, installing = true)
            return false
        }
        if (ticket != revision) return false
        pendingInstall = null
        return true
    }
}
