package ai.okou.android.updates.play

import android.app.Activity
import android.os.Looper
import androidx.activity.result.ActivityResult
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.InstallState
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.InstallErrorCode
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal abstract class PlayUpdateOrderingFixture {
    protected val play = FakeAppUpdateManager(ApplicationProvider.getApplicationContext())
    protected val events = ArrayDeque<InstallState>()
    private val buffer = InstallStateUpdatedListener { events.add(it) }
    protected lateinit var listener: InstallStateUpdatedListener
        private set

    protected var lookup: TaskCompletionSource<AppUpdateInfo>? = null
    protected val restart = TaskCompletionSource<Void>()
    protected var submissions = 0
        private set

    // Play produces the real snapshots and events. Control only when they reach the app.
    private val manager =
        object : AppUpdateManager by play {
            override fun registerListener(value: InstallStateUpdatedListener) {
                listener = value
                play.registerListener(buffer)
            }

            override fun unregisterListener(value: InstallStateUpdatedListener) =
                play.unregisterListener(buffer)

            override fun getAppUpdateInfo() = lookup?.task ?: play.appUpdateInfo

            override fun completeUpdate(): Task<Void> {
                submissions++
                return restart.task
            }
        }
    protected var flow = PlayUpdateFlow(manager)
        private set

    protected fun deliver() {
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.isNotEmpty())
        while (events.isNotEmpty()) listener.onStateUpdate(events.removeFirst())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Before
    fun download() = runTest {
        flow.observe()
        play.setUpdateAvailable(42)
        flow.refresh(false, PlayTestLauncher)
        flow.refresh(false, PlayTestLauncher, PlayRequest.Download)
        play.userAcceptsUpdate()
        play.downloadStarts()
        play.setTotalBytesToDownload(200)
        play.setBytesDownloaded(100)
        deliver()
        assertEquals(50, flow.status.progress?.percent)
    }

    @After fun close() = flow.stopObserving()

    protected suspend fun CoroutineScope.refreshDuring(
        request: PlayRequest = PlayRequest.Reconcile,
        action: suspend () -> Unit,
    ) {
        val snapshot = play.appUpdateInfo.result
        val reply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reply
        val query =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.refresh(false, PlayTestLauncher, request)
            }
        assertFalse(query.isCompleted)
        action()
        lookup = null
        reply.setResult(snapshot)
        query.join()
    }

    // A new window has no local transfer when it requests the initial Play snapshot.
    protected fun openWindow() {
        flow.stopObserving()
        flow = PlayUpdateFlow(manager)
        flow.observe()
    }

    protected fun withdraw() {
        play.setBytesDownloaded(150)
        play.downloadCompletes()
        play.setUpdateNotAvailable()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PlayUpdateDiscoveryTest : PlayUpdateOrderingFixture() {
    @Test
    fun completionDuringTheFirstCheckOffersRestart() = runTest {
        openWindow()
        refreshDuring {
            play.downloadCompletes()
            deliver()
        }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Install))
        assertEquals(0, submissions)
    }

    @Test
    fun failureDuringTheFirstCheckOffersAnotherDownload() = runTest {
        openWindow()
        refreshDuring {
            play.downloadFails()
            deliver()
        }
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        assertTrue(flow.status.accepts(PlayRequest.Download))
    }

    @Test
    fun cancellationDuringTheFirstCheckReturnsToTheOffer() = runTest {
        openWindow()
        refreshDuring {
            play.userCancelsDownload()
            deliver()
        }
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun theFirstCheckKeepsTheFurthestProgress() = runTest {
        openWindow()
        refreshDuring {
            play.setBytesDownloaded(125)
            play.setBytesDownloaded(150)
            shadowOf(Looper.getMainLooper()).idle()
            listener.onStateUpdate(events.removeLast())
            deliver()
        }
        assertEquals(75, flow.status.progress?.percent)
    }

    private suspend fun CoroutineScope.peerDownloadDuringCheck(
        request: PlayRequest,
        finish: () -> Unit,
    ) {
        play.userCancelsDownload()
        deliver()
        if (request == PlayRequest.Reconcile) openWindow()
        val other = PlayUpdateFlow(play)
        other.refresh(false, PlayTestLauncher)
        refreshDuring(request) {
            other.refresh(false, PlayTestLauncher, PlayRequest.Download)
            play.userAcceptsUpdate()
            play.downloadStarts()
            finish()
            deliver()
            assertFalse(flow.status.accepts(PlayRequest.Install))
        }
        assertFalse(play.isConfirmationDialogVisible)
        assertEquals(0, submissions)
    }

    @Test
    fun downloadStartedAfterTheFirstSnapshotIsVerifiedBeforeOfferingRestart() = runTest {
        peerDownloadDuringCheck(PlayRequest.Reconcile) { play.downloadCompletes() }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun peerCompletionDuringADownloadTapDoesNotReopenConsent() = runTest {
        peerDownloadDuringCheck(PlayRequest.Download) { play.downloadCompletes() }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun peerCancellationDuringADownloadTapDoesNotReopenConsent() = runTest {
        peerDownloadDuringCheck(PlayRequest.Download) { play.userCancelsDownload() }
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(flow.status.deliveryFailed)
    }

    @Test
    fun lateProgressFromAFailedDownloadCannotSwallowRetry() = runTest {
        play.setBytesDownloaded(150)
        play.downloadFails()
        shadowOf(Looper.getMainLooper()).idle()
        listener.onStateUpdate(events.removeLast())
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        refreshDuring(PlayRequest.Download) { deliver() }
        assertTrue(play.isConfirmationDialogVisible)
    }

    @Test
    fun aWithdrawnDownloadCannotReappearDuringTheFirstCheck() = runTest {
        openWindow()
        withdraw()
        refreshDuring { deliver() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayCheck.Current, flow.status.step)
        assertFalse(flow.status.hasUpdate)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PlayUpdateOrderingTest : PlayUpdateOrderingFixture() {
    @Test
    fun withdrawalBeforeLateProgressAndCompletion() = runTest {
        withdraw()
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayCheck.Current, flow.status.step)
        deliver()
        assertFalse(flow.status.hasUpdate)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun withdrawalDuringProgressAndCompletion() = runTest {
        withdraw()
        refreshDuring { deliver() }
        assertFalse(flow.status.hasUpdate)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun withdrawalAfterProgressAndCompletion() = runTest {
        withdraw()
        deliver()
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayCheck.Current, flow.status.step)
    }

    @Test
    fun anOlderDownloadSnapshotCannotUndoCompletion() = runTest {
        refreshDuring {
            play.downloadCompletes()
            deliver()
        }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    private fun deliverProgress() {
        shadowOf(Looper.getMainLooper()).idle()
        listener.onStateUpdate(events.removeFirst())
        assertEquals(75, flow.status.progress?.percent)
    }

    @Test
    fun progressForTheOldVersionCannotHideANewOffer() = runTest {
        play.setBytesDownloaded(150)
        play.userCancelsDownload()
        play.setUpdateAvailable(43)
        assertEquals(
            UpdateAvailability.UPDATE_AVAILABLE,
            play.appUpdateInfo.result.updateAvailability(),
        )
        refreshDuring { deliverProgress() }
        assertEquals(43, flow.status.versionCode)
        assertEquals(PlayCheck.Available, flow.status.step)
    }

    @Test
    fun aProgressNotificationCannotUndoANewerDownloadSnapshot() = runTest {
        play.setBytesDownloaded(150)
        play.downloadCompletes()
        refreshDuring { deliverProgress() }
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun lateProgressCannotMoveTheDownloadBackwards() = runTest {
        play.setBytesDownloaded(125)
        play.setBytesDownloaded(150)
        shadowOf(Looper.getMainLooper()).idle()
        listener.onStateUpdate(events.removeLast())
        deliver()
        assertEquals(75, flow.status.progress?.percent)
    }

    @Test
    fun lateCompletionCannotResubmitOrHideTheRestartFailure() = runTest {
        play.downloadCompletes()
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        fun install() =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.refresh(false, PlayTestLauncher, PlayRequest.Install)
            }
        val first = install()
        deliver()
        val pending = flow.status
        val second = install()
        restart.setException(InstallException(InstallErrorCode.ERROR_INTERNAL_ERROR))
        first.join()
        second.join()
        assertEquals(1, submissions)
        assertEquals(PlayDelivery.Installing, pending.step)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
    }

    @Test
    fun lateCompletionAfterTheRestartFailedDoesNotRemoveRetry() = runTest {
        play.downloadCompletes()
        flow.refresh(false, PlayTestLauncher)
        restart.setException(InstallException(InstallErrorCode.ERROR_INTERNAL_ERROR))
        flow.refresh(false, PlayTestLauncher, PlayRequest.Install)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        deliver()
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        assertFalse(flow.status.accepts(PlayRequest.Install))
    }

    @Test
    fun lateConsentCannotCancelAnExplicitRestart() = runTest {
        play.downloadCompletes()
        deliver()
        restart.setResult(null)
        refreshDuring(PlayRequest.Install) {
            flow.confirmationResult(ActivityResult(Activity.RESULT_OK, null))
        }
        assertEquals(1, submissions)
        assertEquals(PlayDelivery.Installing, flow.status.step)
    }

    private suspend fun startOtherDownload() {
        play.userCancelsDownload()
        deliver()
        play.setUpdateNotAvailable()
        flow.refresh(false, PlayTestLauncher)
        assertEquals(PlayCheck.Current, flow.status.step)
        val other = PlayUpdateFlow(play)
        play.setUpdateAvailable(43)
        other.refresh(false, PlayTestLauncher)
        other.refresh(false, PlayTestLauncher, PlayRequest.Download)
        assertTrue(play.isConfirmationDialogVisible)
        play.userAcceptsUpdate()
        play.downloadStarts()
    }

    @Test
    fun aConfirmedDownloadInAnotherWindowAppearsAfterWithdrawal() = runTest {
        startOtherDownload()
        play.downloadCompletes()
        deliver()
        assertEquals(43, flow.status.versionCode)
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun cancellationInAnotherWindowSupersedesPendingVerification() = runTest {
        startOtherDownload()
        val snapshot = play.appUpdateInfo.result
        val reply = TaskCompletionSource<AppUpdateInfo>()
        lookup = reply
        deliver()
        assertEquals(PlayCheck.Current, flow.status.step)
        play.userCancelsDownload()
        deliver()
        reply.setResult(snapshot)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayCheck.Current, flow.status.step)
    }
}
