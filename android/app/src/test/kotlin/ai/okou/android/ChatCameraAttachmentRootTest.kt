package ai.okou.android

import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.cameraCapturesRoot
import ai.okou.android.chat.plainDraftDocument
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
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
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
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

    @Before
    fun initializeAttachmentProvider() {
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        // Resolve the manifest provider for this test's application and cache directory.
        checkNotNull(
                context.contentResolver.acquireContentProviderClient(
                    "${context.packageName}.chat-attachments",
                ),
            )
            .close()
    }

    @After
    fun closeFixture() {
        val failures = mutableListOf<Throwable>()
        when (val current = ApplicationProvider.getApplicationContext<TestOkouApplication>()) {
            is ComposerRootApplication -> {
                current.contextGate.countDown()
                current.sendGate.countDown()
                for (cleanup in
                    listOf<() -> Unit>(
                        { runBlocking { checkNotNull(current.journalStore).close() } },
                        { current.fixture.close() },
                        { current.cacheSnapshot.restore() },
                        { cameraCapturesRoot(current.cacheDir).deleteRecursively() },
                    )) {
                    try {
                        cleanup()
                    } catch (error: Throwable) {
                        failures += error
                    }
                }
            }
            is ReplyForkTestApplication -> {
                current.readDrafts.countDown()
                for (cleanup in
                    listOf<() -> Unit>(
                        { runBlocking { checkNotNull(current.journalStore).close() } },
                        { current.fixture.close() },
                        { cameraCapturesRoot(current.cacheDir).deleteRecursively() },
                    )) {
                    try {
                        cleanup()
                    } catch (error: Throwable) {
                        failures += error
                    }
                }
            }
            is ForYouRootApplication -> {
                current.releaseSummary.countDown()
                for (cleanup in
                    listOf<() -> Unit>(
                        { runBlocking { checkNotNull(current.journalStore).close() } },
                        { current.feed.close() },
                        { cameraCapturesRoot(current.cacheDir).deleteRecursively() },
                    )) {
                    try {
                        cleanup()
                    } catch (error: Throwable) {
                        failures += error
                    }
                }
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

    private fun setCameraHardware(available: Boolean) {
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        shadowOf(context.packageManager)
            .setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, available)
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
        waitUntilIdle {
            compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("New chat").performClick()
        waitUntilIdle {
            compose.onAllNodesWithTag("chat-options-button").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Suppress("DEPRECATION")
    private fun outputUriOf(intent: Intent): Uri =
        checkNotNull(intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT))

    private fun captureDirCount(context: TestOkouApplication = app): Int =
        cameraCapturesRoot(context.cacheDir).listFiles()?.size ?: 0

    @Test
    fun chatOptionsHidesTakePhotoWhenCameraFeatureIsAbsent() {
        setCameraHardware(false)
        app.contextGate.countDown()
        app.sendGate.countDown()
        ActivityScenario.launch(MainActivity::class.java).use {
            openNewChat()
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-photos").assertIsDisplayed()
            compose.onNodeWithTag("chat-options-files").assertIsDisplayed()
            compose.onNodeWithTag("chat-options-camera").assertDoesNotExist()
        }
    }

    @Test
    fun chatOptionsPlacesTakePhotoBetweenPhotosAndFilesAndDeclaresNoCameraPermission() {
        setCameraHardware(true)
        app.contextGate.countDown()
        app.sendGate.countDown()
        val permissions =
            app.packageManager
                .getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions
                .orEmpty()
        assertFalse(Manifest.permission.CAMERA in permissions)

        ActivityScenario.launch(MainActivity::class.java).use {
            openNewChat()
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
        setCameraHardware(true)
        val uploadedNames = CopyOnWriteArrayList<String>()
        val uploadedTypes = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames, uploadedTypes)
        app.contextGate.countDown()
        app.sendGate.countDown()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openNewChat()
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

            checkNotNull(app.contentResolver.openOutputStream(outputUri)).use { stream ->
                stream.write(sampleJpeg)
            }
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
        setCameraHardware(true)
        app.contextGate.countDown()
        app.sendGate.countDown()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openNewChat()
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
                val composer =
                    checkNotNull(
                        ViewModelProvider(activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.composer,
                    )
                assertTrue(composer.uiState.value.attachments(ComposerTarget()).isEmpty())
            }
        }
    }

    @Test
    fun emptyCameraCaptureDeletesTempFileAndLeavesDraftUnchanged() {
        setCameraHardware(true)
        app.contextGate.countDown()
        app.sendGate.countDown()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openNewChat()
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
                val composer =
                    checkNotNull(
                        ViewModelProvider(activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.composer,
                    )
                assertTrue(composer.uiState.value.attachments(ComposerTarget()).isEmpty())
            }
        }
    }

    @Test
    fun missingCameraActivityDeletesTempFileAndShowsUnavailableSnackbar() {
        setCameraHardware(true)
        app.contextGate.countDown()
        app.sendGate.countDown()

        ActivityScenario.launch(MainActivity::class.java).use {
            openNewChat()
            compose.onNodeWithTag("chat-options-button").performClick()
            val shadowApp = shadowOf(app)
            shadowApp.checkActivities(true)
            try {
                compose.onNodeWithTag("chat-options-camera").performClick()
                val unavailable = app.getString(R.string.chat_attachment_camera_unavailable)
                waitUntilIdle {
                    compose.onAllNodes(hasText(unavailable)).fetchSemanticsNodes().isNotEmpty() &&
                        captureDirCount() == 0
                }
                compose.onNodeWithText(unavailable).assertIsDisplayed()
            } finally {
                shadowApp.checkActivities(false)
            }
        }
    }

    @Test
    @Config(application = ReplyForkTestApplication::class)
    fun existingChatAndReplyForkExposeTakePhotoAndShowForkUnavailableFeedback() {
        setCameraHardware(true)
        val forkApp = ApplicationProvider.getApplicationContext<ReplyForkTestApplication>()
        forkApp.readDrafts.countDown()

        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntilIdle {
                compose.onAllNodes(hasText("Personal chat")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Personal chat").performClick()
            val forkButton = hasContentDescription("Fork from here")
            waitUntilIdle { compose.onAllNodes(forkButton).fetchSemanticsNodes().isNotEmpty() }

            // Existing chat exposes Take photo.
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").assertIsDisplayed().assertIsEnabled()
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            waitUntilIdle {
                compose.onAllNodesWithTag("connector-sheet").fetchSemanticsNodes().isEmpty()
            }

            // Reply Fork exposes Take photo and renders unavailable Snackbar inside its sheet.
            compose.onNode(forkButton).performClick()
            val dialog = hasAnyAncestor(isDialog())
            waitUntilIdle {
                compose
                    .onAllNodes(hasTestTag("chat-options-button") and dialog)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNode(hasTestTag("chat-options-button") and dialog).performClick()
            compose.onNodeWithTag("chat-options-camera").assertIsDisplayed().assertIsEnabled()
            val shadowApp = shadowOf(forkApp)
            shadowApp.checkActivities(true)
            try {
                compose.onNodeWithTag("chat-options-camera").performClick()
                val unavailable = forkApp.getString(R.string.chat_attachment_camera_unavailable)
                waitUntilIdle {
                    compose.onAllNodes(hasText(unavailable)).fetchSemanticsNodes().isNotEmpty() &&
                        captureDirCount(forkApp) == 0
                }
                compose.onNodeWithText(unavailable).assertIsDisplayed()
            } finally {
                shadowApp.checkActivities(false)
            }
        }
    }

    @Test
    @Config(application = ForYouRootApplication::class)
    fun forYouDirectionComposerExposesTakePhoto() {
        setCameraHardware(true)
        val forYouApp = ApplicationProvider.getApplicationContext<ForYouRootApplication>()
        forYouApp.releaseSummary.countDown()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitUntilIdle {
                compose.onAllNodesWithTag("for_you_entry").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("for_you_entry").performClick()
            val writeLabel = forYouApp.getString(R.string.for_you_write)
            waitUntilIdle {
                compose.onAllNodes(hasText(writeLabel)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(writeLabel).performScrollTo().performClick()
            waitUntilIdle {
                compose.onAllNodesWithTag("chat-options-button").fetchSemanticsNodes().isNotEmpty()
            }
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
        setCameraHardware(true)
        val uploadedNames = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames)
        val auth = app.authentication as TestAuthentication
        auth.state.value =
            testAuthenticationState()
                .copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
        app.contextGate.countDown()
        app.sendGate.countDown()

        val firstController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val savedState = Bundle()
        var requestCode = 0
        lateinit var outputUri: Uri
        try {
            openNewChat()
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").performClick()
            val started = checkNotNull(shadowOf(firstController.get()).nextStartedActivityForResult)
            requestCode = started.requestCode
            outputUri = outputUriOf(started.intent)
            checkNotNull(app.contentResolver.openOutputStream(outputUri)).use { stream ->
                stream.write(sampleJpeg)
            }
            firstController.pause().saveInstanceState(savedState).stop().destroy()
        } catch (error: Throwable) {
            firstController.destroy()
            throw error
        }

        // Hold workspace verification in the recreated process so OpeningWorkspace stays Cached /
        // CheckingAccess while the camera result is delivered.
        val refreshGate = CompletableDeferred<Unit>()
        auth.refreshAction = { refreshGate.await() }
        val recreatedController =
            Robolectric.buildActivity(MainActivity::class.java)
                .create(savedState)
                .start()
                .resume()
                .visible()
        try {
            val recreatedActivity = recreatedController.get()
            assertTrue(
                recreatedActivity.activityResultRegistry.dispatchResult(
                    requestCode,
                    Activity.RESULT_OK,
                    null,
                ),
            )
            waitUntilIdle {
                val state =
                    ViewModelProvider(recreatedActivity)[SessionModel::class.java].uiState.value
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
        } finally {
            refreshGate.complete(Unit)
            recreatedController.pause().stop().destroy()
        }
    }

    @Test
    fun workspaceChangeAfterProcessDeathDiscardsPendingCaptureWithoutAttaching() {
        setCameraHardware(true)
        val uploadedNames = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames)
        val auth = app.authentication as TestAuthentication
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        app.contextGate.countDown()
        app.sendGate.countDown()

        val firstController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val savedState = Bundle()
        var requestCode = 0
        try {
            openNewChat()
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-camera").performClick()
            val started = checkNotNull(shadowOf(firstController.get()).nextStartedActivityForResult)
            requestCode = started.requestCode
            checkNotNull(app.contentResolver.openOutputStream(outputUriOf(started.intent))).use {
                it.write(sampleJpeg)
            }
            firstController.pause().saveInstanceState(savedState).stop().destroy()
        } catch (error: Throwable) {
            firstController.destroy()
            throw error
        }

        // Simulate active workspace changing to org-b before the recreated Activity resumes.
        auth.state.value =
            testAuthenticationState()
                .copy(
                    session =
                        checkNotNull(testAuthenticationState().session).copy(workspaceId = "org-b"),
                )
        val recreatedController =
            Robolectric.buildActivity(MainActivity::class.java)
                .create(savedState)
                .start()
                .resume()
                .visible()
        try {
            val recreatedActivity = recreatedController.get()
            recreatedActivity.activityResultRegistry.dispatchResult(
                requestCode,
                Activity.RESULT_OK,
                null,
            )
            waitUntilIdle { captureDirCount() == 0 }
            val ready =
                ViewModelProvider(recreatedActivity)[SessionModel::class.java].uiState.value.ready
            assertTrue(
                ready?.composer?.uiState?.value?.attachments(ComposerTarget()).isNullOrEmpty(),
            )
            assertTrue(uploadedNames.isEmpty())
        } finally {
            recreatedController.pause().stop().destroy()
        }
    }

    @Test
    fun inFlightSignOutDiscardsPendingCaptureWithoutAttaching() {
        setCameraHardware(true)
        val uploadedNames = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploadedNames)
        val auth = app.authentication as TestAuthentication
        val signOutGate = CompletableDeferred<Unit>()
        auth.signOutAction = {
            signOutGate.await()
            error("Sign-out aborted")
        }
        app.contextGate.countDown()
        app.sendGate.countDown()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                openNewChat()
                compose.onNodeWithTag("chat-options-button").performClick()
                compose.onNodeWithTag("chat-options-camera").performClick()

                var requestCode = 0
                scenario.onActivity { activity ->
                    val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                    requestCode = started.requestCode
                    checkNotNull(app.contentResolver.openOutputStream(outputUriOf(started.intent)))
                        .use { it.write(sampleJpeg) }
                }
                assertEquals(1, captureDirCount())

                scenario.onActivity { activity ->
                    val session = ViewModelProvider(activity)[SessionModel::class.java]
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
                    val ready =
                        ViewModelProvider(activity)[SessionModel::class.java].uiState.value.ready
                    assertTrue(
                        ready
                            ?.composer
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
        setCameraHardware(true)
        app.contextGate.countDown()
        app.sendGate.countDown()
        val originalScale = RuntimeEnvironment.getFontScale()
        RuntimeEnvironment.setFontScale(2f)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                openNewChat()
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
}
