package ai.okou.android.updates

import ai.okou.android.*
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.auth.*
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.compose.ui.test.*
import androidx.test.core.app.ActivityScenario
import java.io.*
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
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
        val updateRecord =
            UpdateRecord(
                installedVersion.name,
                UpdateInfo(null, latest),
                blocked = true,
                minimum = selected.version,
                checkedAt = System.currentTimeMillis(),
                target = selected,
            )
        val memoryUpdateStore = MemoryUpdateStore(updateRecord)
        AppUpdates(fixture, memoryUpdateStore, installedVersion.name, Build.VERSION.SDK_INT)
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
        text("Continue installation").assertDisplayedAndEnabled()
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
        text("Android couldn’t install the update.").scrollAndAssertDisplayed()
        install.assertDisplayedAndEnabled()
        assertTrue(installer.mySessions.isEmpty())
        assertTrue(app.cachedFile.isFile)
        assertTrue(app.fixture.downloadedReleases.isEmpty())
    }

    private fun offerLastKnownPackage() {
        app.fixture.downloaded = null
        app.fixture.heldRecovery!!.complete(Unit)
        compose.waitUntil(10_000) { app.updates.state.value.canDownload }
    }

    private fun assertPackageRejected() {
        text("This package can’t update this installation of Okou.").scrollAndAssertDisplayed()
        text("Retry check").assertIsEnabled()
        assertFalse(app.updates.state.value.canDownload)
    }

    private fun rejectDownload() {
        text("Download update").performClick()
        onIdle {
            app.fixture.transfer.completeExceptionally(UpdateException(UpdateProblem.Identity))
        }
        assertPackageRejected()
    }

    @Test
    fun aFailedCheckCannotHideRejectionOfTheLastKnownPackage() {
        offerLastKnownPackage()
        onIdle {
            app.fixture.failCheck = true
            app.updates.check()
        }
        text("Couldn’t check for updates.").scrollAndAssertDisplayed()
        rejectDownload()
        text("Couldn’t check for updates.").scrollAndAssertDisplayed()
    }

    @Test
    fun rejectedPackageRequiresACheckBeforeDownloadingItsReplacement() {
        offerLastKnownPackage()
        rejectDownload()

        onIdle { app.fixture.failCheck = true }
        text("Retry check").performClick()
        text("Couldn’t check for updates.").scrollAndAssertDisplayed()
        assertPackageRejected()
        onIdle { app.fixture.failCheck = false }
        text("Retry check").performClick()
        text("Couldn’t check for updates.").assertDoesNotExist()
        assertPackageRejected()

        val check = CompletableDeferred<Unit>()
        completeOnExit(check) {
            onIdle {
                app.fixture.heldCheck = check
                app.fixture.response = UpdateInfo(null, updateRelease("99.2.0"))
            }
            text("Retry check").assertEnabledAndClick()
            text("Checking…").assertIsDisplayed().assertHasNoClickAction()
            check.complete(Unit)
            compose.waitUntil(10_000) { app.updates.state.value.canDownload }
            text("99.2.0").scrollAndAssertDisplayed()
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
        text("Download update").assertIsDisplayed().assertEnabledAndClick()
        compose.waitUntil(10_000) { app.fixture.downloadedReleases.isNotEmpty() }
        assertEquals(listOf(app.latest), app.fixture.downloadedReleases)
        text("Preparing…").assertIsDisplayed().assertHasNoClickAction()
        assertTrue(app.updates.state.value.required)
    }
}

@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
internal class RejectedUpdateRecoveryRootTest : EmptyComposeFixture() {
    @Test
    fun recreatedUpdaterKeepsRejectedPackageUnavailableUntilAReplacementArrives() {
        val app = RuntimeEnvironment.getApplication() as TestOkouApplication
        val rejected = updateRelease("99.1.0")
        val replacement = updateRelease("99.2.0")
        val store = MemoryUpdateStore()
        val initialService = ControlledUpdates().apply { response = UpdateInfo(null, rejected) }
        AppUpdates(initialService, store, app.installedVersion.name, Build.VERSION.SDK_INT).use {
            initial ->
            initial.requireUpdate(RequiredUpdate(rejected.version))
            waitMainIdle { initial.state.value.canDownload }
            assertTrue(initial.download(rejected))
            waitMainIdle { initial.state.value.transfer is UpdateTransfer.Downloading }
            initialService.transfer.completeExceptionally(UpdateException(UpdateProblem.Identity))
            waitMainIdle { store.record?.rejected == UpdateRejection(rejected) }
        }

        val recreatedService = ControlledUpdates().apply { response = UpdateInfo(null, rejected) }
        AppUpdates(recreatedService, store, app.installedVersion.name, Build.VERSION.SDK_INT).use {
            recreated ->
            app.updateOwner = recreated
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    compose.waitUntil(10_000) {
                        !recreated.state.value.preparing &&
                            recreated.state.value.problem == UpdateProblem.Identity
                    }
                    text("This package can’t update this installation of Okou.")
                        .scrollAndAssertDisplayed()
                    text("Retry check").assertDisplayedAndEnabled()
                    assertMissing("Download update", "Retry download")
                    assertFalse(recreated.state.value.canDownload)
                    assertFalse(recreated.download(rejected))
                    assertEquals(0, recreatedService.checks)
                    assertTrue(recreatedService.downloadedReleases.isEmpty())

                    onIdle { recreatedService.failCheck = true }
                    text("Retry check").performClick()
                    text("Couldn’t check for updates.").scrollAndAssertDisplayed()
                    text("This package can’t update this installation of Okou.")
                        .scrollAndAssertDisplayed()
                    text("Retry check").assertIsEnabled()
                    assertMissing("Download update", "Retry download")

                    onIdle { recreatedService.failCheck = false }
                    text("Retry check").performClick()
                    text("Couldn’t check for updates.").assertDoesNotExist()
                    text("This package can’t update this installation of Okou.")
                        .scrollAndAssertDisplayed()
                    text("Retry check").assertIsEnabled()
                    assertFalse(recreated.download(rejected))
                    assertTrue(recreatedService.downloadedReleases.isEmpty())

                    onIdle { recreatedService.response = UpdateInfo(null, replacement) }
                    text("Retry check").assertEnabledAndClick()
                    compose.waitUntil(10_000) { recreated.state.value.canDownload }
                    text("99.2.0").scrollAndAssertDisplayed()
                    text("Download update").assertIsEnabled()
                    assertTrue(recreatedService.downloadedReleases.isEmpty())
                }
            } finally {
                app.updateOwner = null
            }
        }
    }
}
