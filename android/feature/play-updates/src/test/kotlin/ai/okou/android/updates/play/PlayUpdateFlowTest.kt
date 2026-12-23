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
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallErrorCode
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
        assertEquals(PlayPhase.Available, flow.phase)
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
        assertEquals(PlayPhase.Downloading, flow.phase)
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
        assertEquals(PlayPhase.Downloading, flow.phase)

        flow = PlayUpdateFlow(play)
        flow.observe()
        flow.refresh(false, launcher)
        assertEquals(PlayPhase.Downloaded, flow.phase)
        assertFalse(play.isInstallSplashScreenVisible)
        flow.refresh(false, launcher, PlayRequest.Install)
        assertTrue(play.isInstallSplashScreenVisible)
        assertEquals(PlayPhase.Installing, flow.phase)
    }

    @Test
    fun cancellationIsQuietAndADownloadFailureCanBeRetried() = runTest {
        checkOffer()
        flow.refresh(false, launcher, PlayRequest.Download)
        play.userRejectsUpdate()
        flow.confirmationResult(ActivityResult(Activity.RESULT_CANCELED, null))
        assertEquals(PlayPhase.Available, flow.phase)
        startDownload()
        play.downloadFails()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayPhase.DownloadFailed, flow.phase)
        startDownload()
        play.userCancelsDownload()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayPhase.Available, flow.phase)
    }

    @Test
    fun anOldDownloadActionCannotInstallACompletedUpdate() = runTest {
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayPhase.Downloaded, flow.phase)
        flow.refresh(false, launcher, PlayRequest.Download)
        assertFalse(play.isInstallSplashScreenVisible)
        assertEquals(PlayPhase.Downloaded, flow.phase)
    }

    @Test
    fun failedInstallSurvivesForegroundReconciliationUntilTheUserChecksAgain() = runTest {
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        flow.refresh(false, launcher, PlayRequest.Install)
        play.installFails()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayPhase.InstallFailed, flow.phase)

        flow.refresh(false, launcher)
        assertEquals(PlayPhase.InstallFailed, flow.phase)
        flow.refresh(false, launcher, PlayRequest.Check)
        assertEquals(PlayPhase.Available, flow.phase)
        assertFalse(play.isInstallSplashScreenVisible)
    }

    @Test
    fun aMissingDownloadRequiresAnotherUserAction() = runTest {
        checkOffer()
        startDownload()
        play.downloadCompletes()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlayPhase.Downloaded, flow.phase)

        // Another window tried to install the package while this one was stopped.
        flow.stopObserving()
        play.completeUpdate()
        play.installFails()
        shadowOf(Looper.getMainLooper()).idle()
        flow.observe()
        flow.refresh(false, launcher, PlayRequest.Install)
        assertEquals(PlayPhase.DownloadFailed, flow.phase)
        assertFalse(play.isConfirmationDialogVisible)
        assertFalse(play.isInstallSplashScreenVisible)
        startDownload()
    }

    @Test
    fun aFailedIntentSenderOffersTheStoreInsteadOfTreatingItAsAUserCancellation() = runTest {
        checkOffer()
        flow.refresh(false, launcher, PlayRequest.Download)
        val data =
            Intent(StartIntentSenderForResult.ACTION_INTENT_SENDER_REQUEST)
                .putExtra(
                    StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION,
                    IntentSender.SendIntentException(),
                )
        flow.confirmationResult(ActivityResult(Activity.RESULT_CANCELED, data))
        assertEquals(PlayPhase.Store, flow.phase)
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
        assertEquals(PlayPhase.Store, flow.phase)
        assertTrue(flow.status.hasUpdate)
        assertFalse(flow.status.deliveryFailed)
        assertFalse(play.isImmediateFlowVisible)
        assertFalse(play.isConfirmationDialogVisible)

        play.setUpdateNotAvailable()
        flow.refresh(false, launcher)
        assertEquals(PlayPhase.Current, flow.phase)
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
        assertEquals(PlayPhase.Store, flow.phase)
        assertTrue(flow.status.deliveryFailed)
        assertFalse(play.isInstallSplashScreenVisible)
    }

    @Test
    fun unavailableStoreFailedCheckAndConfirmedCurrentAreDistinct() = runTest {
        play.setInstallErrorCode(InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND)
        flow.refresh(false, launcher)
        assertEquals(PlayPhase.Store, flow.phase)
        assertFalse(flow.status.hasUpdate)
        assertFalse(flow.status.deliveryFailed)
        play.setInstallErrorCode(InstallErrorCode.ERROR_INTERNAL_ERROR)
        flow.refresh(false, launcher)
        assertEquals(PlayPhase.CheckFailed, flow.phase)
        play.setInstallErrorCode(InstallErrorCode.NO_ERROR)
        play.setUpdateNotAvailable()
        flow.refresh(false, launcher)
        assertEquals(PlayPhase.Current, flow.phase)
    }
}
