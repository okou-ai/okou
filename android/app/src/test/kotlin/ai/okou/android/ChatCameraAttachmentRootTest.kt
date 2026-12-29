package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.feature.composer.R as ComposerR
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.test.core.app.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h780dp-notnight",
    application = ComposerRootApplication::class,
)
internal class ChatCameraAttachmentRootTest : EmptyComposeFixture() {
    private val uploadedNames = CopyOnWriteArrayList<String>()

    private val sampleJpeg: ByteArray by lazy {
        ByteArrayOutputStream()
            .also { out ->
                Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                    .compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            .toByteArray()
    }

    private val app: ComposerRootApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun closeFixture() {
        val current = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val extra: List<() -> Unit> =
            when (current) {
                is ComposerRootApplication -> {
                    current.contextGate.countDown()
                    current.sendGate.countDown()
                    listOf({ current.fixture.close() }, { current.cacheSnapshot.restore() })
                }
                is ReplyForkTestApplication -> {
                    current.readDrafts.countDown()
                    listOf { current.fixture.close() }
                }
                is ForYouRootApplication -> {
                    current.releaseSummary.countDown()
                    listOf { current.feed.close() }
                }
                else -> emptyList()
            }
        if (extra.isNotEmpty())
            runAllCleanups(
                buildList {
                    add { runBlocking { checkNotNull(current.journalStore).close() } }
                    addAll(extra)
                    add { cameraCapturesRoot(current.cacheDir).deleteRecursively() }
                },
            )
    }

    private fun setCameraHardware(available: Boolean) {
        shadowOf(ApplicationProvider.getApplicationContext<TestOkouApplication>().packageManager)
            .setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, available)
    }

    private fun prepareComposerApp(cameraAvailable: Boolean = true) {
        setCameraHardware(cameraAvailable)
        app.contextGate.countDown()
        app.sendGate.countDown()
    }

    private fun withNewChatScenario(
        cameraAvailable: Boolean = true,
        block: (ActivityScenario<MainActivity>) -> Unit,
    ) {
        prepareComposerApp(cameraAvailable)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openNewChat()
            block(scenario)
        }
    }

    private fun assertCameraUnavailableNotice(
        targetApp: TestOkouApplication = app,
        afterDisplayed: (String) -> Unit = {},
    ) {
        withCheckedActivities(targetApp) {
            val unavailable =
                targetApp.getString(ComposerR.string.chat_attachment_camera_unavailable)
            tag("chat-options-camera").performClick()
            waitMainIdle { hasAny(hasText(unavailable)) && captureDirCount(targetApp) == 0 }
            text(unavailable).assertIsDisplayed()
            afterDisplayed(unavailable)
        }
    }

    private fun readyComposer(activity: MainActivity) =
        activity.sessionModel().uiState.value.ready?.composer

    private fun MainActivity.assertNoNewChatAttachments(requireReady: Boolean = true) {
        val composer = if (requireReady) checkNotNull(readyComposer(this)) else readyComposer(this)
        assertTrue(composer?.uiState?.value?.attachments(ComposerTarget()).isNullOrEmpty())
    }

    private fun ComponentActivity.nextStarted(expectedAction: String? = null) =
        checkNotNull(shadowOf(this).nextStartedActivityForResult).also {
            if (expectedAction != null) assertEquals(expectedAction, it.intent.action)
        }

    private fun ComponentActivity.dispatchResult(
        requestCode: Int,
        resultCode: Int,
        requireHandled: Boolean = true,
    ) {
        val handled = activityResultRegistry.dispatchResult(requestCode, resultCode, null)
        if (requireHandled) assertTrue(handled)
    }

    private fun ActivityScenario<MainActivity>.captureNextPhoto(
        expectedAction: String? = null,
        onUri: (Uri) -> Unit = {},
    ): Int {
        var requestCode = 0
        onActivity { activity ->
            val started = activity.nextStarted(expectedAction)
            requestCode = started.requestCode
            val uri = outputUriOf(started.intent)
            onUri(uri)
            writeSampleJpeg(uri)
        }
        return requestCode
    }

    private fun writeSampleJpeg(uri: Uri) {
        checkNotNull(app.contentResolver.openOutputStream(uri)).use { it.write(sampleJpeg) }
    }

    private fun capturePhotoBeforeProcessDeath(
        configureAuth: (TestAuthentication) -> Unit,
    ): Pair<Bundle, Int> {
        app.enableAttachmentFixture(uploadedNames)
        configureAuth(app.authentication as TestAuthentication)
        prepareComposerApp()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val savedState = Bundle()
        try {
            openNewChat()
            launchCameraFromOptions()
            val started = controller.get().nextStarted()
            writeSampleJpeg(outputUriOf(started.intent))
            controller.pause().saveInstanceState(savedState).stop().destroy()
            return savedState to started.requestCode
        } catch (error: Throwable) {
            controller.destroy()
            throw error
        }
    }

    private fun withRecreatedActivity(
        savedState: Bundle,
        onBeforeDestroy: () -> Unit = {},
        block: (MainActivity) -> Unit,
    ) {
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create(savedState)
                .start()
                .resume()
                .visible()
        try {
            block(controller.get())
        } finally {
            onBeforeDestroy()
            controller.pause().stop().destroy()
        }
    }

    private fun openNewChat() {
        waitMainNode(hasText("New Message"))
        text("New Message").clickAndExpect { waitMainTag("chat-options-button") }
    }

    private fun launchCameraFromOptions() {
        clickThrough(tag("chat-options-button"), tag("chat-options-camera"))
    }

    private fun outputUriOf(intent: Intent): Uri =
        checkNotNull(
            IntentCompat.getParcelableExtra(intent, MediaStore.EXTRA_OUTPUT, Uri::class.java),
        )

    private fun captureDirCount(context: TestOkouApplication = app): Int =
        cameraCapturesRoot(context.cacheDir).listFiles()?.size ?: 0

    @Test
    fun chatOptionsHidesTakePhotoWhenCameraFeatureIsAbsent() =
        withNewChatScenario(cameraAvailable = false) {
            tag("chat-options-button").performClick()
            assertDisplayed(tag("chat-options-photos"), tag("chat-options-files"))
            tag("chat-options-camera").assertDoesNotExist()
        }

    @Test
    fun missingCameraActivityDeletesTempFileAndShowsUnavailableSnackbar() = withNewChatScenario {
        tag("chat-options-button").clickAndExpect { assertCameraUnavailableNotice() }
    }

    private fun recreateWithPendingPhoto(
        permissions: List<String> = emptyList(),
        refreshed: MembershipAccess? = null,
        verify: (MainActivity, Int, CompletableDeferred<Unit>) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val cached = MembershipAccess("org-a", "org:member", permissions)
        val (savedState, requestCode) =
            capturePhotoBeforeProcessDeath {
                it.state.value = testAuthenticationState().copy(membershipAccess = listOf(cached))
            }
        val refreshGate = CompletableDeferred<Unit>()
        if (refreshed != null) auth.refreshedMembership = { refreshed }
        auth.refreshAction = { refreshGate.await() }
        withRecreatedActivity(savedState, onBeforeDestroy = { refreshGate.complete(Unit) }) {
            verify(it, requestCode, refreshGate)
        }
    }

    @Test
    fun capturedPhotoSurvivesWorkspaceReauthorizationAfterProcessDeath() =
        recreateWithPendingPhoto(
            permissions = listOf("old"),
            refreshed = MembershipAccess("org-a", "org:admin", emptyList()),
        ) { activity, requestCode, refreshGate ->
            waitMainIdle {
                activity.sessionModel().uiState.value.opening is OpeningWorkspace.Cached
            }
            refreshGate.complete(Unit)
            activity.dispatchResult(requestCode, Activity.RESULT_OK)
            waitMainIdle {
                activity.sessionModel().uiState.value.ready != null &&
                    uploadedNames.size == 1 &&
                    captureDirCount() == 0
            }
            val ready = checkNotNull(activity.sessionModel().uiState.value.ready)
            val expected = scopeHash(listOf("org:admin", "org:admin", "known"))
            assertEquals(expected, ready.identity.authorizationScope)
            val filename = uploadedNames.single()
            val actual =
                ready.composer.uiState.value.attachments(ComposerTarget()).single().filename
            assertEquals(filename, actual)
            openNewChat()
            desc(filename).assertIsDisplayed()
            assertEquals(0, captureDirCount())
        }

    @Test
    fun workspaceChangeAfterProcessDeathDiscardsPendingCaptureWithoutAttaching() {
        val auth = app.authentication as TestAuthentication
        val (savedState, requestCode) =
            capturePhotoBeforeProcessDeath {
                it.available =
                    listOf(
                        WorkspaceMembership("org-a", "Workspace A", "org:member"),
                        WorkspaceMembership("org-b", "Workspace B", "org:member"),
                    )
            }
        // Simulate active workspace changing to org-b before the recreated Activity resumes.
        auth.state.value = testAuthenticationState(workspace = "org-b")
        withRecreatedActivity(savedState) { activity ->
            activity.dispatchResult(requestCode, Activity.RESULT_OK, requireHandled = false)
            waitMainIdle { captureDirCount() == 0 }
            activity.assertNoNewChatAttachments(requireReady = false)
            assertTrue(uploadedNames.isEmpty())
        }
    }

    @Test
    fun inFlightSignOutDiscardsPendingCaptureWithoutAttaching() {
        app.enableAttachmentFixture(uploadedNames)
        val auth = app.authentication as TestAuthentication
        val signOutGate = CompletableDeferred<Unit>()
        auth.signOutAction = {
            signOutGate.await()
            error("Sign-out aborted")
        }
        withNewChatScenario { scenario ->
            completeOnExit(signOutGate) {
                launchCameraFromOptions()
                val requestCode = scenario.captureNextPhoto()
                assertEquals(1, captureDirCount())
                scenario.onActivity { activity ->
                    val session = activity.sessionModel()
                    session.signOut(session.uiState.value.generation)
                }
                waitMainIdle { captureDirCount() == 0 }
                scenario.onActivity {
                    it.dispatchResult(requestCode, Activity.RESULT_OK, requireHandled = false)
                }
                waitMainIdle { captureDirCount() == 0 }
                scenario.onActivity { it.assertNoNewChatAttachments(requireReady = false) }
                assertTrue(uploadedNames.isEmpty())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h560dp-notnight")
    fun compactLargeTextChatOptionsKeepsTakePhotoReadableAndAccessible() =
        withTestFontScale(2f) {
            withNewChatScenario {
                tag("chat-options-button").performClick()
                tag("chat-options-camera").assertDisplayedAndEnabled().assertHeightIsAtLeast(48.dp)
                text(app.getString(ComposerR.string.chat_attachment_camera)).assertIsDisplayed()
            }
        }
}
