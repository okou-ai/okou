package ai.okou.android.updates

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workspaceselection.R as SelectionR
import android.app.*
import android.content.*
import android.content.pm.PackageInstaller
import android.os.*
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import java.io.*
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowPackageInstaller

class UpdateRootApplication : TestOkouApplication() {
    val installs = ConcurrentLinkedQueue<CommittedUpdate>()
    var requestedUserAction: Int? = null
    var evictOnOpenWrite: File? = null
    internal val fixture =
        ControlledUpdates().apply {
            response = UpdateInfo(null, updateRelease("99.0.0"))
            heldCheck = CompletableDeferred()
        }
    override val updates by lazy {
        AppUpdates(fixture, MemoryUpdateStore(), installedVersion.name, Build.VERSION.SDK_INT)
    }

    override fun createAuthentication(): Authentication = TestAuthentication(AuthenticationState())
}

class CommittedUpdate(val payload: String, val status: IntentSender)

private fun CommittedUpdate.sendInstallerStatus(
    app: UpdateRootApplication,
    statusCode: Int,
    confirm: Intent? = null,
) =
    status.sendIntent(
        app,
        0,
        Intent().putExtra(PackageInstaller.EXTRA_STATUS, statusCode).apply {
            if (confirm != null) putExtra(Intent.EXTRA_INTENT, confirm)
        },
        null,
        null,
    )

@Implements(PackageInstaller.SessionParams::class)
class UpdateSessionParamsShadow {
    @Implementation
    fun setRequireUserAction(action: Int) {
        (RuntimeEnvironment.getApplication() as UpdateRootApplication).requestedUserAction = action
    }
}

// The default Robolectric shadow immediately sends an empty success broadcast.
@Implements(PackageInstaller.Session::class)
class UpdateSessionShadow : ShadowPackageInstaller.ShadowSession() {
    private val app = RuntimeEnvironment.getApplication() as UpdateRootApplication
    private val apk = ByteArrayOutputStream()
    private var submitted: CommittedUpdate? = null

    @Implementation
    public override fun openWrite(
        name: String,
        offsetBytes: Long,
        lengthBytes: Long,
    ): OutputStream {
        app.evictOnOpenWrite?.let { check(it.delete()) }
        return apk
    }

    @Implementation
    public override fun commit(statusReceiver: IntentSender) {
        assertFalse("Session.commit on main thread", Looper.getMainLooper().isCurrentThread)
        check(submitted == null)
        submitted = CommittedUpdate(apk.toString("UTF-8"), statusReceiver)
    }

    @Implementation
    public override fun close() {
        // A test can send a result only after the committing handle has been released.
        submitted?.let { app.installs.add(it) }
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS",
    application = UpdateRootApplication::class,
    shadows = [UpdateSessionShadow::class, UpdateSessionParamsShadow::class],
)
internal class UpdateInstallLifetimeTest : EmptyComposeFixture() {
    @Test
    fun androidCanReportFailureAfterTheLastActivityFinishes() {
        val app = RuntimeEnvironment.getApplication() as UpdateRootApplication
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        app.updates.use { updates ->
            val submitted =
                ActivityScenario.launch(MainActivity::class.java).use {
                    onIdle {
                        updates.requireUpdate(RequiredUpdate("99.0.0"))
                        app.fixture.heldCheck!!.complete(Unit)
                    }
                    compose.waitUntil(10_000) { updates.state.value.canDownload }
                    text("Download update").performClick()
                    app.fixture.transfer.complete(
                        File(app.cacheDir, "verified.apk").apply { writeText("verified package") },
                    )
                    waitIdle { app.installs.isNotEmpty() }
                    app.installs.remove()
                }
            submitted.sendInstallerStatus(app, PackageInstaller.STATUS_FAILURE_STORAGE)
            waitMainIdle { updates.state.value.problem == UpdateProblem.Install }
            assertTrue(updates.state.value.canInstall)
        }
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS",
    application = UpdateRootApplication::class,
    shadows = [UpdateSessionShadow::class, UpdateSessionParamsShadow::class],
)
internal abstract class UpdateRootTestFixture : MainActivityFixture() {
    protected val app
        get() = compose.activity.application as UpdateRootApplication

    @After fun closeUpdateOwner(): Unit = app.updates.close()

    protected fun waitForState(predicate: (UpdateUiState) -> Boolean) =
        compose.waitUntil(10_000) { predicate(app.updates.state.value) }

    protected fun completeCheck() = checkNotNull(app.fixture.heldCheck).complete(Unit)

    protected fun requireUpdate(version: String = "99.0.0") =
        app.updates.requireUpdate(RequiredUpdate(version))

    protected fun setCanInstall(allowed: Boolean) =
        shadowOf(app.packageManager).setCanRequestPackageInstalls(allowed)

    protected fun requireAndDownload(apkName: (UpdateRelease) -> String = { "install.apk" }): File {
        setCanInstall(false)
        completeCheck()
        requireUpdate()
        waitForState { it.canDownload }
        text("Download update").assertDisplayedAndClick()
        return finishDownload(apkName(checkNotNull(app.updates.state.value.candidate)))
    }

    protected fun Node.clickAction() = performSemanticsAction(SemanticsActions.OnClick)

    protected fun Node.focusAndEnter(verifyFocused: Boolean = true) {
        focus(assertSuccess = false)
        if (verifyFocused) assertIsFocused()
        press(Key.Enter)
    }

    /** A row of the version facts: its label, then its value. */
    protected fun fact(@StringRes label: Int, value: String) =
        node(
            SemanticsMatcher.expectValue(
                SemanticsProperties.Text,
                listOf(AnnotatedString(str(label)), AnnotatedString(value)),
            ),
        )

    protected fun installedDetailText() =
        fact(UiR.string.updates_fact_installed, app.installedVersion.name)

    protected fun finishDownload(name: String = "install.apk"): File {
        val file = File(app.cacheDir, "updates/$name")
        file.parentFile!!.mkdirs()
        file.writeText(name)
        app.fixture.transfer.complete(file)
        waitForState { it.canInstall }
        return file
    }

    protected fun nextInstall(): CommittedUpdate {
        val installs = app.installs
        waitIdle { installs.isNotEmpty() }
        return installs.remove()
    }

    protected fun CommittedUpdate.finish(result: Int) {
        sendInstallerStatus(app, result)
        waitIdle { app.updates.installation.attempt == null }
    }

    protected fun nextLaunch(): org.robolectric.shadows.ShadowActivity.IntentForResult {
        val shadow = shadowOf(compose.activity)
        waitIdle { shadow.peekNextStartedActivityForResult() != null }
        return checkNotNull(onIdle { shadow.nextStartedActivityForResult })
    }

    protected fun returnFrom(requestCode: Int) {
        compose.activityRule.scenario.onActivity {
            val handled =
                it.activityResultRegistry.dispatchResult(
                    requestCode,
                    Activity.RESULT_CANCELED,
                    null,
                )
            assertTrue(handled)
        }
    }

    protected fun assertNoPlatformLaunch(whilePaused: Boolean = false) {
        if (whilePaused) shadowOf(Looper.getMainLooper()).idle() else compose.waitForIdle()
        compose.runOnUiThread {
            assertTrue(app.installs.isEmpty())
            assertNull(shadowOf(compose.activity).peekNextStartedActivityForResult())
        }
    }
}

internal class UpdateRootTest : UpdateRootTestFixture() {
    @Test
    fun optionalDiscoveryLeavesTheRestoringRootInPlaceAcrossRecreation() {
        val restoring = desc(str(SelectionR.string.auth_restoring_session))
        val startupBounds = restoring.displayedBounds()
        assertFalse(app.updates.state.value.required)
        completeCheck()
        waitForState { it.available }
        assertEquals(startupBounds, restoring.bounds())
        recreate()
        assertEquals(startupBounds, restoring.displayedBounds())
        assertTrue(app.updates.state.value.available)
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp")
    fun authorizationDenialAndInstallerCancellationKeepThePackageForExplicitContinuation() {
        val apkName = requireAndDownload { "${it.sha256}.apk" }.name
        assertDisplayed("Allow update installation")
        text("Open Settings").performClick()
        val denied = nextLaunch()
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, denied.intent.action)
        assertEquals("package:${app.packageName}", denied.intent.dataString)
        returnFrom(denied.requestCode)
        assertDisplayed("Continue installation")
        assertNoPlatformLaunch()

        clickThrough("Continue installation", "Open Settings")
        val granted = nextLaunch()
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, granted.intent.action)
        recreate()
        setCanInstall(true)
        returnFrom(granted.requestCode)
        val install = nextInstall()
        assertEquals(apkName, install.payload)
        val expected = PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
        assertEquals(expected, app.requestedUserAction)
        install.finish(PackageInstaller.STATUS_FAILURE_STORAGE)
        assertDisplayed("Android couldn’t install the update.")
        text("Continue installation").assertEnabledAndClick()
        val retry = nextInstall()
        assertEquals(install.payload, retry.payload)
        retry.finish(PackageInstaller.STATUS_FAILURE_ABORTED)
        assertMissing("Android couldn’t install the update.")
        assertDisplayed("Continue installation")
        assertNoPlatformLaunch()
        assertTrue(app.updates.state.value.required)
        assertTrue(app.updates.state.value.transfer is UpdateTransfer.Ready)
        assertEquals(1, app.fixture.downloadedReleases.size)
    }
}

internal class RequiredUpdateRootTest : UpdateRootTestFixture() {
    @Test
    fun requiredPageShowsTheInstalledVersionAndAllowsImmediateCheckAndDownloadRetries() {
        val discovery = checkNotNull(app.fixture.heldCheck)
        val retryDiscovery = CompletableDeferred<Unit>()
        val limited = ApiFailure.Http(429, null, null, 60)
        completeOnExit(discovery, retryDiscovery) {
            requireUpdate()
            waitForState { it.required && it.check == UpdateCheck.Checking }
            assertDisplayed(
                text("Update Okou to continue"),
                installedDetailText(),
                text("Checking…"),
            )
            assertMissing(text("You are up to date"))
            onIdle {
                app.fixture.checkRejection = limited
                discovery.complete(Unit)
            }
            waitForState { it.check == UpdateCheck.Waiting }
            onIdle {
                app.fixture.checkRejection = null
                app.fixture.heldCheck = retryDiscovery
            }
            text("Retry check").assertEnabledAndClick()
            waitForState { it.check == UpdateCheck.Checking }
            text("Checking…").assertIsDisplayed()
            retryDiscovery.signalAndAwait { waitForState { it.canDownload } }
            val release = checkNotNull(app.updates.state.value.candidate)
            text("Download update").assertEnabledAndClick()
            onIdle { app.fixture.transfer.completeExceptionally(limited) }
            waitForState { it.transfer == UpdateTransfer.Waiting(release) }
            onIdle { app.fixture.transfer = CompletableDeferred() }
            text("Retry download").assertEnabledAndClick()
            waitForState { it.transfer == UpdateTransfer.Downloading(release) }
            text("Preparing…").assertIsDisplayed()
        }
    }
}
