package ai.okou.android.updates

import ai.okou.android.MainActivityFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.completeOnExit
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPackageInstaller

@Implements(PackageInstaller.Session::class)
class FullStorageSession : ShadowPackageInstaller.ShadowSession() {
    @Implementation
    public override fun openWrite(
        name: String,
        offsetBytes: Long,
        lengthBytes: Long,
    ): OutputStream = throw IOException("No space for installation")
}

class UpdateRecoveryApplication : TestOkouApplication() {
    internal val selected = updateRelease("99.0.0")
    internal val latest = updateRelease("99.1.0")
    internal val fixture =
        ControlledUpdates().apply {
            heldRecovery = CompletableDeferred()
            response = UpdateInfo(null, latest)
        }
    internal val cachedFile by lazy {
        File(cacheDir, "updates/recovered.apk").apply {
            parentFile!!.mkdirs()
            writeText("Verified package service fixture")
        }
    }
    override val updates by lazy {
        fixture.downloaded = cachedFile
        AppUpdates(
            fixture,
            MemoryUpdateStore(
                UpdateRecord(
                    installedVersion.name,
                    UpdateInfo(null, latest),
                    blocked = true,
                    minimum = selected.version,
                    checkedAt = System.currentTimeMillis(),
                    target = selected,
                ),
            ),
            installedVersion.name,
            Build.VERSION.SDK_INT,
        )
    }

    override fun createAuthentication(): Authentication = TestAuthentication(AuthenticationState())
}

@Config(sdk = [35], qualifiers = "en-rUS", application = UpdateRecoveryApplication::class)
internal class UpdateRecoveryRootTest : MainActivityFixture() {
    private val app
        get() = compose.activity.application as UpdateRecoveryApplication

    @After
    fun closeOwner() {
        app.fixture.heldRecovery!!.complete(Unit)
        app.updates.close()
        app.cachedFile.delete()
    }

    @Test
    fun recoveryKeepsPackageIdentityAndControlsUnavailableAcrossRecreation() {
        text("Preparing…").assertIsDisplayed().assertHasNoClickAction()
        text("99.0.0").assertExists()
        assertMissing("Download update", "Allow update installation")
        compose.activityRule.scenario.recreate()
        text("Preparing…").assertIsDisplayed().assertHasNoClickAction()
        app.fixture.heldRecovery!!.complete(Unit)
        compose.waitUntil(10_000) { app.updates.state.value.canInstall }
        text("99.0.0").assertExists()
        text("Continue installation").assertIsDisplayed().assertIsEnabled()
        assertMissing("Allow update installation")
        assertTrue(app.fixture.downloadedReleases.isEmpty())
        assertTrue(app.updates.state.value.required)
    }

    @Test
    @Config(shadows = [FullStorageSession::class])
    fun failedStagingReleasesTheSessionAndKeepsTheRecoveredApkForRetry() {
        val installer = app.packageManager.packageInstaller
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        app.fixture.heldRecovery!!.complete(Unit)
        compose.waitUntil(10_000) { app.updates.state.value.canInstall }
        val install = text("Continue installation")
        install.performClick()
        compose.waitUntil(10_000) { app.updates.state.value.problem == UpdateProblem.Install }
        text("Android couldn’t install the update.").performScrollTo().assertIsDisplayed()
        install.assertIsDisplayed().assertIsEnabled()
        assertTrue(installer.mySessions.isEmpty())
        assertTrue(app.cachedFile.isFile)
        assertTrue(app.fixture.downloadedReleases.isEmpty())
    }

    private fun offerLastKnownPackage() {
        app.fixture.downloaded = null
        app.fixture.heldRecovery!!.complete(Unit)
        compose.waitUntil(10_000) { app.updates.state.value.canDownload }
    }

    private fun rejectDownload() {
        text("Download update").performClick()
        compose.runOnIdle {
            app.fixture.transfer.completeExceptionally(UpdateException(UpdateProblem.Identity))
        }
        text("This package can’t update this installation of Okou.").assertIsDisplayed()
        text("Retry check").assertIsEnabled()
        assertFalse(app.updates.state.value.canDownload)
    }

    @Test
    fun aFailedCheckCannotHideRejectionOfTheLastKnownPackage() {
        offerLastKnownPackage()
        compose.runOnIdle {
            app.fixture.failCheck = true
            app.updates.check()
        }
        text("Couldn’t check for updates.").assertIsDisplayed()
        rejectDownload()
        text("Couldn’t check for updates.").assertIsDisplayed()
    }

    @Test
    fun rejectedPackageRequiresACheckBeforeDownloadingItsReplacement() {
        offerLastKnownPackage()
        rejectDownload()

        compose.runOnIdle { app.fixture.failCheck = true }
        text("Retry check").performClick()
        text("Couldn’t check for updates.").assertIsDisplayed()
        text("This package can’t update this installation of Okou.").assertIsDisplayed()
        assertFalse(app.updates.state.value.canDownload)
        compose.runOnIdle { app.fixture.failCheck = false }
        text("Retry check").performClick()
        text("Couldn’t check for updates.").assertDoesNotExist()
        text("This package can’t update this installation of Okou.").assertIsDisplayed()
        assertFalse(app.updates.state.value.canDownload)

        val check = CompletableDeferred<Unit>()
        completeOnExit(check) {
            compose.runOnIdle {
                app.fixture.heldCheck = check
                app.fixture.response = UpdateInfo(null, updateRelease("99.2.0"))
            }
            text("Retry check").assertIsEnabled().performClick()
            text("Checking…").assertIsDisplayed().assertHasNoClickAction()
            check.complete(Unit)
            compose.waitUntil(10_000) { app.updates.state.value.canDownload }
            text("New version: 99.2.0").assertIsDisplayed()
            text("Download update").assertIsEnabled()
            assertEquals(listOf(app.latest), app.fixture.downloadedReleases)
        }
    }

    @Test
    fun missingRecoveredPackageOffersTheLatestDownloadAfterPreparation() {
        text("Preparing…").assertIsDisplayed().assertHasNoClickAction()
        app.cachedFile.delete()
        app.fixture.downloaded = null
        app.fixture.heldRecovery!!.complete(Unit)
        compose.waitUntil(10_000) { app.updates.state.value.canDownload }
        text("99.1.0").assertExists()
        assertMissing("The download was interrupted.")
        text("Download update").assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitUntil(10_000) { app.fixture.downloadedReleases.isNotEmpty() }
        assertEquals(listOf(app.latest), app.fixture.downloadedReleases)
        text("Preparing…").assertIsDisplayed().assertHasNoClickAction()
        assertTrue(app.updates.state.value.required)
    }
}
