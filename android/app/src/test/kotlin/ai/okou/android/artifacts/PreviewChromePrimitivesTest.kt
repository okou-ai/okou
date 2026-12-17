package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentFilePreview
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class PreviewChromePrimitivesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun saveResultAndIntentHelpersMapStatusAndNormalizeMimeTypes() {
        assertEquals(MediaR.string.artifact_saving, ArtifactSaveResult.Saving.toMessageRes())
        assertNull(ArtifactSaveResult.Denied.toMessageRes())
        assertNull(ArtifactSaveResult.Failed.toMessageRes())
        assertNull(ArtifactSaveResult.Saved.toMessageRes())

        assertEquals(
            MediaR.string.artifact_save_denied,
            ArtifactSaveResult.Denied.toSaveFailureMessageRes(),
        )
        assertEquals(
            MediaR.string.artifact_save_failed,
            ArtifactSaveResult.Failed.toSaveFailureMessageRes(),
        )
        assertNull(ArtifactSaveResult.Saved.toSaveFailureMessageRes())
        assertNull(ArtifactSaveResult.Saving.toSaveFailureMessageRes())

        assertEquals(
            MediaR.string.artifact_share_denied,
            ArtifactSaveResult.Denied.toShareFailureMessageRes(),
        )
        assertEquals(
            MediaR.string.artifact_share_failed,
            ArtifactSaveResult.Failed.toShareFailureMessageRes(),
        )
        assertNull(ArtifactSaveResult.Saved.toShareFailureMessageRes())
        assertNull(ArtifactSaveResult.Saving.toShareFailureMessageRes())

        assertEquals(
            MediaR.string.artifact_share_preparing,
            resolveViewerActionFeedback(
                sharing = true,
                saveResult = ArtifactSaveResult.Failed,
                fallbackMessage = MediaR.string.artifact_preview_only,
            ),
        )
        assertEquals(
            MediaR.string.artifact_saving,
            resolveViewerActionFeedback(
                sharing = false,
                saveResult = ArtifactSaveResult.Saving,
                fallbackMessage = MediaR.string.artifact_preview_only,
            ),
        )
        assertEquals(
            MediaR.string.artifact_preview_only,
            resolveViewerActionFeedback(
                sharing = false,
                saveResult = ArtifactSaveResult.Denied,
                fallbackMessage = MediaR.string.artifact_preview_only,
            ),
        )
        assertEquals(
            MediaR.string.artifact_preview_only,
            resolveViewerActionFeedback(
                sharing = false,
                saveResult = ArtifactSaveResult.Saved,
                fallbackMessage = MediaR.string.artifact_preview_only,
            ),
        )

        val textIntent = createDocumentIntent("report.txt", "text/plain; charset=utf-8")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, textIntent.action)
        assertTrue(textIntent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals("text/plain", textIntent.type)
        assertEquals("report.txt", textIntent.getStringExtra(Intent.EXTRA_TITLE))

        val fallbackIntent = createDocumentIntent("blob.bin", "invalid")
        assertEquals("application/octet-stream", fallbackIntent.type)
    }

    @Test
    fun viewerActionFeedbackOverlayShowsPolitePillAndSnackbar() {
        val feedback = mutableStateOf<Int?>(MediaR.string.artifact_saving)
        val snackbar = SnackbarHostState()
        lateinit var scope: CoroutineScope
        compose.setContent {
            scope = rememberCoroutineScope()
            OkouTheme(dark = false) {
                Box(Modifier.size(360.dp, 240.dp)) {
                    ViewerActionFeedbackOverlay(
                        feedback = feedback.value,
                        snackbar = snackbar,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        val savingLabel = compose.activity.getString(MediaR.string.artifact_saving)
        compose
            .onNodeWithText(savingLabel)
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )

        compose.runOnIdle {
            feedback.value = null
            scope.launch { snackbar.showSnackbar("Action failed") }
        }
        compose.onNodeWithText(savingLabel).assertDoesNotExist()
        compose.waitUntilExactlyOneExists(hasText("Action failed"), 5_000)
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
    }

    @Test
    fun viewerStartupPlaceholderHonorsLoadingInteractivityAndBottomReserve() {
        val loading = mutableStateOf(false)
        val interactive = mutableStateOf(true)
        val scale = mutableFloatStateOf(0f)
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive.value,
                LocalPlatformAnimationScale provides scale,
            ) {
                OkouTheme(dark = false) {
                    ViewerStartupPlaceholder(
                        loading = loading.value,
                        ratio = 16f / 9f,
                        loadingLabel = MediaR.string.inline_video_loading,
                        tag = "test_startup_skeleton",
                        modifier = Modifier.size(320.dp, 300.dp).testTag("test_startup_container"),
                        bottomReservedHeight = 72.dp,
                    )
                }
            }
        }

        compose.onNodeWithTag("test_startup_skeleton").assertDoesNotExist()

        compose.runOnIdle { loading.value = true }
        val skeleton = compose.onNodeWithTag("test_startup_skeleton")
        skeleton
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))

        val containerBounds =
            compose.onNodeWithTag("test_startup_container").getUnclippedBoundsInRoot()
        val skeletonBounds = skeleton.getUnclippedBoundsInRoot()
        assertTrue(skeletonBounds.bottom <= containerBounds.bottom - 72.dp + 1.dp)

        compose.runOnIdle { interactive.value = false }
        skeleton
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
    }

    @Test
    fun artifactStartupPlaceholderSuppressesLiveRegionWhenNotInteractive() {
        val interactive = mutableStateOf(true)
        val mode = mutableStateOf(ArtifactPreviewMode.Image)
        val scale = mutableFloatStateOf(0f)
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive.value,
                LocalPlatformAnimationScale provides scale,
            ) {
                OkouTheme(dark = false) {
                    ArtifactStartupPlaceholder(
                        mode = mode.value,
                        loading = true,
                        modifier = Modifier.size(320.dp, 300.dp),
                    )
                }
            }
        }

        val cases =
            listOf(
                ArtifactPreviewMode.Image to "artifact_image_loading_skeleton",
                ArtifactPreviewMode.Video to "artifact_video_loading_skeleton",
                ArtifactPreviewMode.Pdf to "artifact_pdf_loading_skeleton",
                ArtifactPreviewMode.Presentation to "artifact_preview_loading",
            )
        for ((previewMode, tag) in cases) {
            compose.runOnIdle {
                mode.value = previewMode
                interactive.value = true
            }
            compose
                .onNodeWithTag(tag)
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))

            compose.runOnIdle { interactive.value = false }
            compose
                .onNodeWithTag(tag)
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        }
    }

    @Test
    fun viewportPagingFocusRestoresFocusAndAllowsFocusToLeave() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val restorePending = mutableStateOf(false)
        var restored = 0
        try {
            compose.activityRule.scenario.recreate()
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme(dark = false) {
                        Column(Modifier.size(360.dp, 400.dp)) {
                            Button(onClick = {}, modifier = Modifier.testTag("sibling")) {
                                Text("Sibling")
                            }
                            val sized = Modifier.size(360.dp, 240.dp)
                            val focusModifier =
                                sized.viewportPagingFocus(
                                    enabled = true,
                                    contentDescription = "Slides",
                                    pagingActions = emptyList(),
                                    onFocusRestored =
                                        if (restorePending.value) {
                                            {
                                                restorePending.value = false
                                                restored++
                                            }
                                        } else null,
                                )
                            Box(focusModifier)
                        }
                    }
                }
            }

            val slides = compose.onNodeWithContentDescription("Slides")
            val sibling = compose.onNodeWithTag("sibling")
            slides.assertExists().assertIsNotFocused()

            compose.runOnIdle { restorePending.value = true }
            compose.waitForIdle()
            assertEquals(1, restored)
            assertFalse(restorePending.value)
            slides.assertIsFocused()

            sibling.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            sibling.assertIsFocused()
            slides.assertIsNotFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun localPreviewExportGatesBusyActionsAndSeparatesSaveAndShareChannels() {
        val writeGate = CompletableDeferred<ArtifactSaveResult>()
        val shareGate = CompletableDeferred<ArtifactSaveResult>()
        var shareStarts = 0
        lateinit var export: LocalPreviewExport
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    val pickerTarget = remember { mutableStateOf<String?>(null) }
                    export =
                        rememberLocalPreviewExport(
                            activeKey = "item-1",
                            pickerTarget = pickerTarget,
                            writeSave = { _, _ -> writeGate.await() },
                        )
                    Box(Modifier.fillMaxSize()) {
                        ViewerActionFeedbackOverlay(
                            feedback =
                                resolveViewerActionFeedback(
                                    sharing = export.isSharing("item-1"),
                                    saveResult = export.saveResultFor("item-1"),
                                ),
                            snackbar = export.snackbar,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }

        val savingLabel = compose.activity.getString(MediaR.string.artifact_saving)
        val savedLabel = compose.activity.getString(MediaR.string.artifact_saved)
        val sharePreparing = compose.activity.getString(MediaR.string.artifact_share_preparing)
        val shareDenied = compose.activity.getString(MediaR.string.artifact_share_denied)
        val saveDenied = compose.activity.getString(MediaR.string.artifact_save_denied)

        compose.runOnIdle { export.save("item-1", "notes.txt", "text/plain") }
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        assertEquals("text/plain", launch.intent.type)
        assertEquals("notes.txt", launch.intent.getStringExtra(Intent.EXTRA_TITLE))
        compose.runOnIdle {
            assertFalse(export.enabled)
            export.save("item-1", "second.txt", "text/plain")
            export.share("item-1") {
                shareStarts++
                ArtifactSaveResult.Saved
            }
        }
        assertNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(0, shareStarts)

        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(Uri.parse("content://okou.test/notes.txt")),
                ),
            )
        }
        compose.waitUntilExactlyOneExists(hasText(savingLabel), 5_000)
        compose.runOnIdle {
            assertEquals(ArtifactSaveResult.Saving, export.saveResultFor("item-1"))
            assertFalse(export.enabled)
        }

        writeGate.complete(ArtifactSaveResult.Saved)
        compose.waitUntilExactlyOneExists(hasText(savedLabel), 5_000)
        compose.runOnIdle {
            assertEquals(ArtifactSaveResult.Saved, export.saveResultFor("item-1"))
            assertTrue(export.enabled)
            export.share("item-1") {
                shareStarts++
                shareGate.await()
            }
        }
        compose.waitUntilExactlyOneExists(hasText(sharePreparing), 5_000)
        compose.runOnIdle { assertFalse(export.enabled) }

        shareGate.complete(ArtifactSaveResult.Denied)
        compose.waitUntilExactlyOneExists(hasText(shareDenied), 5_000)
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
        compose.onNodeWithText(saveDenied).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(export.enabled)
            assertEquals(1, shareStarts)
        }
    }

    @Test
    fun localPreviewExportClearsPickerTargetAndReportsFailureWhenPickerCannotLaunch() {
        lateinit var pickerTarget: MutableState<String?>
        lateinit var export: LocalPreviewExport
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    pickerTarget = remember { mutableStateOf<String?>(null) }
                    export =
                        rememberLocalPreviewExport(
                            activeKey = "item-2",
                            pickerTarget = pickerTarget,
                            writeSave = { _, _ -> ArtifactSaveResult.Saved },
                        )
                }
            }
        }

        val appShadow = shadowOf(compose.activity.application)
        appShadow.checkActivities(true)
        try {
            compose.runOnIdle { export.save("item-2", "doc.pdf", "application/pdf") }
            compose.waitForIdle()
            compose.runOnIdle {
                assertNull(pickerTarget.value)
                assertTrue(export.enabled)
                assertEquals(ArtifactSaveResult.Failed, export.saveResultFor("item-2"))
            }
        } finally {
            appShadow.checkActivities(false)
        }
    }

    @Test
    fun chatAttachmentFilePreviewGatesSaveWhilePickingAndReportsInvalidDestination() {
        val archive = File(temporary.root, "bundle.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    ChatAttachmentFilePreview(
                        filename = "bundle.bin",
                        contentType = "application/octet-stream",
                        size = archive.length(),
                        file = LocalFileState.Ready(archive),
                        close = {},
                    )
                }
            }
        }

        val saveLabel = compose.activity.getString(R.string.chat_attachment_save)
        val unavailableLabel =
            compose.activity.getString(R.string.chat_attachment_preview_unavailable)
        val saveFailedLabel = compose.activity.getString(MediaR.string.artifact_save_failed)
        val savedLabel = compose.activity.getString(MediaR.string.artifact_saved)

        compose.onNodeWithText(saveLabel).assertIsEnabled().performClick()
        val firstLaunch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, firstLaunch.intent.action)
        compose.onNodeWithText(saveLabel).assertIsNotEnabled()

        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    firstLaunch.requestCode,
                    Activity.RESULT_CANCELED,
                    null,
                ),
            )
        }
        compose.onNodeWithText(saveLabel).assertIsEnabled().performClick()
        val secondLaunch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    secondLaunch.requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(Uri.parse("file:///invalid.bin")),
                ),
            )
        }
        compose.waitUntilExactlyOneExists(hasText(saveFailedLabel), 5_000)
        compose.onNodeWithText(unavailableLabel).assertDoesNotExist()
        compose.onNodeWithText(savedLabel).assertDoesNotExist()
        compose.onNodeWithText(saveLabel).assertIsEnabled()
    }

    @Test
    fun chatAttachmentFilePreviewSavesAfterStateRestorationWhilePickerIsOpen() {
        val archive =
            File(temporary.root, "restored.bin").apply { writeBytes(byteArrayOf(7, 8, 9, 10)) }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    ChatAttachmentFilePreview(
                        filename = "restored.bin",
                        contentType = "application/octet-stream",
                        size = archive.length(),
                        file = LocalFileState.Ready(archive),
                        close = {},
                    )
                }
            }
        }

        val saveLabel = compose.activity.getString(R.string.chat_attachment_save)
        val savedLabel = compose.activity.getString(MediaR.string.artifact_saved)
        compose.onNodeWithText(saveLabel).assertIsEnabled().performClick()
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)

        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(saveLabel).assertIsNotEnabled()

        val destination = Uri.parse("content://save-fixture/restored.bin")
        val output = ByteArrayOutputStream()
        shadowOf(compose.activity.contentResolver).registerOutputStream(destination, output)
        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(destination),
                ),
            )
        }
        compose.waitUntilExactlyOneExists(hasText(savedLabel), 5_000)
        assertTrue(output.toByteArray().contentEquals(byteArrayOf(7, 8, 9, 10)))
        compose.onNodeWithText(saveLabel).assertIsEnabled()
    }

    @Test
    fun localPreviewExportShareFailureRetiresPendingCopyNotice() {
        val shareGate = CompletableDeferred<ArtifactSaveResult>()
        lateinit var export: LocalPreviewExport
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    val pickerTarget = remember { mutableStateOf<String?>(null) }
                    export =
                        rememberLocalPreviewExport(
                            activeKey = "doc",
                            pickerTarget = pickerTarget,
                            feedbackKey = "doc",
                            writeSave = { _, _ -> ArtifactSaveResult.Saved },
                        )
                    Box(Modifier.fillMaxSize()) {
                        ArtifactActionFeedback(
                            export.snackbar,
                            Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }

        val copiedLabel = compose.activity.getString(UiR.string.conversation_code_copied)
        val shareFailedLabel = compose.activity.getString(MediaR.string.artifact_share_failed)

        compose.runOnIdle {
            export.share("doc") { shareGate.await() }
            export.reportFeedback(CopyFeedbackNotice(UiR.string.conversation_code_copied))
            shareGate.complete(ArtifactSaveResult.Failed)
        }
        compose.waitUntilExactlyOneExists(hasText(shareFailedLabel), 5_000)
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()

        compose.runOnIdle { export.snackbar.currentSnackbarData?.dismiss() }
        compose.waitForIdle()
        compose.onNodeWithText(shareFailedLabel).assertDoesNotExist()
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()
    }

    @Test
    fun artifactReadingPreviewFrameOverlaysInProgressFeedbackWithoutShiftingContent() {
        val saveResult = mutableStateOf<ArtifactSaveResult?>(null)
        val sharing = mutableStateOf(false)
        val snackbar = SnackbarHostState()
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    ArtifactReadingPreviewFrame(
                        header =
                            ArtifactReadingPreviewHeader(
                                icon = UiR.drawable.okou_ic_description,
                                title = "Release Notes",
                                metadata = "Document",
                            ),
                        wide = false,
                        saveResult = saveResult.value,
                        sharing = sharing.value,
                        shareSnackbar = snackbar,
                        modifier = Modifier.size(360.dp, 480.dp),
                    ) {
                        Text("Body paragraph", Modifier.testTag("reading_frame_body"))
                    }
                }
            }
        }

        val savingLabel = compose.activity.getString(MediaR.string.artifact_saving)
        val sharePreparing = compose.activity.getString(MediaR.string.artifact_share_preparing)
        val saveFailed = compose.activity.getString(MediaR.string.artifact_save_failed)
        val baseline = compose.onNodeWithTag("reading_frame_body").getUnclippedBoundsInRoot()

        compose.runOnIdle { saveResult.value = ArtifactSaveResult.Saving }
        compose
            .onNodeWithText(savingLabel)
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
        assertEquals(
            baseline,
            compose.onNodeWithTag("reading_frame_body").getUnclippedBoundsInRoot(),
        )

        compose.runOnIdle {
            saveResult.value = ArtifactSaveResult.Failed
            sharing.value = true
        }
        compose.onNodeWithText(sharePreparing).assertIsDisplayed()
        assertEquals(
            baseline,
            compose.onNodeWithTag("reading_frame_body").getUnclippedBoundsInRoot(),
        )

        compose.runOnIdle { sharing.value = false }
        compose.onNodeWithText(savingLabel).assertDoesNotExist()
        compose.onNodeWithText(sharePreparing).assertDoesNotExist()
        compose.onNodeWithText(saveFailed).assertDoesNotExist()
        assertEquals(
            baseline,
            compose.onNodeWithTag("reading_frame_body").getUnclippedBoundsInRoot(),
        )
    }

    @Test
    fun localPreviewExportSaveFailureRoutesThroughSnackbarAndRetiresCopyNotice() {
        val writeGate = CompletableDeferred<ArtifactSaveResult>()
        lateinit var export: LocalPreviewExport
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    val pickerTarget = remember { mutableStateOf<String?>(null) }
                    export =
                        rememberLocalPreviewExport(
                            activeKey = "doc",
                            pickerTarget = pickerTarget,
                            feedbackKey = "doc",
                            writeSave = { _, _ -> writeGate.await() },
                        )
                    Box(Modifier.fillMaxSize()) {
                        ViewerActionFeedbackOverlay(
                            feedback =
                                resolveViewerActionFeedback(
                                    sharing = export.isSharing("doc"),
                                    saveResult = export.saveResultFor("doc"),
                                ),
                            snackbar = export.snackbar,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }

        val savingLabel = compose.activity.getString(MediaR.string.artifact_saving)
        val copiedLabel = compose.activity.getString(UiR.string.conversation_code_copied)
        val saveDeniedLabel = compose.activity.getString(MediaR.string.artifact_save_denied)
        val saveFailedLabel = compose.activity.getString(MediaR.string.artifact_save_failed)

        compose.runOnIdle { export.save("doc", "notes.txt", "text/plain") }
        val firstLaunch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    firstLaunch.requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(Uri.parse("content://okou.test/notes.txt")),
                ),
            )
        }
        compose.waitUntilExactlyOneExists(hasText(savingLabel), 5_000)

        compose.runOnIdle {
            export.reportFeedback(CopyFeedbackNotice(UiR.string.conversation_code_copied))
            writeGate.complete(ArtifactSaveResult.Denied)
        }
        compose.waitUntilExactlyOneExists(hasText(saveDeniedLabel), 5_000)
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()

        compose.runOnIdle { export.snackbar.currentSnackbarData?.dismiss() }
        compose.waitForIdle()
        compose.onNodeWithText(saveDeniedLabel).assertDoesNotExist()
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()
        compose.runOnIdle { assertNull(export.saveResultFor("doc")) }

        // Invalid destination also routes Failed through Snackbar and clears on dismiss.
        compose.runOnIdle { export.save("doc", "notes.txt", "text/plain") }
        val secondLaunch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    secondLaunch.requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(Uri.parse("file:///invalid.txt")),
                ),
            )
        }
        compose.waitUntilExactlyOneExists(hasText(saveFailedLabel), 5_000)
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
        compose.runOnIdle { export.snackbar.currentSnackbarData?.dismiss() }
        compose.waitForIdle()
        compose.onNodeWithText(saveFailedLabel).assertDoesNotExist()
        compose.runOnIdle { assertNull(export.saveResultFor("doc")) }
    }
}
