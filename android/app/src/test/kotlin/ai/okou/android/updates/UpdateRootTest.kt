package ai.okou.android.updates

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.MainActivity
import ai.okou.android.MainActivityComposeFixture
import ai.okou.android.R
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.bounds
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.feature.updates.R as UpdatesR
import ai.okou.android.focus
import ai.okou.android.hasAny
import ai.okou.android.node
import ai.okou.android.press
import ai.okou.android.recreate
import ai.okou.android.str
import ai.okou.android.tag
import ai.okou.android.testAuthenticationState
import ai.okou.android.text
import ai.okou.android.waitIdle
import ai.okou.android.withKeyboardInput
import ai.okou.android.withQualifiers
import ai.okou.android.withTestFontScale
import android.app.Activity
import android.app.LocaleManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.LocaleList
import android.os.Looper
import android.provider.Settings
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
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

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS",
    application = UpdateRootApplication::class,
    shadows = [UpdateSessionShadow::class, UpdateSessionParamsShadow::class],
)
internal class UpdateInstallLifetimeTest : ComposeRuleFixture {
    @get:Rule override val compose = createEmptyComposeRule()

    @Test
    fun androidCanReportFailureAfterTheLastActivityFinishes() {
        val app = RuntimeEnvironment.getApplication() as UpdateRootApplication
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        app.updates.use { updates ->
            val submitted =
                ActivityScenario.launch(MainActivity::class.java).use {
                    compose.runOnIdle {
                        updates.requireUpdate(RequiredUpdate("99.0.0"))
                        app.fixture.heldCheck!!.complete(Unit)
                    }
                    compose.waitUntil(10_000) { updates.state.value.canDownload }
                    text("Download update").performClick()
                    app.fixture.transfer.complete(
                        File(app.cacheDir, "verified.apk").apply {
                            writeText("verified package")
                        },
                    )
                    waitIdle { app.installs.isNotEmpty() }
                    app.installs.remove()
                }
            submitted.sendInstallerStatus(app, PackageInstaller.STATUS_FAILURE_STORAGE)
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                updates.state.value.problem == UpdateProblem.Install
            }
            assertTrue(updates.state.value.canInstall)
        }
    }
}

internal abstract class UpdateRootTestFixture : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()
    protected val app
        get() = compose.activity.application as UpdateRootApplication

    @After
    fun closeUpdateOwner() {
        app.updates.close()
    }

    protected fun withFontScale(scale: Float, block: () -> Unit) =
        withTestFontScale(scale, recreate = { recreate() }, block = block)

    protected fun waitForState(predicate: (UpdateUiState) -> Boolean) {
        compose.waitUntil(10_000) { predicate(app.updates.state.value) }
    }

    protected fun completeCheck() = checkNotNull(app.fixture.heldCheck).complete(Unit)

    protected fun requireUpdate(version: String = "99.0.0") =
        app.updates.requireUpdate(RequiredUpdate(version))

    protected fun setCanInstall(allowed: Boolean) =
        shadowOf(app.packageManager).setCanRequestPackageInstalls(allowed)

    protected fun strText(@StringRes id: Int, vararg args: Any, unmerged: Boolean = false) =
        text(str(id, *args), useUnmergedTree = unmerged)

    protected fun detailStr(@StringRes id: Int, vararg args: Any) = updateDetailText(str(id, *args))

    protected fun requireAndDownload(
        canInstall: Boolean = false,
        apkName: (UpdateRelease) -> String = { "install.apk" },
    ): File {
        setCanInstall(canInstall)
        completeCheck()
        requireUpdate()
        waitForState { it.canDownload }
        text("Download update").assertIsDisplayed().performClick()
        return finishDownload(apkName(checkNotNull(app.updates.state.value.candidate)))
    }

    protected fun openUpdateDetails() {
        openUpdateSettings()
        updateSettingsRow().performScrollTo().performClick()
    }

    protected fun captureShortDetailChrome(): (Boolean) -> Unit {
        val heading = updateDetailsHeading()
        val close = updateDetailText("Close")
        val installed = installedDetailText()
        val headingBounds = heading.displayedBounds()
        val closeBounds = close.displayedBounds()
        val installedBounds = installed.displayedBounds()
        return { exactInstalled ->
            val currentInstalled = installed.displayedBounds()
            if (exactInstalled) assertEquals(installedBounds, currentInstalled)
            else assertEquals(installedBounds.top, currentInstalled.top)
            assertEquals(headingBounds, heading.bounds())
            assertEquals(closeBounds, close.bounds())
        }
    }

    protected fun SemanticsNodeInteraction.displayedBounds() = assertIsDisplayed().bounds()

    protected fun SemanticsNodeInteraction.clickAction() =
        performSemanticsAction(SemanticsActions.OnClick)

    protected fun SemanticsNodeInteraction.focusAndEnter(verifyFocused: Boolean = true) {
        focus(assertSuccess = false)
        if (verifyFocused) assertIsFocused()
        press(Key.Enter)
    }

    protected fun SemanticsNodeInteraction.pageScroll(
        key: Key,
        scroll: ScrollAxisRange,
        settled: (Float) -> Boolean,
    ) {
        press(key)
        compose.waitUntil(5_000) { settled(scroll.value()) }
    }

    protected fun openUpdateSettings() {
        compose.runOnIdle {
            (app.authentication as TestAuthentication).state.value = testAuthenticationState()
        }
        val settings = str(R.string.settings)
        val more = str(UiR.string.chat_more_actions)
        compose.waitUntil(10_000) {
            hasAny(hasContentDescription(settings)) || hasAny(hasContentDescription(more))
        }
        if (hasAny(hasContentDescription(settings))) {
            desc(settings).performClick()
        } else {
            desc(more).performClick()
            text(settings).performClick()
        }
    }

    protected fun updateSettingsRow() =
        node(hasText(str(UiR.string.updates_title)) and hasClickAction())

    protected fun updateDetailText(label: String) =
        node(SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(AnnotatedString(label))))

    /** A row of the version facts: its label, then its value. */
    protected fun fact(@StringRes label: Int, value: String) =
        node(
            SemanticsMatcher.expectValue(
                SemanticsProperties.Text,
                listOf(AnnotatedString(str(label)), AnnotatedString(value)),
            ),
        )

    protected fun installedDetailText() =
        fact(UpdatesR.string.updates_fact_installed, app.installedVersion.name)

    protected fun updateDetailsHeading() =
        node(
            hasText(str(UiR.string.updates_title)) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
        )

    protected fun allowInstallAndDiscoverUpdate() {
        setCanInstall(true)
        completeCheck()
        waitForState { it.canDownload }
    }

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
        return checkNotNull(compose.runOnIdle { shadow.nextStartedActivityForResult })
    }

    protected fun returnFrom(requestCode: Int) {
        compose.activityRule.scenario.onActivity {
            assertTrue(
                it.activityResultRegistry.dispatchResult(
                    requestCode,
                    Activity.RESULT_CANCELED,
                    null,
                ),
            )
        }
    }

    protected fun assertDeferredUntilResume(expectedProgress: Int, deliver: () -> Unit) {
        val scenario = compose.activityRule.scenario
        val updates = app.updates
        val installation = updates.installation
        // A paused, visible Activity can still recompose and exercise the foreground guard.
        scenario.moveToState(Lifecycle.State.STARTED)
        val previous = compose.runOnUiThread { checkNotNull(installation.attempt) }
        deliver()
        // Both staging and confirmation cross the IO dispatcher before the owner sees them.
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnUiThread { installation.attempt !== previous }
        }
        compose.mainClock.advanceTimeByFrame()
        assertNoPlatformLaunch(whilePaused = true)
        compose.runOnUiThread {
            assertEquals(expectedProgress, installation.progressLabel(updates.state.value))
        }
        scenario.moveToState(Lifecycle.State.RESUMED)
    }

    protected fun assertNoPlatformLaunch(whilePaused: Boolean = false) {
        if (whilePaused) shadowOf(Looper.getMainLooper()).idle() else compose.waitForIdle()
        compose.runOnUiThread {
            assertTrue(app.installs.isEmpty())
            assertNull(shadowOf(compose.activity).peekNextStartedActivityForResult())
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS",
    application = UpdateRootApplication::class,
    shadows = [UpdateSessionShadow::class, UpdateSessionParamsShadow::class],
)
internal class UpdateRootTest : UpdateRootTestFixture() {
    @Test
    fun optionalDiscoveryLeavesTheRestoringRootInPlaceAcrossRecreation() {
        val restoring = desc(str(R.string.auth_restoring_session))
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
    @Config(qualifiers = "en-rUS-w360dp-h700dp")
    fun settingsUpdateStatusStaysInlineAboveTheGroupWidthThreshold() {
        completeCheck()
        waitForState { it.available }
        openUpdateSettings()
        updateSettingsRow().performScrollTo()
        val title = strText(UiR.string.updates_title, unmerged = true).displayedBounds()
        val status = strText(UpdatesR.string.updates_needed, unmerged = true).displayedBounds()
        assertEquals(
            ((title.top + title.bottom) / 2).value,
            ((status.top + status.bottom) / 2).value,
            1f,
        )
    }

    @Test
    fun closingDetailsKeepsTheTransferRunningAndRequiredGateUsesTheSameProgress() {
        completeCheck()
        waitForState { it.available }
        openUpdateDetails()
        fact(UpdatesR.string.updates_fact_available, "99.0.0").assertExists()
        text("Download update").clickAction()
        compose.waitUntil(10_000) { app.fixture.progress != null }
        app.fixture.progress!!(617)
        updateDetailText("Downloading · 50%").assertExists()
        text("Close").clickAction()
        assertTrue(app.updates.state.value.transfer is UpdateTransfer.Downloading)
        requireUpdate()
        waitForState { it.required }
        text("Update Okou to continue").assertExists()
        text("Downloading · 50%").assertExists()
        assertMissing(strText(UpdatesR.string.updates_unavailable), text("Settings"))
        recreate()
        text("Update Okou to continue").assertExists()
        text("Downloading · 50%").assertExists()
        assertMissing(text("Sign out"))
    }

    @Test
    fun detailsKeepKeyboardFocusThroughProgressAndLeaveItOnCloseAfterMoving() =
        compose.withKeyboardInput {
            val release = updateRelease("99.0.0")
            app.fixture.response = UpdateInfo(null, release.copy(minimumSdk = 36))
            completeCheck()
            waitForState { it.available }
            openUpdateDetails()
            val recheck = CompletableDeferred<Unit>()
            compose.runOnIdle {
                app.fixture.heldCheck = recheck
                app.fixture.response = UpdateInfo(null, release)
            }
            text("Check versions").focusAndEnter()
            updateDetailText("Checking…").assertIsFocused().assertHasNoClickAction()
            recheck.complete(Unit)
            waitForState { it.canDownload }
            updateDetailText("Download update").assertIsFocused().press(Key.Enter)
            updateDetailText("Preparing…")
                .assertIsFocused()
                .assertHasNoClickAction()
                .press(Key.DirectionLeft)
            val close = updateDetailText("Close").assertIsFocused()
            app.fixture.transfer.completeExceptionally(IOException("download failed"))
            waitForState { it.transfer is UpdateTransfer.Failed }
            updateDetailText("Retry download").assertIsEnabled()
            close.assertIsFocused()
        }

    @Test
    fun updateToolbarRestoresKeyboardFocusAfterClosingDetails() = compose.withKeyboardInput {
        compose.runOnIdle {
            (app.authentication as TestAuthentication).state.value = testAuthenticationState()
            app.fixture.response =
                UpdateInfo(
                    null,
                    updateRelease("99.0.0").copy(minimumSdk = Build.VERSION.SDK_INT + 1L),
                )
        }
        completeCheck()
        waitForState { it.available }
        val toolbar = desc(str(UpdatesR.string.updates_android_unsupported))
        assertEquals(
            str(UiR.string.updates_title),
            toolbar.fetchSemanticsNode().config[SemanticsActions.OnClick].label,
        )
        toolbar.focusAndEnter()
        updateDetailsHeading().assertIsDisplayed()
        updateDetailText("Close").focusAndEnter(verifyFocused = false)
        assertMissing(updateDetailsHeading())
        toolbar.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h450dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun detailsKeepTheSameActionBoundsWithLargeTextThroughDownloadAndReady() {
        withFontScale(2f) {
            setCanInstall(false)
            completeCheck()
            waitForState { it.canDownload }
            openUpdateSettings()
            val openDetails = updateSettingsRow()
            openDetails.performScrollTo().performClick()
            val title = updateDetailsHeading()
            val update = text("Download update")
            val titleBounds = title.displayedBounds()
            val actionBounds = update.displayedBounds()
            update.clickAction()
            compose.waitUntil(10_000) { app.fixture.progress != null }
            app.fixture.progress!!(617)
            val progress =
                node(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ProgressBarRangeInfo,
                        ProgressBarRangeInfo(0.5f, 0f..1f),
                    ),
                )
            assertEquals(actionBounds, progress.displayedBounds())
            assertEquals(titleBounds, title.bounds())
            text("Close").clickAction()
            finishDownload()
            text("Allow update installation").assertIsDisplayed()
            text("Later").performClick()
            assertNoPlatformLaunch()
            openDetails.performScrollTo().performClick()
            assertEquals(actionBounds, updateDetailText("Continue installation").displayedBounds())
            assertEquals(titleBounds, title.bounds())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun extremelyShortUpdateDetailsKeepTheReaderAndActionsReachableOnFailure() =
        compose.withKeyboardInput {
            allowInstallAndDiscoverUpdate()
            openUpdateDetails()
            updateDetailsHeading().assertIsDisplayed()
            withQualifiers("en-rUS-w360dp-h160dp") {
                withFontScale(2f) {
                    val header = tag("compact-panel-top-app-bar")
                    val headerBounds = header.displayedBounds()
                    val title = updateDetailsHeading().assertIsDisplayed()
                    val installed = str(UpdatesR.string.updates_fact_installed)
                    val reader = node(hasScrollAction() and hasAnyDescendant(hasText(installed)))
                    reader.focus(assertSuccess = false).assertIsFocused()
                    val scroll =
                        reader
                            .fetchSemanticsNode()
                            .config[SemanticsProperties.VerticalScrollAxisRange]
                    val initialOffset = scroll.value()
                    reader.pageScroll(Key.PageDown, scroll) { it > initialOffset }
                    assertEquals(headerBounds, header.bounds())
                    reader.pageScroll(Key.PageUp, scroll) { it == initialOffset }
                    reader.pageScroll(Key.PageDown, scroll) { it > initialOffset }
                    val readingOffset = scroll.value()
                    compose.runOnIdle {
                        app.fixture.failCheck = true
                        app.updates.check()
                    }
                    val error = detailStr(UpdatesR.string.updates_error_check).assertExists()
                    assertEquals(readingOffset, scroll.value())
                    assertEquals(headerBounds, header.bounds())
                    reader.assertIsFocused()
                    error.performScrollTo().assertIsDisplayed()
                    detailStr(UpdatesR.string.updates_download)
                        .performScrollTo()
                        .assertIsDisplayed()
                        .assertIsEnabled()
                    detailStr(UiR.string.updates_close)
                        .performScrollTo()
                        .assertIsDisplayed()
                        .performClick()
                    assertMissing(title)
                }
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h200dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun updateDetailsTooShortToPinTheActionsScrollToThem() {
        withFontScale(1.5f) {
            app.fixture.response = UpdateInfo(null, updateRelease("99.0.0"))
            completeCheck()
            waitForState { it.canDownload }
            openUpdateDetails()
            installedDetailText().performScrollTo().assertIsDisplayed()
            updateDetailText("Download update").performScrollTo().assertIsDisplayed()
            updateDetailText("Close").performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h300dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortUpdateDetailsKeepTheCurrentVersionInViewOnFailure() {
        withFontScale(1.5f) {
            app.fixture.response = UpdateInfo(null, updateRelease("99.0.0").copy(minimumSdk = 36))
            completeCheck()
            waitForState { it.available }
            openUpdateDetails()
            val assertChromeStationary = captureShortDetailChrome()
            val check = updateDetailText("Check versions")
            val checkBounds = check.displayedBounds()
            compose.runOnIdle { app.fixture.failCheck = true }
            check.performClick()
            val error = detailStr(UpdatesR.string.updates_error_check).assertExists()
            assertEquals(
                LiveRegionMode.Polite,
                error.fetchSemanticsNode().config[SemanticsProperties.LiveRegion],
            )
            val retry = updateDetailText("Retry check").assertIsDisplayed().assertIsEnabled()
            assertEquals(checkBounds, retry.bounds())
            assertChromeStationary(true)
            error.performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w340dp-h300dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortUpdateDetailsRetainReadingPositionWhenDiscoveringAnUpdate() {
        withFontScale(1.5f) {
            val release = updateRelease("99.1234.5678").copy(size = 123_456_789)
            compose.runOnIdle { app.fixture.response = UpdateInfo(null, release) }
            openUpdateDetails()
            val assertChromeStationary = captureShortDetailChrome()
            val actionBounds = updateDetailText("Checking…").displayedBounds()
            completeCheck()
            waitForState { it.canDownload }
            val version = fact(UpdatesR.string.updates_fact_available, release.version)
            val size =
                fact(
                    UpdatesR.string.updates_fact_size,
                    Formatter.formatShortFileSize(app, release.size),
                )
            assertChromeStationary(false)
            assertEquals(actionBounds, updateDetailText("Download update").bounds())
            version.performScrollTo().assertIsDisplayed()
            size.performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp")
    fun authorizationDenialAndInstallerCancellationKeepThePackageForExplicitContinuation() {
        val apkName = requireAndDownload { "${it.sha256}.apk" }.name
        text("Allow update installation").assertIsDisplayed()
        text("Open Settings").performClick()
        val denied = nextLaunch()
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, denied.intent.action)
        assertEquals("package:${app.packageName}", denied.intent.dataString)
        returnFrom(denied.requestCode)
        text("Continue installation").assertIsDisplayed()
        assertNoPlatformLaunch()
        text("Continue installation").performClick()
        text("Open Settings").performClick()
        val granted = nextLaunch()
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, granted.intent.action)
        recreate()
        setCanInstall(true)
        returnFrom(granted.requestCode)
        val install = nextInstall()
        assertEquals(apkName, install.payload)
        assertEquals(
            PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED,
            app.requestedUserAction,
        )
        install.finish(PackageInstaller.STATUS_FAILURE_STORAGE)
        text("Android couldn’t install the update.").assertIsDisplayed()
        text("Continue installation").assertIsEnabled().performClick()
        val retry = nextInstall()
        assertEquals(install.payload, retry.payload)
        retry.finish(PackageInstaller.STATUS_FAILURE_ABORTED)
        assertMissing(text("Android couldn’t install the update."))
        text("Continue installation").assertIsDisplayed()
        assertNoPlatformLaunch()
        assertTrue(app.updates.state.value.required)
        assertTrue(app.updates.state.value.transfer is UpdateTransfer.Ready)
        assertEquals(1, app.fixture.downloadedReleases.size)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun manualInstallationSurvivesActivityRecreationDuringVerification() {
        requireAndDownload()
        text("Allow update installation").assertIsDisplayed()
        text("Later").performClick()
        setCanInstall(true)
        val verification = CompletableDeferred<Unit>()
        app.fixture.heldRecovery = verification
        try {
            val install = text("Continue installation")
            val actionBounds = install.bounds()
            install.performClick()
            val waiting = text("Waiting to install")
            waiting.assertIsDisplayed().assertIsNotEnabled().assertHasNoClickAction()
            assertEquals(actionBounds, waiting.bounds())
            fun actionFill(label: String) =
                text(label).captureToImage().toPixelMap().let { pixels ->
                    pixels[pixels.width / 8, pixels.height / 2]
                }
            val waitingFill = actionFill("Waiting to install")
            assertNoPlatformLaunch()
            recreate()
            waiting.assertIsDisplayed().assertIsNotEnabled()
            assertNoPlatformLaunch()
            assertDeferredUntilResume(UpdatesR.string.updates_waiting_to_install) {
                verification.complete(Unit)
            }
            val launched = nextInstall()
            assertEquals(waitingFill, actionFill("Installing…"))
            launched.finish(PackageInstaller.STATUS_FAILURE_ABORTED)
            install.assertIsDisplayed().assertIsEnabled()
            assertNoPlatformLaunch()
        } finally {
            verification.complete(Unit)
        }
    }

    @Test
    fun anObsoleteVerificationDoesNotDelayInstallingACompatibleReplacement() {
        allowInstallAndDiscoverUpdate()
        val first = updateRelease("99.0.0")
        val replacement = updateRelease("99.1.0")
        val obsolete = CompletableDeferred<Unit>()
        try {
            compose.runOnIdle {
                app.fixture.heldRecovery = obsolete
                app.updates.requireUpdate(RequiredUpdate(first.version))
            }
            val download = text("Download update")
            download.assertIsDisplayed().performClick()
            finishDownload()
            waitIdle { first in app.fixture.recoveredReleases }
            text("Waiting to install").assertIsNotEnabled()
            assertNoPlatformLaunch()
            compose.runOnIdle {
                app.fixture.heldRecovery = null
                app.fixture.transfer = CompletableDeferred()
                app.fixture.response = UpdateInfo(replacement.version, replacement)
                app.updates.requireUpdate(RequiredUpdate(replacement.version))
            }
            waitForState { it.candidate == replacement && it.canDownload }
            download.assertIsEnabled().performClick()
            finishDownload("replacement.apk")
            val installer = nextInstall()
            assertEquals("replacement.apk", installer.payload)
            assertFalse(obsolete.isCompleted)
            obsolete.complete(Unit)
            text("Installing…").assertIsDisplayed()
            installer.finish(PackageInstaller.STATUS_FAILURE_ABORTED)
            text("Continue installation").assertIsDisplayed().assertIsEnabled()
            assertNoPlatformLaunch()
        } finally {
            obsolete.complete(Unit)
        }
    }

    @Test
    fun lostConfirmationCanBeReopenedWithoutResubmittingAcrossActivityRecreation() {
        allowInstallAndDiscoverUpdate()
        openUpdateDetails()
        val title = updateDetailsHeading()
        val install = updateDetailText("Continue installation")
        text("Download update").clickAction()
        finishDownload()
        val pending = nextInstall()
        val confirm =
            Intent("android.content.pm.action.CONFIRM_INSTALL")
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, 42)
        assertDeferredUntilResume(UpdatesR.string.updates_installing) {
            pending.sendInstallerStatus(app, PackageInstaller.STATUS_PENDING_USER_ACTION, confirm)
        }
        assertEquals(confirm.action, nextLaunch().intent.action)
        recreate()
        assertNoPlatformLaunch()
        // Clearing the system page can return to Okou without any terminal status.
        install.assertIsEnabled().performClick()
        val reopened = nextLaunch().intent
        assertEquals(confirm.action, reopened.action)
        assertEquals(42, reopened.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))
        assertNoPlatformLaunch()
        assertEquals(1, app.fixture.recoveredReleases.size)
        pending.finish(PackageInstaller.STATUS_FAILURE_ABORTED)
        title.assertIsDisplayed()
        install.assertIsDisplayed().assertIsEnabled()
        // A real cancellation ends that session. A fresh attempt must revalidate the APK.
        install.performClick()
        nextInstall().finish(PackageInstaller.STATUS_SUCCESS)
        assertEquals(2, app.fixture.recoveredReleases.size)
        assertEquals(1, app.fixture.downloadedReleases.size)
        assertNoPlatformLaunch()
    }

    @Test
    fun installFocusFollowsItsSlotUntilTheUserMovesToClose() = compose.withKeyboardInput {
        allowInstallAndDiscoverUpdate()
        openUpdateDetails()
        updateDetailText("Download update").focusAndEnter()
        finishDownload()
        nextInstall().finish(PackageInstaller.STATUS_FAILURE_ABORTED)
        val install = updateDetailText("Continue installation").assertIsFocused()
        val verification = CompletableDeferred<Unit>()
        try {
            compose.runOnIdle { app.fixture.heldRecovery = verification }
            install.press(Key.Enter)
            updateDetailText("Waiting to install").assertIsFocused().press(Key.DirectionLeft)
            val close = updateDetailText("Close").assertIsFocused()
            verification.complete(Unit)
            nextInstall().finish(PackageInstaller.STATUS_FAILURE_ABORTED)
            install.assertIsEnabled()
            close.assertIsFocused()
        } finally {
            verification.complete(Unit)
        }
    }

    @Test
    fun backgroundCompletionOutsideUpdatesInstallsOnResume() {
        allowInstallAndDiscoverUpdate()
        openUpdateDetails()
        text("Download update").clickAction()
        text("Close").clickAction()
        compose.waitForIdle()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        val file = finishDownload()
        assertNoPlatformLaunch(whilePaused = true)
        app.evictOnOpenWrite = file
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val pending = nextInstall()
        assertFalse(file.exists())
        assertEquals(file.name, pending.payload)
        assertNoPlatformLaunch()
        updateSettingsRow().performScrollTo().performClick()
        updateDetailText("Installing…").assertIsDisplayed()
        pending.finish(PackageInstaller.STATUS_SUCCESS)
        assertNull(app.updates.state.value.problem)
        assertNoPlatformLaunch()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS",
    application = UpdateRootApplication::class,
    shadows = [UpdateSessionShadow::class, UpdateSessionParamsShadow::class],
)
internal class RequiredUpdateRootTest : UpdateRootTestFixture() {
    @Test
    @Config(qualifiers = "w240dp-h200dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun requiredUpdateActionIsReachableInACompactWindow() {
        requireUpdate()
        waitForState { it.required && it.check == UpdateCheck.Checking }
        val progress =
            node(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ProgressBarRangeInfo,
                    ProgressBarRangeInfo.Indeterminate,
                ),
            )
        fun progressFillsCorner(): Boolean {
            val pixels = progress.assertIsDisplayed().captureToImage().toPixelMap()
            // The top row, at a point outside the full-screen action's pill and at its middle,
            // where the progress frame draws its edge.
            val x = with(compose.density) { 8.dp.roundToPx() }
            return pixels[x, 0] == pixels[pixels.width / 2, 0]
        }
        assertFalse("Checking uses the full-screen entry pill", progressFillsCorner())
        completeCheck()
        waitForState { it.canDownload }
        val update = text("Download update")
        text("Update Okou to continue").assertIsDisplayed()
        val bounds = update.displayedBounds()
        update.performClick()
        waitForState { it.transfer is UpdateTransfer.Downloading }
        assertEquals(bounds, progress.displayedBounds())
        assertFalse(
            "Preparing the download keeps the full-screen action shape",
            progressFillsCorner(),
        )
        text("Preparing…").assertHasNoClickAction()
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h200dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun requiredUpdateDetailsRemainReachableWithLargeTextInAShortWindow() {
        withFontScale(2f) {
            completeCheck()
            requireUpdate()
            waitForState { it.required && it.canDownload }
            val action = strText(UpdatesR.string.updates_download)
            val bounds = action.displayedBounds()
            installedDetailText().performScrollTo().assertIsDisplayed()
            assertEquals(bounds, action.displayedBounds())
            strText(UiR.string.updates_required).performScrollTo()
            action.performClick()
            assertEquals(bounds, strText(UpdatesR.string.updates_preparing).displayedBounds())
            app.fixture.transfer.completeExceptionally(UpdateException(UpdateProblem.Integrity))
            strText(UpdatesR.string.updates_error_integrity).performScrollTo().assertIsDisplayed()
            val retry = strText(UpdatesR.string.updates_retry_download)
            assertEquals(bounds, retry.assertIsEnabled().displayedBounds())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w380dp-h320dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aRequiredUpdateCheckFailureKeepsTheReaderPositionAndFocus() =
        compose.withKeyboardInput(recreate = false) {
            withFontScale(2f) {
                val release = updateRelease("99.0.0").copy(minimumSdk = 36)
                compose.runOnIdle {
                    app.fixture.response = UpdateInfo(null, release)
                    requireUpdate()
                    completeCheck()
                }
                waitForState {
                    it.required && it.check == UpdateCheck.Checked && it.candidate == release
                }
                val heading = strText(UpdatesR.string.updates_required_incompatible)
                heading.assertIsDisplayed()
                val actionBounds =
                    strText(UpdatesR.string.updates_check_compatible).displayedBounds()
                val reader = node(hasScrollAction())
                fun outlinePixel() =
                    reader.captureToImage().toPixelMap().let {
                        val inset = with(compose.density) { 2.dp.roundToPx() }
                        it[inset, it.height / 2]
                    }
                val unfocusedPixel = outlinePixel()
                reader.focus(assertSuccess = false).assertIsFocused()
                assertNotEquals(unfocusedPixel, outlinePixel())
                val scroll =
                    reader.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                val initialOffset = scroll.value()
                reader.pageScroll(Key.PageDown, scroll) { it > initialOffset }
                val installed = installedDetailText()
                val installedBounds = installed.performScrollTo().displayedBounds()
                val readingOffset = scroll.value()
                // The heading scrolls with the facts, so measure it where the reader stopped.
                val headingBounds = heading.bounds()
                compose.runOnIdle {
                    app.fixture.failCheck = true
                    app.updates.check()
                }
                val error = detailStr(UpdatesR.string.updates_error_check).assertExists()
                assertEquals(readingOffset, scroll.value())
                assertEquals(installedBounds, installed.displayedBounds())
                reader.assertIsFocused()
                assertEquals(headingBounds, heading.bounds())
                assertEquals(
                    actionBounds,
                    strText(UpdatesR.string.updates_retry_check).displayedBounds(),
                )
                error.performScrollTo().assertIsDisplayed()
            }
        }

    @Test
    fun requiredPageShowsTheInstalledVersionAndAllowsImmediateCheckAndDownloadRetries() {
        val discovery = checkNotNull(app.fixture.heldCheck)
        val retryDiscovery = CompletableDeferred<Unit>()
        val limited = ApiFailure.Http(429, null, null, 60)
        try {
            requireUpdate()
            waitForState { it.required && it.check == UpdateCheck.Checking }
            assertDisplayed(
                text("Update Okou to continue"),
                installedDetailText(),
                text("Checking…"),
            )
            assertMissing(text("You are up to date"))
            compose.runOnIdle {
                app.fixture.checkRejection = limited
                discovery.complete(Unit)
            }
            waitForState { it.check == UpdateCheck.Waiting }
            compose.runOnIdle {
                app.fixture.checkRejection = null
                app.fixture.heldCheck = retryDiscovery
            }
            text("Retry check").assertIsEnabled().performClick()
            waitForState { it.check == UpdateCheck.Checking }
            text("Checking…").assertIsDisplayed()
            retryDiscovery.complete(Unit)
            waitForState { it.canDownload }
            val release = checkNotNull(app.updates.state.value.candidate)
            text("Download update").assertIsEnabled().performClick()
            compose.runOnIdle { app.fixture.transfer.completeExceptionally(limited) }
            waitForState { it.transfer == UpdateTransfer.Waiting(release) }
            compose.runOnIdle { app.fixture.transfer = CompletableDeferred() }
            text("Retry download").assertIsEnabled().performClick()
            waitForState { it.transfer == UpdateTransfer.Downloading(release) }
            text("Preparing…").assertIsDisplayed()
        } finally {
            discovery.complete(Unit)
            retryDiscovery.complete(Unit)
        }
    }

    @Test
    fun requiredDiscoveryKeepsTheAppliedLocaleWhileTheSessionIsRestoring() {
        waitForState { it.check == UpdateCheck.Checking }
        val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val original = locales.applicationLocales
        val applied = LocaleList.forLanguageTags("zh-Hans")
        val gate = checkNotNull(app.fixture.heldCheck)
        try {
            compose.activityRule.scenario.onActivity { locales.applicationLocales = applied }
            recreate()
            desc(str(R.string.auth_restoring_session)).assertExists()
            app.fixture.response = UpdateInfo("99.0.0", updateRelease("99.0.0"))
            gate.complete(Unit)
            waitForState { it.required }
            strText(UiR.string.updates_required).assertIsDisplayed()
            assertEquals(applied, locales.applicationLocales)
        } finally {
            gate.complete(Unit)
            compose.activityRule.scenario.onActivity { locales.applicationLocales = original }
        }
    }
}
