package ai.okou.android.updates

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.updates.R as UpdatesR
import ai.okou.android.testAuthenticationState
import ai.okou.android.withKeyboardInput
import ai.okou.android.withTestFontScale
import android.app.Activity
import android.app.LocaleManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.LocaleList
import android.os.Looper
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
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
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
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
            response = AndroidUpdates(null, updateRelease("99.0.0"))
            heldCheck = CompletableDeferred()
        }

    override val updates by lazy {
        AppUpdates(
            fixture,
            MemoryUpdateStore(),
            installedVersion.name,
            Build.VERSION.SDK_INT,
        )
    }

    override fun createAuthentication(): Authentication = TestAuthentication(AuthenticationState())
}

class CommittedUpdate(val payload: String, val status: IntentSender)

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
class UpdateInstallLifetimeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app
        get() = RuntimeEnvironment.getApplication() as UpdateRootApplication

    private fun submitUpdateAndFinishActivity(): CommittedUpdate {
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        return ActivityScenario.launch(MainActivity::class.java).use {
            compose.runOnIdle {
                app.updates.requireUpdate(RequiredUpdate("99.0.0"))
                app.fixture.heldCheck!!.complete(Unit)
            }
            compose.waitUntil(10_000) { app.updates.state.value.canDownload }
            compose.onNodeWithText("Download update").performClick()
            app.fixture.transfer.complete(
                File(app.cacheDir, "verified.apk").apply { writeText("verified package") },
            )
            compose.waitUntil(10_000) { compose.runOnIdle { app.installs.isNotEmpty() } }
            app.installs.remove()
        }
    }

    @Test
    fun committedSessionReopensTheUpdatedAppOnceAfterTheLastActivityFinishes() {
        app.updates.use {
            val submitted = submitUpdateAndFinishActivity()
            shadowOf(app).clearNextStartedActivities()
            val manager = app.packageManager
            val installed =
                manager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0L))
            installed.versionName = "99.0.0"
            shadowOf(manager).installPackage(installed)

            submitted.status.sendIntent(
                app,
                0,
                Intent()
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                    .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, app.packageName),
                null,
                null,
            )
            shadowOf(Looper.getMainLooper()).idle()

            val launch = shadowOf(app).nextStartedActivity
            assertEquals(ComponentName(app, MainActivity::class.java), launch.component)
            assertEquals(Intent.ACTION_MAIN, launch.action)
            assertTrue(launch.hasCategory(Intent.CATEGORY_LAUNCHER))
            assertTrue(launch.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertNull(shadowOf(app).nextStartedActivity)
        }
    }

    @Test
    fun androidCanReportFailureAfterTheLastActivityFinishes() {
        app.updates.use { updates ->
            val submitted = submitUpdateAndFinishActivity()
            // An older session finishing must not consume the current session's callback.
            app.sendBroadcast(
                Intent(updateResultAction(app.packageName))
                    .setPackage(app.packageName)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, Int.MAX_VALUE)
                    .putExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE_ABORTED,
                    ),
            )
            submitted.status.sendIntent(
                app,
                0,
                Intent()
                    .putExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE_STORAGE,
                    ),
                null,
                null,
            )
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                updates.state.value.problem == UpdateProblem.Install
            }
            assertTrue(updates.state.value.canInstall)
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
class UpdateRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as UpdateRootApplication

    @After
    fun closeUpdateOwner() {
        app.updates.close()
    }

    @Test
    fun optionalDiscoveryLeavesTheRestoringRootInPlaceAcrossRecreation() {
        val restoring =
            compose.onNodeWithContentDescription(app.getString(R.string.auth_restoring_session))
        val startupBounds = restoring.displayedBounds()
        assertFalse(app.updates.state.value.required)
        completeCheck()
        waitForState { it.available }
        assertEquals(startupBounds, restoring.getUnclippedBoundsInRoot())
        compose.activityRule.scenario.recreate()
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
        val title =
            compose
                .onNodeWithText(
                    app.getString(UpdatesR.string.updates_title),
                    useUnmergedTree = true,
                )
                .displayedBounds()
        val status =
            compose
                .onNodeWithText(
                    app.getString(UpdatesR.string.updates_needed),
                    useUnmergedTree = true,
                )
                .displayedBounds()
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
        compose.onNodeWithText("Download update").clickAction()
        compose.waitUntil(10_000) { app.fixture.progress != null }
        app.fixture.progress!!(617)
        updateDetailText("Downloading · 50%").assertExists()
        compose.onNodeWithText("Close").clickAction()
        assertTrue(app.updates.state.value.transfer is UpdateTransfer.Downloading)
        app.updates.requireUpdate(RequiredUpdate("99.0.0"))
        waitForState { it.required }
        compose.onNodeWithText("Update Okou to continue").assertExists()
        compose.onNodeWithText("Downloading · 50%").assertExists()
        compose
            .onNodeWithText(app.getString(UpdatesR.string.updates_unavailable))
            .assertDoesNotExist()
        compose.onNodeWithText("Settings").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("Update Okou to continue").assertExists()
        compose.onNodeWithText("Downloading · 50%").assertExists()
        compose.onNodeWithText("Sign out").assertDoesNotExist()
    }

    @Test
    fun detailsKeepKeyboardFocusThroughProgressAndLeaveItOnCloseAfterMoving() =
        compose.withKeyboardInput {
            val release = updateRelease("99.0.0")
            app.fixture.response = AndroidUpdates(null, release.copy(minimumSdk = 36))
            completeCheck()
            waitForState { it.available }
            openUpdateDetails()

            val recheck = CompletableDeferred<Unit>()
            compose.runOnIdle {
                app.fixture.heldCheck = recheck
                app.fixture.response = AndroidUpdates(null, release)
            }
            compose.onNodeWithText("Check versions").focusAndEnter()
            updateDetailText("Checking…").assertIsFocused().assertHasNoClickAction()
            recheck.complete(Unit)
            waitForState { it.canDownload }

            updateDetailText("Download update").assertIsFocused().performKeyInput {
                pressKey(Key.Enter)
            }
            updateDetailText("Preparing…")
                .assertIsFocused()
                .assertHasNoClickAction()
                .performKeyInput { pressKey(Key.DirectionLeft) }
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
                AndroidUpdates(
                    null,
                    updateRelease("99.0.0").copy(minimumSdk = Build.VERSION.SDK_INT + 1L),
                )
        }
        completeCheck()
        waitForState { it.available }

        val toolbar =
            compose.onNodeWithContentDescription(
                app.getString(UpdatesR.string.updates_android_unsupported),
            )
        assertEquals(
            app.getString(UpdatesR.string.updates_title),
            toolbar.fetchSemanticsNode().config[SemanticsActions.OnClick].label,
        )
        toolbar.focusAndEnter()
        updateDetailsHeading().assertIsDisplayed()
        updateDetailText("Close").focusAndEnter(verifyFocused = false)
        updateDetailsHeading().assertDoesNotExist()
        toolbar.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h450dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun detailsKeepTheSameActionBoundsWithLargeTextThroughDownloadAndReady() {
        withFontScale(2f) {
            shadowOf(app.packageManager).setCanRequestPackageInstalls(false)
            completeCheck()
            waitForState { it.canDownload }
            openUpdateSettings()
            val openDetails = updateSettingsRow()
            openDetails.performScrollTo().performClick()
            val title = updateDetailsHeading()
            val update = compose.onNodeWithText("Download update")
            val titleBounds = title.displayedBounds()
            val actionBounds = update.displayedBounds()
            update.clickAction()
            compose.waitUntil(10_000) { app.fixture.progress != null }
            app.fixture.progress!!(617)
            val progress =
                compose.onNode(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ProgressBarRangeInfo,
                        ProgressBarRangeInfo(0.5f, 0f..1f),
                    ),
                )
            assertEquals(actionBounds, progress.displayedBounds())
            assertEquals(titleBounds, title.getUnclippedBoundsInRoot())

            compose.onNodeWithText("Close").clickAction()
            finishDownload()
            compose.onNodeWithText("Allow update installation").assertIsDisplayed()
            compose.onNodeWithText("Later").performClick()
            assertNoPlatformLaunch()
            openDetails.performScrollTo().performClick()
            assertEquals(actionBounds, updateDetailText("Continue installation").displayedBounds())
            assertEquals(titleBounds, title.getUnclippedBoundsInRoot())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun extremelyShortUpdateDetailsKeepTheReaderAndActionsReachableOnFailure() {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        val originalFontScale = RuntimeEnvironment.getFontScale()
        try {
            compose.withKeyboardInput {
                allowInstallAndDiscoverUpdate()
                openUpdateDetails()
                updateDetailsHeading().assertIsDisplayed()
                RuntimeEnvironment.setQualifiers("en-rUS-w360dp-h160dp")
                RuntimeEnvironment.setFontScale(2f)
                compose.activityRule.scenario.recreate()

                val header = compose.onNodeWithTag("compact-panel-top-app-bar")
                val headerBounds = header.displayedBounds()
                val title = updateDetailsHeading().assertIsDisplayed()
                val installed = app.getString(UpdatesR.string.updates_fact_installed)
                val reader =
                    compose.onNode(hasScrollAction() and hasAnyDescendant(hasText(installed)))
                reader.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                val scroll =
                    reader.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                val initialOffset = scroll.value()
                reader.performKeyInput { pressKey(Key.PageDown) }
                compose.waitUntil(5_000) { scroll.value() > initialOffset }
                assertEquals(headerBounds, header.getUnclippedBoundsInRoot())
                reader.performKeyInput { pressKey(Key.PageUp) }
                compose.waitUntil(5_000) { scroll.value() == initialOffset }
                reader.performKeyInput { pressKey(Key.PageDown) }
                compose.waitUntil(5_000) { scroll.value() > initialOffset }
                val readingOffset = scroll.value()

                compose.runOnIdle {
                    app.fixture.failCheck = true
                    app.updates.check()
                }
                val error =
                    updateDetailText(app.getString(UpdatesR.string.updates_error_check))
                        .assertExists()
                assertEquals(readingOffset, scroll.value())
                assertEquals(headerBounds, header.getUnclippedBoundsInRoot())
                reader.assertIsFocused()
                error.performScrollTo().assertIsDisplayed()
                updateDetailText(app.getString(UpdatesR.string.updates_download))
                    .performScrollTo()
                    .assertIsDisplayed()
                    .assertIsEnabled()
                updateDetailText(app.getString(UiR.string.updates_close))
                    .performScrollTo()
                    .assertIsDisplayed()
                    .performClick()
                title.assertDoesNotExist()
            }
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
            RuntimeEnvironment.setFontScale(originalFontScale)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h200dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun updateDetailsTooShortToPinTheActionsScrollToThem() {
        withFontScale(1.5f) {
            app.fixture.response = AndroidUpdates(null, updateRelease("99.0.0"))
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
            app.fixture.response =
                AndroidUpdates(null, updateRelease("99.0.0").copy(minimumSdk = 36))
            completeCheck()
            waitForState { it.available }
            openUpdateDetails()
            val heading = updateDetailsHeading()
            val close = updateDetailText("Close")
            val installed = installedDetailText()
            val installedBounds = installed.displayedBounds()
            val headingBounds = heading.displayedBounds()
            val closeBounds = close.displayedBounds()
            val check = updateDetailText("Check versions")
            val checkBounds = check.displayedBounds()
            compose.runOnIdle { app.fixture.failCheck = true }
            check.performClick()
            val error =
                updateDetailText(app.getString(UpdatesR.string.updates_error_check)).assertExists()
            assertEquals(
                LiveRegionMode.Polite,
                error.fetchSemanticsNode().config[SemanticsProperties.LiveRegion],
            )
            val retry = updateDetailText("Retry check").assertIsDisplayed().assertIsEnabled()
            assertEquals(checkBounds, retry.getUnclippedBoundsInRoot())
            assertEquals(installedBounds, installed.displayedBounds())
            assertEquals(headingBounds, heading.getUnclippedBoundsInRoot())
            assertEquals(closeBounds, close.getUnclippedBoundsInRoot())
            error.performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w340dp-h300dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortUpdateDetailsRetainReadingPositionWhenDiscoveringAnUpdate() {
        withFontScale(1.5f) {
            val release = updateRelease("99.1234.5678").copy(size = 123_456_789)
            compose.runOnIdle { app.fixture.response = AndroidUpdates(null, release) }
            openUpdateDetails()
            val heading = updateDetailsHeading()
            val close = updateDetailText("Close")
            val installed = installedDetailText()
            val headingBounds = heading.displayedBounds()
            val closeBounds = close.displayedBounds()
            val installedTop = installed.displayedBounds().top
            val actionBounds = updateDetailText("Checking…").displayedBounds()

            completeCheck()
            waitForState { it.canDownload }
            val version = fact(UpdatesR.string.updates_fact_available, release.version)
            val size =
                fact(
                    UpdatesR.string.updates_fact_size,
                    Formatter.formatShortFileSize(app, release.size),
                )
            assertEquals(installedTop, installed.displayedBounds().top)
            assertEquals(headingBounds, heading.getUnclippedBoundsInRoot())
            assertEquals(closeBounds, close.getUnclippedBoundsInRoot())
            assertEquals(
                actionBounds,
                updateDetailText("Download update").getUnclippedBoundsInRoot(),
            )
            version.performScrollTo().assertIsDisplayed()
            size.performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w240dp-h200dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun requiredUpdateActionIsReachableInACompactWindow() {
        app.updates.requireUpdate(RequiredUpdate("99.0.0"))
        waitForState { it.required && it.check == UpdateCheck.Checking }
        val progress =
            compose.onNode(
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
        val update = compose.onNodeWithText("Download update")
        compose.onNodeWithText("Update Okou to continue").assertIsDisplayed()
        val bounds = update.displayedBounds()
        update.performClick()
        waitForState { it.transfer is UpdateTransfer.Downloading }
        assertEquals(bounds, progress.displayedBounds())
        assertFalse(
            "Preparing the download keeps the full-screen action shape",
            progressFillsCorner(),
        )
        compose.onNodeWithText("Preparing…").assertHasNoClickAction()
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h200dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun requiredUpdateDetailsRemainReachableWithLargeTextInAShortWindow() {
        withFontScale(2f) {
            completeCheck()
            app.updates.requireUpdate(RequiredUpdate("99.0.0"))
            waitForState { it.required && it.canDownload }

            val action = compose.onNodeWithText(app.getString(UpdatesR.string.updates_download))
            val bounds = action.displayedBounds()
            installedDetailText().performScrollTo().assertIsDisplayed()
            assertEquals(bounds, action.displayedBounds())
            compose
                .onNodeWithText(app.getString(UpdatesR.string.updates_required))
                .performScrollTo()
            action.performClick()
            assertEquals(
                bounds,
                compose
                    .onNodeWithText(app.getString(UpdatesR.string.updates_preparing))
                    .displayedBounds(),
            )
            app.fixture.transfer.completeExceptionally(UpdateException(UpdateProblem.Integrity))
            compose
                .onNodeWithText(app.getString(UpdatesR.string.updates_error_integrity))
                .performScrollTo()
                .assertIsDisplayed()
            val retry =
                compose.onNodeWithText(app.getString(UpdatesR.string.updates_retry_download))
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
                    app.fixture.response = AndroidUpdates(null, release)
                    app.updates.requireUpdate(RequiredUpdate("99.0.0"))
                    completeCheck()
                }
                waitForState {
                    it.required && it.check == UpdateCheck.Checked && it.candidate == release
                }
                val heading =
                    compose.onNodeWithText(
                        app.getString(UpdatesR.string.updates_required_incompatible),
                    )
                heading.assertIsDisplayed()
                val actionBounds =
                    compose
                        .onNodeWithText(app.getString(UpdatesR.string.updates_check_compatible))
                        .displayedBounds()
                val reader = compose.onNode(hasScrollAction())
                fun outlinePixel() =
                    reader.captureToImage().toPixelMap().let {
                        val inset = with(compose.density) { 2.dp.roundToPx() }
                        it[inset, it.height / 2]
                    }
                val unfocusedPixel = outlinePixel()
                reader.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                assertNotEquals(unfocusedPixel, outlinePixel())
                val scroll =
                    reader.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                val initialOffset = scroll.value()
                reader.performKeyInput { pressKey(Key.PageDown) }
                compose.waitUntil(5_000) { scroll.value() > initialOffset }
                val installed = installedDetailText()
                val installedBounds = installed.performScrollTo().displayedBounds()
                val readingOffset = scroll.value()
                val headingBounds = heading.getUnclippedBoundsInRoot()

                compose.runOnIdle {
                    app.fixture.failCheck = true
                    app.updates.check()
                }
                val error =
                    updateDetailText(app.getString(UpdatesR.string.updates_error_check))
                        .assertExists()
                assertEquals(readingOffset, scroll.value())
                assertEquals(installedBounds, installed.displayedBounds())
                reader.assertIsFocused()
                assertEquals(headingBounds, heading.getUnclippedBoundsInRoot())
                assertEquals(
                    actionBounds,
                    compose
                        .onNodeWithText(app.getString(UpdatesR.string.updates_retry_check))
                        .displayedBounds(),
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
            app.updates.requireUpdate(RequiredUpdate("99.0.0"))
            waitForState { it.required && it.check == UpdateCheck.Checking }
            compose.onNodeWithText("Update Okou to continue").assertIsDisplayed()
            installedDetailText().assertIsDisplayed()
            compose.onNodeWithText("Checking…").assertIsDisplayed()
            compose.onNodeWithText("You are up to date").assertDoesNotExist()

            compose.runOnIdle {
                app.fixture.checkRejection = limited
                discovery.complete(Unit)
            }
            waitForState { it.check == UpdateCheck.Waiting }
            compose.runOnIdle {
                app.fixture.checkRejection = null
                app.fixture.heldCheck = retryDiscovery
            }
            compose.onNodeWithText("Retry check").assertIsEnabled().performClick()
            waitForState { it.check == UpdateCheck.Checking }
            compose.onNodeWithText("Checking…").assertIsDisplayed()

            retryDiscovery.complete(Unit)
            waitForState { it.canDownload }
            val release = checkNotNull(app.updates.state.value.candidate)
            compose.onNodeWithText("Download update").assertIsEnabled().performClick()
            compose.runOnIdle { app.fixture.transfer.completeExceptionally(limited) }
            waitForState { it.transfer == UpdateTransfer.Waiting(release) }
            compose.runOnIdle { app.fixture.transfer = CompletableDeferred() }
            compose.onNodeWithText("Retry download").assertIsEnabled().performClick()
            waitForState { it.transfer == UpdateTransfer.Downloading(release) }
            compose.onNodeWithText("Preparing…").assertIsDisplayed()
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
            compose.activityRule.scenario.recreate()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.auth_restoring_session),
                )
                .assertExists()
            app.fixture.response = AndroidUpdates("99.0.0", updateRelease("99.0.0"))
            gate.complete(Unit)
            waitForState { it.required }
            compose
                .onNodeWithText(compose.activity.getString(UpdatesR.string.updates_required))
                .assertIsDisplayed()
            assertEquals(applied, locales.applicationLocales)
        } finally {
            gate.complete(Unit)
            compose.activityRule.scenario.onActivity { locales.applicationLocales = original }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp")
    fun authorizationDenialAndInstallerCancellationKeepThePackageForExplicitContinuation() {
        completeCheck()
        val packageManager = shadowOf(app.packageManager)
        packageManager.setCanRequestPackageInstalls(false)
        app.updates.requireUpdate(RequiredUpdate("99.0.0"))
        waitForState { it.canDownload }
        compose.onNodeWithText("Download update").assertIsDisplayed().performClick()
        val apkName = "${checkNotNull(app.updates.state.value.candidate).sha256}.apk"
        finishDownload(apkName)
        compose.onNodeWithText("Allow update installation").assertIsDisplayed()
        compose.onNodeWithText("Open Settings").performClick()
        val denied = nextLaunch()
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, denied.intent.action)
        assertEquals("package:${app.packageName}", denied.intent.dataString)
        returnFrom(denied.requestCode)
        compose.onNodeWithText("Continue installation").assertIsDisplayed()
        assertNoPlatformLaunch()

        compose.onNodeWithText("Continue installation").performClick()
        compose.onNodeWithText("Open Settings").performClick()
        val granted = nextLaunch()
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, granted.intent.action)
        compose.activityRule.scenario.recreate()
        packageManager.setCanRequestPackageInstalls(true)
        returnFrom(granted.requestCode)
        val install = nextInstall()
        assertEquals(apkName, install.payload)
        assertEquals(
            PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED,
            app.requestedUserAction,
        )
        install.finish(PackageInstaller.STATUS_FAILURE_STORAGE)
        compose.onNodeWithText("Android couldn’t install the update.").assertIsDisplayed()
        compose.onNodeWithText("Continue installation").assertIsEnabled().performClick()
        val retry = nextInstall()
        assertEquals(install.payload, retry.payload)
        retry.finish(PackageInstaller.STATUS_FAILURE_ABORTED)
        compose.onNodeWithText("Android couldn’t install the update.").assertDoesNotExist()
        compose.onNodeWithText("Continue installation").assertIsDisplayed()
        assertNoPlatformLaunch()
        assertTrue(app.updates.state.value.required)
        assertTrue(app.updates.state.value.transfer is UpdateTransfer.Ready)
        assertEquals(1, app.fixture.downloadedReleases.size)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun manualInstallationSurvivesActivityRecreationDuringVerification() {
        val packageManager = shadowOf(app.packageManager)
        packageManager.setCanRequestPackageInstalls(false)
        completeCheck()
        app.updates.requireUpdate(RequiredUpdate("99.0.0"))
        waitForState { it.canDownload }
        compose.onNodeWithText("Download update").performClick()
        finishDownload()
        compose.onNodeWithText("Allow update installation").assertIsDisplayed()
        compose.onNodeWithText("Later").performClick()

        packageManager.setCanRequestPackageInstalls(true)
        val verification = CompletableDeferred<Unit>()
        app.fixture.heldRecovery = verification
        try {
            val install = compose.onNodeWithText("Continue installation")
            val actionBounds = install.getUnclippedBoundsInRoot()
            install.performClick()
            val waiting = compose.onNodeWithText("Waiting to install")
            waiting.assertIsDisplayed().assertIsNotEnabled().assertHasNoClickAction()
            assertEquals(actionBounds, waiting.getUnclippedBoundsInRoot())
            fun actionFill(label: String) =
                compose.onNodeWithText(label).captureToImage().toPixelMap().let { pixels ->
                    pixels[pixels.width / 8, pixels.height / 2]
                }
            val waitingFill = actionFill("Waiting to install")
            assertNoPlatformLaunch()
            compose.activityRule.scenario.recreate()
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
            val download = compose.onNodeWithText("Download update")
            download.assertIsDisplayed().performClick()
            finishDownload()
            compose.waitUntil(10_000) {
                compose.runOnIdle { first in app.fixture.recoveredReleases }
            }
            compose.onNodeWithText("Waiting to install").assertIsNotEnabled()
            assertNoPlatformLaunch()

            compose.runOnIdle {
                app.fixture.heldRecovery = null
                app.fixture.transfer = CompletableDeferred()
                app.fixture.response = AndroidUpdates(replacement.version, replacement)
                app.updates.requireUpdate(RequiredUpdate(replacement.version))
            }
            waitForState { it.candidate == replacement && it.canDownload }
            download.assertIsEnabled().performClick()
            finishDownload("replacement.apk")
            val installer = nextInstall()
            assertEquals("replacement.apk", installer.payload)
            assertFalse(obsolete.isCompleted)

            obsolete.complete(Unit)
            compose.onNodeWithText("Installing…").assertIsDisplayed()
            installer.finish(PackageInstaller.STATUS_FAILURE_ABORTED)
            compose.onNodeWithText("Continue installation").assertIsDisplayed().assertIsEnabled()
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
        compose.onNodeWithText("Download update").clickAction()
        finishDownload()
        val pending = nextInstall()
        val confirm =
            Intent("android.content.pm.action.CONFIRM_INSTALL")
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, 42)
        assertDeferredUntilResume(UpdatesR.string.updates_installing) {
            pending.status.sendIntent(
                app,
                0,
                Intent()
                    .putExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_PENDING_USER_ACTION,
                    )
                    .putExtra(Intent.EXTRA_INTENT, confirm),
                null,
                null,
            )
        }
        assertEquals(confirm.action, nextLaunch().intent.action)
        compose.activityRule.scenario.recreate()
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
            install.performKeyInput { pressKey(Key.Enter) }
            updateDetailText("Waiting to install").assertIsFocused().performKeyInput {
                pressKey(Key.DirectionLeft)
            }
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
        compose.onNodeWithText("Download update").clickAction()
        compose.onNodeWithText("Close").clickAction()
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

    private fun withFontScale(scale: Float, block: () -> Unit) =
        withTestFontScale(
            scale,
            recreate = { compose.activityRule.scenario.recreate() },
            block = block,
        )

    private fun waitForState(predicate: (UpdateUiState) -> Boolean) {
        compose.waitUntil(10_000) { predicate(app.updates.state.value) }
    }

    private fun completeCheck() = checkNotNull(app.fixture.heldCheck).complete(Unit)

    private fun openUpdateDetails() {
        openUpdateSettings()
        updateSettingsRow().performScrollTo().performClick()
    }

    private fun installedDetailText() =
        fact(UpdatesR.string.updates_fact_installed, app.installedVersion.name)

    private fun fact(label: Int, value: String) =
        compose.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.Text,
                listOf(AnnotatedString(app.getString(label)), AnnotatedString(value)),
            ),
        )

    private fun SemanticsNodeInteraction.displayedBounds() =
        assertIsDisplayed().getUnclippedBoundsInRoot()

    private fun SemanticsNodeInteraction.clickAction() =
        performSemanticsAction(SemanticsActions.OnClick)

    private fun SemanticsNodeInteraction.focusAndEnter(verifyFocused: Boolean = true) {
        performSemanticsAction(SemanticsActions.RequestFocus)
        if (verifyFocused) assertIsFocused()
        performKeyInput { pressKey(Key.Enter) }
    }

    private fun openUpdateSettings() {
        compose.runOnIdle {
            (app.authentication as TestAuthentication).state.value = testAuthenticationState()
        }
        val settings = app.getString(R.string.settings)
        val more = app.getString(UiR.string.chat_more_actions)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithContentDescription(settings).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithContentDescription(more).fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodesWithContentDescription(settings).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription(settings).performClick()
        } else {
            compose.onNodeWithContentDescription(more).performClick()
            compose.onNodeWithText(settings).performClick()
        }
    }

    private fun updateSettingsRow() =
        compose.onNode(hasText(app.getString(UpdatesR.string.updates_title)) and hasClickAction())

    private fun updateDetailText(label: String) =
        compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(AnnotatedString(label))),
        )

    private fun updateDetailsHeading() =
        compose.onNode(
            hasText(app.getString(UpdatesR.string.updates_title)) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
        )

    private fun allowInstallAndDiscoverUpdate() {
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        completeCheck()
        waitForState { it.canDownload }
    }

    private fun finishDownload(name: String = "install.apk"): File {
        val file = File(app.cacheDir, "updates/$name")
        file.parentFile!!.mkdirs()
        file.writeText(name)
        app.fixture.transfer.complete(file)
        waitForState { it.canInstall }
        return file
    }

    private fun nextInstall(): CommittedUpdate {
        val installs = app.installs
        compose.waitUntil(10_000) { compose.runOnIdle { installs.isNotEmpty() } }
        return installs.remove()
    }

    private fun CommittedUpdate.finish(result: Int) {
        status.sendIntent(
            app,
            0,
            Intent().putExtra(PackageInstaller.EXTRA_STATUS, result),
            null,
            null,
        )
        compose.waitUntil(10_000) {
            compose.runOnIdle { app.updates.installation.attempt == null }
        }
    }

    private fun nextLaunch(): org.robolectric.shadows.ShadowActivity.IntentForResult {
        val shadow = shadowOf(compose.activity)
        compose.waitUntil(10_000) {
            compose.runOnIdle { shadow.peekNextStartedActivityForResult() != null }
        }
        return checkNotNull(compose.runOnIdle { shadow.nextStartedActivityForResult })
    }

    private fun returnFrom(requestCode: Int) {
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

    private fun assertDeferredUntilResume(expectedProgress: Int, deliver: () -> Unit) {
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

    private fun assertNoPlatformLaunch(whilePaused: Boolean = false) {
        if (whilePaused) shadowOf(Looper.getMainLooper()).idle() else compose.waitForIdle()
        compose.runOnUiThread {
            assertTrue(app.installs.isEmpty())
            assertNull(shadowOf(compose.activity).peekNextStartedActivityForResult())
        }
    }
}
