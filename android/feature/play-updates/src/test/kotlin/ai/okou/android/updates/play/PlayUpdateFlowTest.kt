package ai.okou.android.updates.play

import android.app.Activity
import android.content.Intent
import android.content.IntentSender
import android.os.Looper
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayUpdateFlowTest {
    private val play = FakeAppUpdateManager(ApplicationProvider.getApplicationContext())
    private var flow = PlayUpdateFlow(play)
    private val launcher =
        object : ActivityResultLauncher<IntentSenderRequest>() {
            override val contract = StartIntentSenderForResult()

            override fun launch(input: IntentSenderRequest, options: ActivityOptionsCompat?) =
                error("Fake Play owns consent")

            override fun unregister() = Unit
        }

    @Before
    fun observe() {
        flow.observe()
        play.setUpdateAvailable(42)
    }

    @After fun close() = flow.stopObserving()

    private suspend fun checkOffer(required: Boolean = false) {
        flow.refresh(required, launcher)
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(play.isConfirmationDialogVisible)
        assertFalse(play.isImmediateFlowVisible)
    }

    private suspend fun startDownload() {
        flow.refresh(false, launcher, PlayRequest.Download)
        assertTrue(play.isConfirmationDialogVisible)
        play.userAcceptsUpdate()
        flow.confirmationResult(ActivityResult(Activity.RESULT_OK, null))
        play.downloadStarts()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayDelivery.Downloading, flow.status.step)
    }

    @Test
    fun consentProgressRecoveryAndExplicitRestart() = runTest {
        checkOffer()
        startDownload()
        assertNull(flow.status.progress?.percent)
        play.setTotalBytesToDownload(200)
        play.setBytesDownloaded(106)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(53, flow.status.progress?.percent)
        flow.refresh(false, launcher, PlayRequest.Download)
        assertFalse(play.isConfirmationDialogVisible)
        assertEquals(53, flow.status.progress?.percent)
        flow.stopObserving()
        play.downloadCompletes()
        assertEquals(PlayDelivery.Downloading, flow.status.step)

        flow = PlayUpdateFlow(play)
        flow.observe()
        flow.refresh(false, launcher)
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        assertFalse(play.isInstallSplashScreenVisible)
        flow.refresh(false, launcher, PlayRequest.Install)
        assertTrue(play.isInstallSplashScreenVisible)
        assertEquals(PlayDelivery.Installing, flow.status.step)
    }

    @Test
    fun requiredGateKeepsAnActiveFlexibleDownloadWhenImmediateIsUnavailable() = runTest {
        play.setUpdateAvailable(42, AppUpdateType.FLEXIBLE)
        checkOffer()
        startDownload()
        play.setTotalBytesToDownload(200)
        play.setBytesDownloaded(106)
        shadowOf(Looper.getMainLooper()).idle()

        flow.refresh(true, launcher)
        assertEquals(PlayDelivery.Downloading, flow.status.step)
        assertEquals(53, flow.status.progress?.percent)
        assertFalse(play.isImmediateFlowVisible)
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        flow.refresh(true, launcher)
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        assertFalse(play.isInstallSplashScreenVisible)
        flow.refresh(true, launcher, PlayRequest.Install)
        assertTrue(play.isInstallSplashScreenVisible)
    }

    @Test
    fun aFailedLookupAndLateConsentDoNotReplaceDownloadProgress() = runTest {
        checkOffer()
        startDownload()
        play.setTotalBytesToDownload(200)
        play.setBytesDownloaded(106)
        shadowOf(Looper.getMainLooper()).idle()
        play.setInstallErrorCode(InstallErrorCode.ERROR_INTERNAL_ERROR)
        flow.refresh(false, launcher)
        flow.confirmationResult(ActivityResult(Activity.RESULT_CANCELED, null))
        assertEquals(PlayCheck.Failed, flow.status.check)
        assertEquals(53, flow.status.progress?.percent)
        assertFalse(flow.status.deliveryFailed)
        play.setInstallErrorCode(InstallErrorCode.NO_ERROR)
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun cancellationIsQuietAndADownloadFailureCanBeRetried() = runTest {
        checkOffer()
        flow.refresh(false, launcher, PlayRequest.Download)
        play.userRejectsUpdate()
        flow.confirmationResult(ActivityResult(Activity.RESULT_CANCELED, null))
        assertEquals(PlayCheck.Available, flow.status.step)
        startDownload()
        play.downloadFails()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        startDownload()
        play.userCancelsDownload()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayCheck.Available, flow.status.step)
    }

    @Test
    fun aWithdrawnOfferClearsDownloadProgressOnReturn() = runTest {
        checkOffer()
        startDownload()
        play.setTotalBytesToDownload(200)
        play.setBytesDownloaded(100)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(50, flow.status.progress?.percent)

        play.setUpdateNotAvailable()
        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Current, flow.status.step)
        assertFalse(flow.status.hasUpdate)
        assertNull(flow.status.progress)
    }

    @Test
    fun aWithdrawnDownloadCannotRestartFromAnEarlierInstallAction() = runTest {
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayDelivery.Downloaded, flow.status.step)

        play.setUpdateNotAvailable()
        flow.refresh(false, launcher, PlayRequest.Install)
        assertFalse(play.isInstallSplashScreenVisible)
        assertEquals(PlayCheck.Current, flow.status.step)
        assertFalse(flow.status.hasUpdate)
    }

    @Test
    fun anOldDownloadActionCannotInstallACompletedUpdate() = runTest {
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        flow.refresh(false, launcher, PlayRequest.Download)
        assertFalse(play.isInstallSplashScreenVisible)
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    private suspend fun CoroutineScope.requestRestart(reply: Task<Void>): Job {
        flow.stopObserving()
        flow =
            PlayUpdateFlow(
                object : AppUpdateManager by play {
                    private var submitted = false

                    override fun completeUpdate(): Task<Void> {
                        assertFalse("Restart already submitted", submitted)
                        submitted = true
                        return reply
                    }
                },
            )
        flow.observe()
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
        return launch(start = CoroutineStart.UNDISPATCHED) {
            flow.refresh(false, launcher, PlayRequest.Install)
        }
    }

    @Test
    fun requiredGateWaitsForTheSubmittedRestartAndShowsItsFailure() = runTest {
        val result = TaskCompletionSource<Void>()
        val install = requestRestart(result.task)
        val gate = launch(start = CoroutineStart.UNDISPATCHED) { flow.refresh(true, launcher) }
        val pending = flow.status.step
        result.setException(InstallException(InstallErrorCode.ERROR_INTERNAL_ERROR))
        install.join()
        gate.join()
        assertEquals(PlayDelivery.Installing, pending)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        flow.refresh(true, launcher, PlayRequest.Check)
        assertEquals(PlayDelivery.Downloaded, flow.status.step)
    }

    @Test
    fun foregroundReturnRecoversTheRestartFailureAfterTheOriginalWaitWasCancelled() = runTest {
        val result = TaskCompletionSource<Void>()
        val install = requestRestart(result.task)
        assertEquals(PlayDelivery.Installing, flow.status.step)
        install.cancelAndJoin()
        result.setException(InstallException(InstallErrorCode.ERROR_DOWNLOAD_NOT_PRESENT))
        flow.refresh(false, launcher)
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        assertTrue(flow.status.deliveryFailed)
    }

    @Test
    fun returningAfterASuccessfulRestartRequestReadsBackTheLatestInstallState() = runTest {
        val result = TaskCompletionSource<Void>()
        requestRestart(result.task).cancelAndJoin()
        flow.stopObserving()
        play.completeUpdate()
        play.installCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        result.setResult(null)
        flow.observe()

        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Current, flow.status.step)
        assertFalse(flow.status.hasUpdate)
    }

    private suspend fun failInstall() {
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        flow.refresh(false, launcher, PlayRequest.Install)
        play.installFails()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
    }

    @Test
    fun failedInstallSurvivesForegroundReconciliationUntilTheUserChecksAgain() = runTest {
        failInstall()
        flow.refresh(false, launcher)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        play.setInstallErrorCode(InstallErrorCode.ERROR_INTERNAL_ERROR)
        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Failed, flow.status.check)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        assertTrue(flow.status.hasUpdate)
        play.setInstallErrorCode(InstallErrorCode.NO_ERROR)
        flow.refresh(false, launcher)
        assertEquals(PlayDelivery.InstallFailed, flow.status.step)
        flow.refresh(false, launcher, PlayRequest.Check)
        assertEquals(PlayCheck.Available, flow.status.step)
        assertFalse(play.isInstallSplashScreenVisible)
    }

    @Test
    fun aWithdrawnOfferClearsTheInstallationFailure() = runTest {
        failInstall()
        play.setUpdateNotAvailable()
        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Current, flow.status.step)
        assertFalse(flow.status.hasUpdate)
    }

    @Test
    fun aNewOfferDoesNotInheritThePreviousInstallationFailure() = runTest {
        failInstall()
        play.setUpdateAvailable(43)
        checkOffer()
    }

    @Test
    fun aMissingDownloadRequiresAnotherUserAction() = runTest {
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayDelivery.Downloaded, flow.status.step)

        // Another window tried to install the package while this one was stopped.
        flow.stopObserving()
        play.completeUpdate()
        play.installFails()
        shadowOf(Looper.getMainLooper()).idle()
        flow.observe()
        flow.refresh(false, launcher, PlayRequest.Install)
        assertEquals(PlayDelivery.DownloadFailed, flow.status.step)
        assertFalse(play.isConfirmationDialogVisible)
        assertFalse(play.isInstallSplashScreenVisible)
        startDownload()
    }

    private fun failedIntentSender(): ActivityResult {
        val data =
            Intent(StartIntentSenderForResult.ACTION_INTENT_SENDER_REQUEST)
                .putExtra(
                    StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION,
                    IntentSender.SendIntentException(),
                )
        return ActivityResult(Activity.RESULT_CANCELED, data)
    }

    @Test
    fun aFailedIntentSenderOffersTheStoreInsteadOfTreatingItAsAUserCancellation() = runTest {
        checkOffer()
        flow.refresh(false, launcher, PlayRequest.Download)
        flow.confirmationResult(failedIntentSender())
        assertEquals(PlayDelivery.StoreRequired, flow.status.step)
        flow.refresh(false, launcher)
        assertEquals(PlayDelivery.StoreRequired, flow.status.step)
        assertTrue(flow.status.deliveryFailed)
        assertTrue(flow.status.hasUpdate)
    }

    @Test
    fun consentFailureBeforeTheFirstLookupAfterRecreationSurvivesUntilTheOfferChanges() = runTest {
        // AndroidX can deliver the old activity's result before the new one resumes.
        flow.confirmationResult(failedIntentSender())
        assertEquals(PlayDelivery.StoreRequired, flow.status.step)
        flow.refresh(false, launcher)
        assertEquals(PlayDelivery.StoreRequired, flow.status.step)
        assertEquals(42, flow.status.versionCode)
        play.setUpdateAvailable(43)
        checkOffer()
    }

    @Test
    fun requiredConsentUsesImmediateAndDoesNotLoopAfterRejection() = runTest {
        checkOffer(required = true)
        flow.refresh(true, launcher, PlayRequest.Download)
        assertTrue(play.isImmediateFlowVisible)
        assertEquals(AppUpdateType.IMMEDIATE, play.typeForUpdateInProgress)
        play.userRejectsUpdate()
        flow.confirmationResult(ActivityResult(Activity.RESULT_CANCELED, null))
        checkOffer(required = true)
    }

    @Test
    fun immediateOnlyOfferStillIndicatesAnUpdateWithoutLaunchingConsent() = runTest {
        play.setUpdateAvailable(42, AppUpdateType.IMMEDIATE)
        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Store, flow.status.step)
        assertTrue(flow.status.hasUpdate)
        assertFalse(flow.status.deliveryFailed)
        assertFalse(play.isImmediateFlowVisible)
        assertFalse(play.isConfirmationDialogVisible)

        play.setUpdateNotAvailable()
        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Current, flow.status.step)
        assertFalse(flow.status.hasUpdate)
    }

    @Test
    fun aStoreFailureWhileRestartingIsADeliveryFailure() = runTest {
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        play.setInstallErrorCode(InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND)
        flow.refresh(false, launcher, PlayRequest.Install)
        assertEquals(PlayCheck.Store, flow.status.step)
        assertTrue(flow.status.deliveryFailed)
        assertFalse(play.isInstallSplashScreenVisible)
    }

    @Test
    fun unavailableStoreFailedCheckAndConfirmedCurrentAreDistinct() = runTest {
        play.setInstallErrorCode(InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND)
        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Store, flow.status.step)
        assertFalse(flow.status.hasUpdate)
        assertFalse(flow.status.deliveryFailed)
        play.setInstallErrorCode(InstallErrorCode.ERROR_INTERNAL_ERROR)
        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Failed, flow.status.step)
        play.setInstallErrorCode(InstallErrorCode.NO_ERROR)
        play.setUpdateNotAvailable()
        flow.refresh(false, launcher)
        assertEquals(PlayCheck.Current, flow.status.step)
    }
}
