package ai.okou.android

import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.auth.scopeHash
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatCameraCapture
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.cameraCapturesRoot
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.chat.rememberChatAttachmentPicker
import ai.okou.android.chat.rememberChatCameraCapture
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h780dp-notnight",
    application = ComposerRootApplication::class,
)
class ChatCameraAttachmentRootTest {
    @get:Rule val compose = createEmptyComposeRule()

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
        val failures = mutableListOf<Throwable>()
        val cleanups: List<() -> Unit> =
            when (val current = ApplicationProvider.getApplicationContext<TestOkouApplication>()) {
                is ComposerRootApplication -> {
                    current.contextGate.countDown()
                    current.sendGate.countDown()
                    listOf(
                        { runBlocking { checkNotNull(current.journalStore).close() } },
                        { current.fixture.close() },
                        { current.cacheSnapshot.restore() },
                        { cameraCapturesRoot(current.cacheDir).deleteRecursively() },
                    )
                }
                is ReplyForkTestApplication -> {
                    current.readDrafts.countDown()
                    listOf(
                        { runBlocking { checkNotNull(current.journalStore).close() } },
                        { current.fixture.close() },
                        { cameraCapturesRoot(current.cacheDir).deleteRecursively() },
                    )
                }
                is ForYouRootApplication -> {
                    current.releaseSummary.countDown()
                    listOf(
                        { runBlocking { checkNotNull(current.journalStore).close() } },
                        { current.feed.close() },
                        { cameraCapturesRoot(current.cacheDir).deleteRecursively() },
                    )
                }
                else -> emptyList()
            }
        for (cleanup in cleanups) {
            try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun waitUntilIdle(timeoutMillis: Long = 10_000, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun waitForNode(matcher: SemanticsMatcher) {
        waitUntilIdle { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitForTag(tag: String) {
        waitUntilIdle { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun setCameraHardware(available: Boolean) {
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        shadowOf(context.packageManager)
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

    private fun withCameraUnavailableCheck(
        targetApp: TestOkouApplication = app,
        block: (String) -> Unit,
    ) {
        val shadowApp = shadowOf(targetApp)
        shadowApp.checkActivities(true)
        try {
            block(targetApp.getString(R.string.chat_attachment_camera_unavailable))
        } finally {
            shadowApp.checkActivities(false)
        }
    }

    private fun assertCameraUnavailableNotice(targetApp: TestOkouApplication = app) {
        withCameraUnavailableCheck(targetApp) { unavailable ->
            compose.onNodeWithTag("chat-options-camera").performClick()
            waitUntilIdle {
                compose.onAllNodes(hasText(unavailable)).fetchSemanticsNodes().isNotEmpty() &&
                    captureDirCount(targetApp) == 0
            }
            compose.onNodeWithText(unavailable).assertIsDisplayed()
        }
    }

    private fun dismissConnectorSheet() {
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        waitUntilIdle {
            compose.onAllNodesWithTag("connector-sheet").fetchSemanticsNodes().isEmpty()
        }
    }

    private fun sessionModel(activity: MainActivity): SessionModel =
        ViewModelProvider(activity)[SessionModel::class.java]

    private fun readyComposer(activity: MainActivity) =
        sessionModel(activity).uiState.value.ready?.composer

    private fun newComposerModel(
        owner: ViewModelStore,
        identity: WorkspaceIdentity,
        authorized: Boolean,
    ): ChatComposerModel =
        ViewModelProvider(
            owner,
            viewModelFactory {
                initializer {
                    ChatComposerModel(
                        app.composerService,
                        checkNotNull(app.journalStore),
                        identity,
                        { authorized },
                        {},
                        {},
                    )
                }
            },
        )[ChatComposerModel::class.java]

    private fun writeSampleJpeg(uri: Uri) {
        checkNotNull(app.contentResolver.openOutputStream(uri)).use { it.write(sampleJpeg) }
    }

    private fun capturePhotoBeforeProcessDeath(): Pair<Bundle, Int> {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val savedState = Bundle()
        try {
            openNewChat()
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").performClick()
            val started = checkNotNull(shadowOf(controller.get()).nextStartedActivityForResult)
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

    private fun openForYouWriteComposer(forYouApp: ForYouRootApplication) {
        waitForTag("for_you_entry")
        compose.onNodeWithTag("for_you_entry").performClick()
        val writeLabel = forYouApp.getString(R.string.for_you_write)
        waitForNode(hasText(writeLabel))
        compose.onNodeWithText(writeLabel).performScrollTo().performClick()
        waitForTag("chat-options-button")
    }

    private fun enableAttachmentFixture(
        uploadedNames: MutableList<String>,
        uploadedTypes: MutableList<String> = mutableListOf(),
    ) {
        val delegate = app.composerService
        val uploads =
            object : ChatAttachmentService {
                override suspend fun uploadChatAttachment(
                    file: File,
                    attachment: DraftChatAttachment,
                    progress: (Long) -> Unit,
                ): ChatAttachmentReference {
                    uploadedNames += attachment.filename
                    uploadedTypes += attachment.contentType
                    return ChatAttachmentReference(
                        attachment.key,
                        attachment.filename,
                        attachment.contentType,
                        file.length(),
                        "/artifacts/${attachment.key.replace("-", "")}.jpg",
                    )
                }

                override suspend fun saveAttachmentDraft(
                    target: ServerDraftTarget,
                    text: String,
                    attachments: List<ChatAttachmentReference>,
                ) {
                    app.fixture.drafts["/api/chat-drafts/composer"] =
                        plainDraftDocument(text, attachments)
                }
            }
        app.composerService =
            object : ChatComposerService by delegate {
                override val attachmentService: ChatAttachmentService = uploads
            }
    }

    private fun openNewChat() {
        waitForNode(hasText("New chat"))
        compose.onNodeWithText("New chat").performClick()
        waitForTag("chat-options-button")
    }

    @Suppress("DEPRECATION")
    private fun outputUriOf(intent: Intent): Uri =
        checkNotNull(intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT))

    private fun captureDirCount(context: TestOkouApplication = app): Int =
        cameraCapturesRoot(context.cacheDir).listFiles()?.size ?: 0

    @Test
    fun chatOptionsHidesTakePhotoWhenCameraFeatureIsAbsent() {
        withNewChatScenario(cameraAvailable = false) {
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-photos").assertIsDisplayed()
            compose.onNodeWithTag("chat-options-files").assertIsDisplayed()
            compose.onNodeWithTag("chat-options-camera").assertDoesNotExist()
        }
    }

    @Test
    fun chatOptionsPlacesTakePhotoBetweenPhotosAndFilesAndDeclaresNoCameraPermission() {
        val permissions =
            app.packageManager
                .getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions
                .orEmpty()
        assertFalse(Manifest.permission.CAMERA in permissions)

        withNewChatScenario {
            compose.onNodeWithTag("chat-options-button").performClick()
            val photos = compose.onNodeWithTag("chat-options-photos").assertIsDisplayed()
            val camera = compose.onNodeWithTag("chat-options-camera").assertIsDisplayed()
            val files = compose.onNodeWithTag("chat-options-files").assertIsDisplayed()
            compose
                .onNodeWithText(app.getString(R.string.chat_attachment_take_photo))
                .assertIsDisplayed()

            val photosBounds = photos.getUnclippedBoundsInRoot()
            val cameraBounds = camera.getUnclippedBoundsInRoot()
            val filesBounds = files.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected Take photo below Photos ($photosBounds vs $cameraBounds)",
                photosBounds.top < cameraBounds.top,
            )
            assertTrue(
                "Expected Take photo above Files ($cameraBounds vs $filesBounds)",
                cameraBounds.top < filesBounds.top,
            )
        }
    }

    @Test
    fun takingPhotoWritesViaFileProviderAttachesUploadsAndDeletesTempFile() {
        val uploadedNames = CopyOnWriteArrayList<String>()
        val uploadedTypes = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames, uploadedTypes)

        withNewChatScenario { scenario ->
            val input = compose.onNodeWithTag("message_input")
            input.performClick().assertIsFocused().performTextInput("Check this photo")
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").performClick()

            lateinit var launchIntent: Intent
            var requestCode = 0
            scenario.onActivity { activity ->
                val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                launchIntent = started.intent
                requestCode = started.requestCode
            }
            assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, launchIntent.action)
            val outputUri = outputUriOf(launchIntent)
            assertEquals("${app.packageName}.chat-attachments", outputUri.authority)
            assertEquals(1, captureDirCount())

            writeSampleJpeg(outputUri)
            scenario.onActivity { activity ->
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        requestCode,
                        Activity.RESULT_OK,
                        null,
                    ),
                )
            }

            waitUntilIdle { uploadedNames.size == 1 && captureDirCount() == 0 }
            val filename = uploadedNames.single()
            assertTrue(
                "Unexpected captured filename: $filename",
                Regex("""^Photo \d{4}-\d{2}-\d{2} \d{2}-\d{2}-\d{2}\.jpg$""").matches(filename),
            )
            assertEquals(listOf("image/jpeg"), uploadedTypes)
            compose.onNodeWithContentDescription(filename).assertIsDisplayed()
            input.assertTextContains("Check this photo").assertIsFocused()
            assertEquals(0, captureDirCount())
        }
    }

    @Test
    fun cancellingCameraDeletesTempFilePreservesDraftSelectionAndRestoresEditorFocus() {
        withNewChatScenario { scenario ->
            val input = compose.onNodeWithTag("message_input")
            input.performClick().assertIsFocused().performTextInput("Draft before camera")
            input.performTextInputSelection(TextRange(5))

            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").performClick()
            assertEquals(1, captureDirCount())

            scenario.onActivity { activity ->
                val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, started.intent.action)
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        started.requestCode,
                        Activity.RESULT_CANCELED,
                        null,
                    ),
                )
            }

            waitUntilIdle { captureDirCount() == 0 }
            input.assertTextContains("Draft before camera").assertIsFocused()
            assertEquals(
                TextRange(5),
                input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )
            scenario.onActivity { activity ->
                assertTrue(
                    checkNotNull(readyComposer(activity))
                        .uiState
                        .value
                        .attachments(ComposerTarget())
                        .isEmpty(),
                )
            }
        }
    }

    @Test
    fun emptyCameraCaptureDeletesTempFileAndLeavesDraftUnchanged() {
        withNewChatScenario { scenario ->
            val input = compose.onNodeWithTag("message_input")
            input.performClick().assertIsFocused().performTextInput("Draft stays clean")

            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").performClick()
            assertEquals(1, captureDirCount())

            scenario.onActivity { activity ->
                val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        started.requestCode,
                        Activity.RESULT_OK,
                        null,
                    ),
                )
            }

            waitUntilIdle { captureDirCount() == 0 }
            input.assertTextContains("Draft stays clean").assertIsFocused()
            scenario.onActivity { activity ->
                assertTrue(
                    checkNotNull(readyComposer(activity))
                        .uiState
                        .value
                        .attachments(ComposerTarget())
                        .isEmpty(),
                )
            }
        }
    }

    @Test
    fun missingCameraActivityDeletesTempFileAndShowsUnavailableSnackbar() {
        withNewChatScenario {
            compose.onNodeWithTag("chat-options-button").performClick()
            assertCameraUnavailableNotice()
        }
    }

    @Test
    @Config(application = ReplyForkTestApplication::class)
    fun existingChatAndReplyForkExposeTakePhotoAndShowForkUnavailableFeedback() {
        setCameraHardware(true)
        val forkApp = ApplicationProvider.getApplicationContext<ReplyForkTestApplication>()
        forkApp.readDrafts.countDown()

        ActivityScenario.launch(MainActivity::class.java).use {
            waitForNode(hasText("Personal chat"))
            compose.onNodeWithText("Personal chat").performClick()
            val forkButton = hasContentDescription("Fork from here")
            waitForNode(forkButton)

            // Existing chat exposes Take photo.
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").assertIsDisplayed().assertIsEnabled()
            dismissConnectorSheet()

            // Reply Fork exposes Take photo and renders unavailable Snackbar inside its sheet.
            compose.onNode(forkButton).performClick()
            val dialog = hasAnyAncestor(isDialog())
            waitForNode(hasTestTag("chat-options-button") and dialog)
            compose.onNode(hasTestTag("chat-options-button") and dialog).performClick()
            compose.onNodeWithTag("chat-options-camera").assertIsDisplayed().assertIsEnabled()
            withCameraUnavailableCheck(forkApp) { unavailable ->
                compose.onNodeWithTag("chat-options-camera").performClick()
                waitUntilIdle {
                    compose.onAllNodes(hasText(unavailable)).fetchSemanticsNodes().isNotEmpty() &&
                        captureDirCount(forkApp) == 0
                }
                compose.onNodeWithText(unavailable).assertIsDisplayed()
                // Reopening Chat Options while the notice is visible hands off the single Snackbar.
                compose.onNode(hasTestTag("chat-options-button") and dialog).performClick()
                compose.onNodeWithTag("chat-options-camera").assertIsDisplayed()
                assertEquals(
                    1,
                    compose.onAllNodes(hasText(unavailable)).fetchSemanticsNodes().size,
                )
            }
        }
    }

    @Test
    fun provisionalNewChatShowsCameraUnavailableSnackbarBeforeListSync() {
        val listRequested = CountDownLatch(1)
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { containsCreatedChat ->
            if (containsCreatedChat) {
                listRequested.countDown()
                releaseList.await()
            }
        }

        try {
            withNewChatScenario { scenario ->
                val input = compose.onNodeWithTag("message_input")
                input.performClick().performTextInput("First message")
                compose.onNodeWithContentDescription("Send").performClick()
                waitUntilIdle {
                    var created = false
                    scenario.onActivity { activity ->
                        created =
                            listRequested.count == 0L &&
                                readyComposer(activity)
                                    ?.uiState
                                    ?.value
                                    ?.entry(ComposerTarget())
                                    ?.createdThreadId != null
                    }
                    created
                }

                compose.onNodeWithTag("chat-options-button").performClick()
                assertCameraUnavailableNotice()
            }
        } finally {
            releaseList.countDown()
        }
    }

    @Test
    @Config(application = ForYouRootApplication::class)
    fun forYouDirectionComposerExposesTakePhoto() {
        setCameraHardware(true)
        val forYouApp = ApplicationProvider.getApplicationContext<ForYouRootApplication>()
        forYouApp.releaseSummary.countDown()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openForYouWriteComposer(forYouApp)
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("chat-options-camera").performClick()
            scenario.onActivity { activity ->
                val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, started.intent.action)
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        started.requestCode,
                        Activity.RESULT_CANCELED,
                        null,
                    ),
                )
            }
            waitUntilIdle { captureDirCount(forYouApp) == 0 }
        }
    }

    @Test
    fun capturedPhotoSurvivesProcessDeathDuringColdStartAndUploadsAfterVerification() {
        val uploadedNames = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames)
        val auth = app.authentication as TestAuthentication
        auth.state.value =
            testAuthenticationState()
                .copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
        prepareComposerApp()
        val (savedState, requestCode) = capturePhotoBeforeProcessDeath()

        // Hold workspace verification in the recreated process so OpeningWorkspace stays Cached /
        // CheckingAccess while the camera result is delivered.
        val refreshGate = CompletableDeferred<Unit>()
        auth.refreshAction = { refreshGate.await() }
        withRecreatedActivity(savedState, onBeforeDestroy = { refreshGate.complete(Unit) }) {
            recreatedActivity ->
            assertTrue(
                recreatedActivity.activityResultRegistry.dispatchResult(
                    requestCode,
                    Activity.RESULT_OK,
                    null,
                ),
            )
            waitUntilIdle {
                val state = sessionModel(recreatedActivity).uiState.value
                val composer =
                    (state.opening as? OpeningWorkspace.Cached)?.draftComposer
                        ?: (state.opening as? OpeningWorkspace.CheckingAccess)?.draftComposer
                composer?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.staged ==
                    true && captureDirCount() == 0
            }
            assertTrue(uploadedNames.isEmpty())

            refreshGate.complete(Unit)
            waitUntilIdle { uploadedNames.size == 1 }
            val filename = uploadedNames.single()
            assertNotNull(filename)
            compose.onNodeWithContentDescription(filename).assertIsDisplayed()
        }
    }

    @Test
    fun capturedPhotoSurvivesWorkspaceReauthorizationAfterProcessDeath() {
        val uploadedNames = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames)
        val auth = app.authentication as TestAuthentication
        auth.state.value =
            testAuthenticationState()
                .copy(
                    membershipAccess =
                        listOf(MembershipAccess("org-a", "org:member", listOf("old"))),
                )
        prepareComposerApp()
        val (savedState, requestCode) = capturePhotoBeforeProcessDeath()

        // Return updated membership access during refresh so SessionModel retires the cached
        // composer and replaces it for the same workspace.
        val refreshGate = CompletableDeferred<Unit>()
        auth.refreshedMembership = { MembershipAccess("org-a", "org:admin", emptyList()) }
        auth.refreshAction = { refreshGate.await() }
        withRecreatedActivity(savedState, onBeforeDestroy = { refreshGate.complete(Unit) }) {
            recreatedActivity ->
            waitUntilIdle {
                sessionModel(recreatedActivity).uiState.value.opening is OpeningWorkspace.Cached
            }
            refreshGate.complete(Unit)
            assertTrue(
                recreatedActivity.activityResultRegistry.dispatchResult(
                    requestCode,
                    Activity.RESULT_OK,
                    null,
                ),
            )
            waitUntilIdle {
                sessionModel(recreatedActivity).uiState.value.ready != null &&
                    uploadedNames.size == 1 &&
                    captureDirCount() == 0
            }
            val ready = checkNotNull(sessionModel(recreatedActivity).uiState.value.ready)
            assertEquals(
                scopeHash(listOf("org:admin", "org:admin", "known")),
                ready.identity.authorizationScope,
            )
            val filename = uploadedNames.single()
            assertEquals(
                filename,
                ready.composer.uiState.value.attachments(ComposerTarget()).single().filename,
            )
            openNewChat()
            compose.onNodeWithContentDescription(filename).assertIsDisplayed()
            assertEquals(0, captureDirCount())
        }
    }

    @Test
    fun staleComposerDefersPendingCapturedPhotoUntilReplacementAcceptsIt() {
        val uploadedNames = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames)
        prepareComposerApp()
        val identity = WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "session-a", "org-a")
        val retiredOwner = ViewModelStore()
        val activeOwner = ViewModelStore()
        try {
            val retiredComposer = newComposerModel(retiredOwner, identity, authorized = false)
            val activeComposer = newComposerModel(activeOwner, identity, authorized = true)
            val composerState = mutableStateOf(retiredComposer)
            lateinit var capture: ChatCameraCapture

            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        capture =
                            rememberChatCameraCapture(
                                activeWorkspaceKey = identity.workspaceStorageKey(),
                                composer = composerState.value,
                                clearPending = false,
                            )
                    }
                }
                compose.waitForIdle()

                scenario.onActivity { activity ->
                    capture.launch(identity.workspaceStorageKey(), "new:", "new:") {}
                    val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                    writeSampleJpeg(outputUriOf(started.intent))
                    assertTrue(
                        activity.activityResultRegistry.dispatchResult(
                            started.requestCode,
                            Activity.RESULT_OK,
                            null,
                        ),
                    )
                }
                compose.waitForIdle()
                shadowOf(Looper.getMainLooper()).idle()

                // Retired composer must reject without discarding pending state or temp capture.
                assertTrue(capture.active)
                assertEquals(1, captureDirCount())
                assertTrue(uploadedNames.isEmpty())
                assertTrue(retiredComposer.uiState.value.attachments(ComposerTarget()).isEmpty())

                compose.runOnUiThread { composerState.value = activeComposer }
                compose.waitForIdle()
                waitUntilIdle {
                    uploadedNames.size == 1 && captureDirCount() == 0 && !capture.active
                }
                val attachment = activeComposer.uiState.value.attachments(ComposerTarget()).single()
                assertEquals(uploadedNames.single(), attachment.filename)
                assertNotNull(attachment.reference)
            }
        } finally {
            activeOwner.clear()
            retiredOwner.clear()
        }
    }

    @Test
    fun workspaceChangeAfterProcessDeathDiscardsPendingCaptureWithoutAttaching() {
        val uploadedNames = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames)
        val auth = app.authentication as TestAuthentication
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        prepareComposerApp()
        val (savedState, requestCode) = capturePhotoBeforeProcessDeath()

        // Simulate active workspace changing to org-b before the recreated Activity resumes.
        auth.state.value =
            testAuthenticationState()
                .copy(
                    session =
                        checkNotNull(testAuthenticationState().session).copy(workspaceId = "org-b"),
                )
        withRecreatedActivity(savedState) { recreatedActivity ->
            recreatedActivity.activityResultRegistry.dispatchResult(
                requestCode,
                Activity.RESULT_OK,
                null,
            )
            waitUntilIdle { captureDirCount() == 0 }
            assertTrue(
                readyComposer(recreatedActivity)
                    ?.uiState
                    ?.value
                    ?.attachments(ComposerTarget())
                    .isNullOrEmpty(),
            )
            assertTrue(uploadedNames.isEmpty())
        }
    }

    @Test
    fun inFlightSignOutDiscardsPendingCaptureWithoutAttaching() {
        val uploadedNames = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames)
        val auth = app.authentication as TestAuthentication
        val signOutGate = CompletableDeferred<Unit>()
        auth.signOutAction = {
            signOutGate.await()
            error("Sign-out aborted")
        }

        withNewChatScenario { scenario ->
            try {
                compose.onNodeWithTag("chat-options-button").performClick()
                compose.onNodeWithTag("chat-options-camera").performClick()

                var requestCode = 0
                scenario.onActivity { activity ->
                    val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                    requestCode = started.requestCode
                    writeSampleJpeg(outputUriOf(started.intent))
                }
                assertEquals(1, captureDirCount())

                scenario.onActivity { activity ->
                    val session = sessionModel(activity)
                    session.signOut(session.uiState.value.generation)
                }
                waitUntilIdle { captureDirCount() == 0 }

                scenario.onActivity { activity ->
                    activity.activityResultRegistry.dispatchResult(
                        requestCode,
                        Activity.RESULT_OK,
                        null,
                    )
                }
                waitUntilIdle { captureDirCount() == 0 }
                scenario.onActivity { activity ->
                    assertTrue(
                        readyComposer(activity)
                            ?.uiState
                            ?.value
                            ?.attachments(ComposerTarget())
                            .isNullOrEmpty(),
                    )
                }
                assertTrue(uploadedNames.isEmpty())
            } finally {
                signOutGate.complete(Unit)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h560dp-notnight")
    fun compactLargeTextChatOptionsKeepsTakePhotoReadableAndAccessible() {
        val originalScale = RuntimeEnvironment.getFontScale()
        RuntimeEnvironment.setFontScale(2f)
        try {
            withNewChatScenario {
                compose.onNodeWithTag("chat-options-button").performClick()
                compose
                    .onNodeWithTag("chat-options-camera")
                    .assertIsDisplayed()
                    .assertIsEnabled()
                    .assertHeightIsAtLeast(48.dp)
                compose
                    .onNodeWithText(app.getString(R.string.chat_attachment_take_photo))
                    .assertIsDisplayed()
            }
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    fun sameFramePickerAndCameraLaunchesPreventConcurrentActivityStarts() {
        prepareComposerApp()
        val identity = WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "session-a", "org-a")
        val owner = ViewModelStore()
        try {
            val composer = newComposerModel(owner, identity, authorized = true)
            lateinit var picker: ChatAttachmentPicker

            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        val camera =
                            rememberChatCameraCapture(
                                activeWorkspaceKey = identity.workspaceStorageKey(),
                                composer = composer,
                                clearPending = false,
                            )
                        picker = rememberChatAttachmentPicker(composer, camera)
                    }
                }
                compose.waitForIdle()

                scenario.onActivity { activity ->
                    // Same-frame pick followed by takePhoto and a second pick must launch once.
                    picker.pick(false, "new:", "new:", null)
                    picker.takePhoto("new:", "new:") {}
                    picker.pick(true, "new:", "new:", null)
                    val first = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, first.intent.action)
                    assertNull(shadowOf(activity).nextStartedActivityForResult)
                    assertEquals(0, captureDirCount())
                    assertTrue(
                        activity.activityResultRegistry.dispatchResult(
                            first.requestCode,
                            Activity.RESULT_CANCELED,
                            null,
                        ),
                    )
                }
                compose.waitForIdle()

                scenario.onActivity { activity ->
                    // Same-frame takePhoto followed by pick and a second takePhoto must launch
                    // only the camera intent.
                    picker.takePhoto("new:", "new:") {}
                    picker.pick(false, "new:", "new:", null)
                    picker.takePhoto("new:", "new:") {}
                    val cameraStart = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                    assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, cameraStart.intent.action)
                    assertNull(shadowOf(activity).nextStartedActivityForResult)
                    assertEquals(1, captureDirCount())
                    assertTrue(
                        activity.activityResultRegistry.dispatchResult(
                            cameraStart.requestCode,
                            Activity.RESULT_CANCELED,
                            null,
                        ),
                    )
                }
                waitUntilIdle { captureDirCount() == 0 }
            }
        } finally {
            owner.clear()
        }
    }

    @Test
    @Config(application = ForYouRootApplication::class)
    fun lockedComposerDisablesChatOptionsAndBlocksCameraLaunch() {
        setCameraHardware(true)
        val forYouApp = ApplicationProvider.getApplicationContext<ForYouRootApplication>()
        forYouApp.releaseSummary.countDown()
        val submitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        forYouApp.feed.composer.beforeSendReturn = {
            submitted.countDown()
            release.await()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                openForYouWriteComposer(forYouApp)
                compose.onNodeWithTag("chat-options-button").assertIsEnabled().performClick()
                compose.onNodeWithTag("chat-options-camera").assertIsDisplayed().assertIsEnabled()
                dismissConnectorSheet()
                compose
                    .onNodeWithTag("message_input")
                    .performClick()
                    .performTextInput("Lock composer while sending")
                compose
                    .onNodeWithContentDescription(forYouApp.getString(R.string.composer_send))
                    .performClick()
                waitUntilIdle { submitted.count == 0L }
                compose
                    .onNodeWithTag("chat-options-button")
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
                compose.onNodeWithTag("chat-options-camera").assertDoesNotExist()
                scenario.onActivity { activity ->
                    assertNull(shadowOf(activity).nextStartedActivityForResult)
                }
            } finally {
                release.countDown()
            }
        }
    }
}
