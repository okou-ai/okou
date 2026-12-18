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
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.*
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

    private val hasLiveRegion = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
    private val noLiveRegion = SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion)
    private val politeLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    @Test
    fun saveResultAndIntentHelpersMapStatusAndNormalizeMimeTypes() {
        data class ResultRow(
            val result: ArtifactSaveResult,
            val message: Int?,
            val saveFailure: Int?,
            val shareFailure: Int?,
            val feedback: Int,
        )
        listOf(
                ResultRow(
                    ArtifactSaveResult.Saving,
                    MediaR.string.artifact_saving,
                    null,
                    null,
                    MediaR.string.artifact_saving,
                ),
                ResultRow(
                    ArtifactSaveResult.Denied,
                    null,
                    MediaR.string.artifact_save_denied,
                    MediaR.string.artifact_share_denied,
                    MediaR.string.artifact_preview_only,
                ),
                ResultRow(
                    ArtifactSaveResult.Failed,
                    null,
                    MediaR.string.artifact_save_failed,
                    MediaR.string.artifact_share_failed,
                    MediaR.string.artifact_preview_only,
                ),
                ResultRow(
                    ArtifactSaveResult.Saved,
                    null,
                    null,
                    null,
                    MediaR.string.artifact_preview_only,
                ),
            )
            .forEach { (result, msg, saveFail, shareFail, feedback) ->
                val case = result.name
                assertEquals("$case message", msg, result.toMessageRes())
                assertEquals("$case saveFailure", saveFail, result.toSaveFailureMessageRes())
                assertEquals("$case shareFailure", shareFail, result.toShareFailureMessageRes())
                assertEquals(
                    "$case feedback",
                    feedback,
                    resolveViewerActionFeedback(false, result, MediaR.string.artifact_preview_only),
                )
            }
        assertEquals(
            MediaR.string.artifact_share_preparing,
            resolveViewerActionFeedback(
                sharing = true,
                saveResult = ArtifactSaveResult.Failed,
                fallbackMessage = MediaR.string.artifact_preview_only,
            ),
        )

        val textIntent = createDocumentIntent("report.txt", "text/plain; charset=utf-8")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, textIntent.action)
        assertTrue(textIntent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals("text/plain", textIntent.type)
        assertEquals("report.txt", textIntent.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals(
            "application/octet-stream",
            createDocumentIntent("blob.bin", "invalid").type,
        )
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

        val savingLabel = str(MediaR.string.artifact_saving)
        compose.onNodeWithText(savingLabel).assertIsDisplayed().assert(politeLiveRegion)
        compose.runOnIdle {
            feedback.value = null
            scope.launch { snackbar.showSnackbar("Action failed") }
        }
        compose.onNodeWithText(savingLabel).assertDoesNotExist()
        waitForText("Action failed")
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
    }

    @Test
    fun viewerStartupPlaceholderHonorsLoadingInteractivityAndBottomReserve() {
        val loading = mutableStateOf(false)
        val interactive = mutableStateOf(true)
        val scale = mutableFloatStateOf(0f)
        compose.setContent {
            InteractiveTheme(interactive.value, scale) {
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

        val skeleton = compose.onNodeWithTag("test_startup_skeleton")
        skeleton.assertDoesNotExist()
        compose.runOnIdle { loading.value = true }
        skeleton.assertIsDisplayed().assert(hasLiveRegion)
        val containerBounds =
            compose.onNodeWithTag("test_startup_container").getUnclippedBoundsInRoot()
        assertTrue(
            skeleton.getUnclippedBoundsInRoot().bottom <= containerBounds.bottom - 72.dp + 1.dp,
        )
        compose.runOnIdle { interactive.value = false }
        skeleton.assertIsDisplayed().assert(noLiveRegion)
    }

    @Test
    fun artifactStartupPlaceholderSuppressesLiveRegionWhenNotInteractive() {
        val interactive = mutableStateOf(true)
        val mode = mutableStateOf(ArtifactPreviewMode.Image)
        val scale = mutableFloatStateOf(0f)
        compose.setContent {
            InteractiveTheme(interactive.value, scale) {
                ArtifactStartupPlaceholder(mode.value, true, Modifier.size(320.dp, 300.dp))
            }
        }

        listOf(
                ArtifactPreviewMode.Image to "artifact_image_loading_skeleton",
                ArtifactPreviewMode.Video to "artifact_video_loading_skeleton",
                ArtifactPreviewMode.Pdf to "artifact_pdf_loading_skeleton",
                ArtifactPreviewMode.Presentation to "artifact_preview_loading",
            )
            .forEach { (previewMode, tag) ->
                compose.runOnIdle {
                    mode.value = previewMode
                    interactive.value = true
                }
                compose.onNodeWithTag(tag).assertIsDisplayed().assert(hasLiveRegion)
                compose.runOnIdle { interactive.value = false }
                compose.onNodeWithTag(tag).assertIsDisplayed().assert(noLiveRegion)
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
                InteractiveTheme {
                    Column(Modifier.size(360.dp, 400.dp)) {
                        Button(onClick = {}, modifier = Modifier.testTag("sibling")) {
                            Text("Sibling")
                        }
                        Box(
                            Modifier.size(360.dp, 240.dp)
                                .viewportPagingFocus(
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
                                ),
                        )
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
        val export =
            setExportContent("item-1", showFullOverlay = true) { _, _ -> writeGate.await() }

        compose.runOnIdle { export().save("item-1", "notes.txt", "text/plain") }
        val launch = nextActivityForResult()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        assertEquals("text/plain", launch.intent.type)
        assertEquals("notes.txt", launch.intent.getStringExtra(Intent.EXTRA_TITLE))
        compose.runOnIdle {
            assertFalse(export().enabled)
            export().save("item-1", "second.txt", "text/plain")
            export().share("item-1") {
                shareStarts++
                ArtifactSaveResult.Saved
            }
        }
        assertNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(0, shareStarts)

        dispatchPickerResult(launch.requestCode, uri = Uri.parse("content://okou.test/notes.txt"))
        waitForText(str(MediaR.string.artifact_saving))
        compose.runOnIdle {
            assertEquals(ArtifactSaveResult.Saving, export().saveResultFor("item-1"))
            assertFalse(export().enabled)
        }

        writeGate.complete(ArtifactSaveResult.Saved)
        waitForText(str(MediaR.string.artifact_saved))
        compose.runOnIdle {
            assertEquals(ArtifactSaveResult.Saved, export().saveResultFor("item-1"))
            assertTrue(export().enabled)
            export().share("item-1") {
                shareStarts++
                shareGate.await()
            }
        }
        waitForText(str(MediaR.string.artifact_share_preparing))
        compose.runOnIdle { assertFalse(export().enabled) }

        shareGate.complete(ArtifactSaveResult.Denied)
        waitForText(str(MediaR.string.artifact_share_denied))
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
        compose.onNodeWithText(str(MediaR.string.artifact_save_denied)).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(export().enabled)
            assertEquals(1, shareStarts)
        }
    }

    @Test
    fun localPreviewExportClearsPickerTargetAndReportsFailureWhenPickerCannotLaunch() {
        lateinit var pickerTarget: MutableState<String?>
        val export = setExportContent("item-2", onPicker = { pickerTarget = it })

        val appShadow = shadowOf(compose.activity.application)
        appShadow.checkActivities(true)
        try {
            compose.runOnIdle { export().save("item-2", "doc.pdf", "application/pdf") }
            compose.waitForIdle()
            compose.runOnIdle {
                assertNull(pickerTarget.value)
                assertTrue(export().enabled)
                assertEquals(ArtifactSaveResult.Failed, export().saveResultFor("item-2"))
            }
        } finally {
            appShadow.checkActivities(false)
        }
    }

    @Test
    fun chatAttachmentFilePreviewGatesSaveWhilePickingAndReportsInvalidDestination() {
        val archive = File(temporary.root, "bundle.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        compose.setContent { InteractiveTheme { AttachmentFilePreviewHost(archive) } }

        val saveButton = compose.onNodeWithText(str(R.string.chat_attachment_save))
        saveButton.assertIsEnabled().performClick()
        val firstLaunch = nextActivityForResult()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, firstLaunch.intent.action)
        saveButton.assertIsNotEnabled()

        dispatchPickerResult(firstLaunch.requestCode, Activity.RESULT_CANCELED)
        saveButton.assertIsEnabled().performClick()
        dispatchNextPickerResult(uri = Uri.parse("file:///invalid.bin"))
        waitForText(str(MediaR.string.artifact_save_failed))
        compose
            .onNodeWithText(str(R.string.chat_attachment_preview_unavailable))
            .assertDoesNotExist()
        compose.onNodeWithText(str(MediaR.string.artifact_saved)).assertDoesNotExist()
        saveButton.assertIsEnabled()
    }

    @Test
    fun chatAttachmentFilePreviewSavesAfterStateRestorationWhilePickerIsOpen() {
        val archive =
            File(temporary.root, "restored.bin").apply { writeBytes(byteArrayOf(7, 8, 9, 10)) }
        val restoration = StateRestorationTester(compose)
        restoration.setContent { InteractiveTheme { AttachmentFilePreviewHost(archive) } }

        val saveButton = compose.onNodeWithText(str(R.string.chat_attachment_save))
        saveButton.assertIsEnabled().performClick()
        val launch = nextActivityForResult()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)

        restoration.emulateSavedInstanceStateRestore()
        saveButton.assertIsNotEnabled()

        val destination = Uri.parse("content://save-fixture/restored.bin")
        val output = ByteArrayOutputStream()
        shadowOf(compose.activity.contentResolver).registerOutputStream(destination, output)
        dispatchPickerResult(launch.requestCode, uri = destination)
        waitForText(str(MediaR.string.artifact_saved))
        assertTrue(output.toByteArray().contentEquals(byteArrayOf(7, 8, 9, 10)))
        saveButton.assertIsEnabled()
    }

    @Test
    fun localPreviewExportShareFailureRetiresPendingCopyNotice() {
        val shareGate = CompletableDeferred<ArtifactSaveResult>()
        val export = setExportContent("doc", feedbackKey = "doc", showSnackbarOnly = true)
        val copiedLabel = str(UiR.string.conversation_code_copied)
        val shareFailedLabel = str(MediaR.string.artifact_share_failed)

        compose.runOnIdle {
            export().share("doc") { shareGate.await() }
            export().reportFeedback(CopyFeedbackNotice(UiR.string.conversation_code_copied))
            shareGate.complete(ArtifactSaveResult.Failed)
        }
        waitForText(shareFailedLabel)
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()

        compose.runOnIdle { export().snackbar.currentSnackbarData?.dismiss() }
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
            InteractiveTheme {
                ArtifactReadingPreviewFrame(
                    header =
                        ArtifactReadingPreviewHeader(
                            UiR.drawable.okou_ic_description,
                            "Release Notes",
                            "Document",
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

        val savingLabel = str(MediaR.string.artifact_saving)
        val sharePreparing = str(MediaR.string.artifact_share_preparing)
        val body = compose.onNodeWithTag("reading_frame_body")
        val baseline = body.getUnclippedBoundsInRoot()

        compose.runOnIdle { saveResult.value = ArtifactSaveResult.Saving }
        compose.onNodeWithText(savingLabel).assertIsDisplayed().assert(politeLiveRegion)
        assertEquals(baseline, body.getUnclippedBoundsInRoot())

        compose.runOnIdle {
            saveResult.value = ArtifactSaveResult.Failed
            sharing.value = true
        }
        compose.onNodeWithText(sharePreparing).assertIsDisplayed()
        assertEquals(baseline, body.getUnclippedBoundsInRoot())

        compose.runOnIdle { sharing.value = false }
        compose.onNodeWithText(savingLabel).assertDoesNotExist()
        compose.onNodeWithText(sharePreparing).assertDoesNotExist()
        compose.onNodeWithText(str(MediaR.string.artifact_save_failed)).assertDoesNotExist()
        assertEquals(baseline, body.getUnclippedBoundsInRoot())
    }

    @Test
    fun localPreviewExportSaveFailureRoutesThroughSnackbarAndRetiresCopyNotice() {
        val writeGate = CompletableDeferred<ArtifactSaveResult>()
        val export =
            setExportContent("doc", feedbackKey = "doc", showFullOverlay = true) { _, _ ->
                writeGate.await()
            }
        val copiedLabel = str(UiR.string.conversation_code_copied)
        val saveDeniedLabel = str(MediaR.string.artifact_save_denied)
        val saveFailedLabel = str(MediaR.string.artifact_save_failed)

        fun dismissAndVerifyCleared(errorLabel: String) {
            compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
            compose.runOnIdle { export().snackbar.currentSnackbarData?.dismiss() }
            compose.waitForIdle()
            compose.onNodeWithText(errorLabel).assertDoesNotExist()
            compose.runOnIdle { assertNull(export().saveResultFor("doc")) }
        }

        compose.runOnIdle { export().save("doc", "notes.txt", "text/plain") }
        dispatchNextPickerResult(uri = Uri.parse("content://okou.test/notes.txt"))
        waitForText(str(MediaR.string.artifact_saving))
        compose.runOnIdle {
            export().reportFeedback(CopyFeedbackNotice(UiR.string.conversation_code_copied))
            writeGate.complete(ArtifactSaveResult.Denied)
        }
        waitForText(saveDeniedLabel)
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()
        dismissAndVerifyCleared(saveDeniedLabel)
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()

        // Invalid destination also routes Failed through Snackbar and clears on dismiss.
        compose.runOnIdle { export().save("doc", "notes.txt", "text/plain") }
        dispatchNextPickerResult(uri = Uri.parse("file:///invalid.txt"))
        waitForText(saveFailedLabel)
        dismissAndVerifyCleared(saveFailedLabel)
    }

    @Test
    fun localPreviewExportCancelsInFlightOpenWithOnActiveKeyChange() {
        val activeKey = mutableStateOf("first")
        val openGate = CompletableDeferred<ArtifactOpenResult>()
        var started = false
        var cancelled = false
        lateinit var export: LocalPreviewExport
        compose.setContent {
            InteractiveTheme {
                val pickerTarget = remember { mutableStateOf<String?>(null) }
                export =
                    rememberLocalPreviewExport(
                        activeKey = activeKey.value,
                        pickerTarget = pickerTarget,
                        feedbackKey = activeKey.value,
                        writeSave = { _, _ -> ArtifactSaveResult.Saved },
                        shouldReportShareFailure = { key -> key == activeKey.value },
                    )
                Box(Modifier.fillMaxSize()) {
                    ViewerActionFeedbackOverlay(
                        feedback =
                            resolveViewerActionFeedback(
                                sharing = export.isSharing(activeKey.value),
                                saveResult = export.saveResultFor(activeKey.value),
                                opening = export.isOpening(activeKey.value),
                            ),
                        snackbar = export.snackbar,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        val preparingLabel = str(MediaR.string.artifact_open_preparing)
        compose.runOnIdle {
            export.openWith("first", "report.pdf", "application/pdf") { _ ->
                started = true
                try {
                    openGate.await()
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
        }
        waitForText(preparingLabel)
        compose.waitUntil(5_000) { started }
        compose.runOnIdle {
            assertTrue(export.isOpening("first"))
            assertFalse(export.enabled)
        }

        // Switching activeKey cancels the in-flight open job and re-enables export on the new page.
        compose.runOnIdle { activeKey.value = "second" }
        compose.waitForIdle()
        assertTrue(cancelled)
        compose.onNodeWithText(preparingLabel).assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(export.isOpening("first"))
            assertFalse(export.isOpening("second"))
            assertTrue(export.enabled)
            // Stale-key openWith callbacks are ignored once activeKey has moved on.
            var staleStarted = false
            export.openWith("first", "report.pdf", "application/pdf") { _ ->
                staleStarted = true
                ArtifactOpenResult.Opened
            }
            assertFalse(staleStarted)
            assertFalse(export.isOpening("first"))
            assertTrue(export.enabled)
        }
        compose.onNodeWithTag("artifact_action_feedback").assertDoesNotExist()
    }

    @Test
    fun localPreviewExportCancelsInFlightOpenWithWhenDestinationBecomesNonInteractive() {
        val interactive = mutableStateOf(true)
        val openGate = CompletableDeferred<ArtifactOpenResult>()
        var started = false
        var cancelled = false
        lateinit var export: LocalPreviewExport
        compose.setContent {
            InteractiveTheme(interactive = interactive.value) {
                val pickerTarget = remember { mutableStateOf<String?>(null) }
                export =
                    rememberLocalPreviewExport(
                        activeKey = "archive",
                        pickerTarget = pickerTarget,
                        feedbackKey = "archive",
                        writeSave = { _, _ -> ArtifactSaveResult.Saved },
                    )
                Box(Modifier.fillMaxSize()) {
                    ViewerActionFeedbackOverlay(
                        feedback =
                            resolveViewerActionFeedback(
                                sharing = export.isSharing("archive"),
                                saveResult = export.saveResultFor("archive"),
                                opening = export.isOpening("archive"),
                            ),
                        snackbar = export.snackbar,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        val preparingLabel = str(MediaR.string.artifact_open_preparing)
        compose.runOnIdle {
            export.openWith("archive", "archive.zip", "application/zip") { _ ->
                started = true
                try {
                    openGate.await()
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
        }
        waitForText(preparingLabel)
        compose.waitUntil(5_000) { started }
        compose.runOnIdle {
            assertTrue(export.isOpening("archive"))
            assertFalse(export.enabled)
        }

        // Pushing an overlay or starting a back transition cancels openWith without switching key.
        compose.runOnIdle { interactive.value = false }
        compose.waitForIdle()
        assertTrue(cancelled)
        compose.onNodeWithText(preparingLabel).assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(export.isOpening("archive"))
            assertTrue(export.enabled)
            // Non-interactive destination refuses new openWith starts.
            export.openWith("archive", "archive.zip", "application/zip") { _ ->
                ArtifactOpenResult.Opened
            }
            assertFalse(export.isOpening("archive"))
            assertTrue(export.enabled)
        }
    }

    @Test
    fun localPreviewExportCancelHandoffCancelsSynchronouslyBeforeRecomposition() {
        val openGate = CompletableDeferred<ArtifactOpenResult>()
        val shareGate = CompletableDeferred<ArtifactSaveResult>()
        var openStarted = false
        var openCancelled = false
        var shareStarted = false
        var shareCancelled = false
        lateinit var export: LocalPreviewExport
        compose.setContent {
            InteractiveTheme(interactive = true) {
                val pickerTarget = remember { mutableStateOf<String?>(null) }
                export =
                    rememberLocalPreviewExport(
                        activeKey = "doc",
                        pickerTarget = pickerTarget,
                        feedbackKey = "doc",
                        writeSave = { _, _ -> ArtifactSaveResult.Saved },
                    )
                Box(Modifier.fillMaxSize()) {
                    ViewerActionFeedbackOverlay(
                        feedback =
                            resolveViewerActionFeedback(
                                sharing = export.isSharing("doc"),
                                saveResult = export.saveResultFor("doc"),
                                opening = export.isOpening("doc"),
                            ),
                        snackbar = export.snackbar,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        val preparingOpenLabel = str(MediaR.string.artifact_open_preparing)
        compose.runOnIdle {
            export.openWith("doc", "doc.pdf", "application/pdf") { _ ->
                openStarted = true
                try {
                    openGate.await()
                } catch (e: CancellationException) {
                    openCancelled = true
                    throw e
                }
            }
        }
        waitForText(preparingOpenLabel)
        compose.waitUntil(5_000) { openStarted }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread {
                export.cancelHandoff()
                openGate.complete(ArtifactOpenResult.Denied)
                compose.mainClock.scheduler.runCurrent()
            }
            assertTrue(openCancelled)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        compose.onNodeWithText(preparingOpenLabel).assertDoesNotExist()
        compose.onNodeWithTag("artifact_action_feedback").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(export.isOpening("doc"))
            assertTrue(export.enabled)
        }

        // Unified handoff cancellation also cancels in-flight share synchronously.
        val preparingShareLabel = str(MediaR.string.artifact_share_preparing)
        compose.runOnIdle {
            export.share("doc") {
                shareStarted = true
                try {
                    shareGate.await()
                } catch (e: CancellationException) {
                    shareCancelled = true
                    throw e
                }
            }
        }
        waitForText(preparingShareLabel)
        compose.waitUntil(5_000) { shareStarted }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread {
                export.cancelHandoff()
                shareGate.complete(ArtifactSaveResult.Denied)
                compose.mainClock.scheduler.runCurrent()
            }
            assertTrue(shareCancelled)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        compose.onNodeWithText(preparingShareLabel).assertDoesNotExist()
        compose.onNodeWithTag("artifact_action_feedback").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(export.isSharing("doc"))
            assertTrue(export.enabled)
        }
    }

    @Test
    fun localPreviewExportPromptsForPackageOpenAndDismissesOnCancelSwitchOrCancelHandoff() {
        val activeKey = mutableStateOf("apk-1")
        var openedConfirmed: Boolean? = null
        lateinit var export: LocalPreviewExport
        compose.setContent {
            InteractiveTheme {
                val pickerTarget = remember { mutableStateOf<String?>(null) }
                export =
                    rememberLocalPreviewExport(
                        activeKey = activeKey.value,
                        pickerTarget = pickerTarget,
                        feedbackKey = activeKey.value,
                        writeSave = { _, _ -> ArtifactSaveResult.Saved },
                    )
            }
        }

        val title = str(MediaR.string.artifact_open_package_title)
        val confirm = str(MediaR.string.artifact_open_package_confirm)
        val cancel = str(UiR.string.settings_cancel)

        // Requesting APK open shows confirmation without running performOpen; Cancel aborts.
        compose.runOnIdle {
            export.openWith("apk-1", "release.apk", "application/octet-stream") { confirmed ->
                openedConfirmed = confirmed
                ArtifactOpenResult.Opened
            }
        }
        waitForText(title)
        compose.onNodeWithText("release.apk", substring = true).assertIsDisplayed()
        compose.runOnIdle {
            assertFalse(export.isOpening("apk-1"))
            assertFalse(export.enabled)
            assertNull(openedConfirmed)
        }
        compose.onNodeWithText(cancel).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(export.enabled)
            assertNull(openedConfirmed)
        }

        // Switching activeKey dismisses an open confirmation dialog.
        compose.runOnIdle {
            export.openWith("apk-1", "release.apk", "application/octet-stream") { confirmed ->
                openedConfirmed = confirmed
                ArtifactOpenResult.Opened
            }
        }
        waitForText(title)
        compose.runOnIdle { activeKey.value = "apk-2" }
        compose.waitForIdle()
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(export.enabled)
            assertNull(openedConfirmed)
        }

        // cancelHandoff dismisses an open confirmation dialog.
        compose.runOnIdle {
            export.openWith("apk-2", "bundle.xapk", "application/octet-stream") { confirmed ->
                openedConfirmed = confirmed
                ArtifactOpenResult.Opened
            }
        }
        waitForText(title)
        compose.runOnIdle { export.cancelHandoff() }
        compose.waitForIdle()
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.runOnIdle { assertNull(openedConfirmed) }

        // Confirming passes allowPackageInstall = true to performOpen.
        compose.runOnIdle {
            export.openWith("apk-2", "bundle.xapk", "application/octet-stream") { confirmed ->
                openedConfirmed = confirmed
                ArtifactOpenResult.Opened
            }
        }
        waitForText(title)
        compose.onNodeWithText(confirm).performClick()
        compose.waitUntil(5_000) { openedConfirmed == true }
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    @Composable
    private fun InteractiveTheme(
        interactive: Boolean = true,
        animationScale: FloatState? = null,
        content: @Composable () -> Unit,
    ) {
        OkouTheme(dark = false) {
            if (animationScale != null) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides interactive,
                    LocalPlatformAnimationScale provides animationScale,
                    content = content,
                )
            } else {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides interactive,
                    content = content,
                )
            }
        }
    }

    @Composable
    private fun AttachmentFilePreviewHost(archive: File) {
        ChatAttachmentFilePreview(
            filename = archive.name,
            contentType = "application/octet-stream",
            size = archive.length(),
            file = LocalFileState.Ready(archive),
            close = {},
        )
    }

    private fun setExportContent(
        activeKey: String,
        feedbackKey: Any = Unit,
        showFullOverlay: Boolean = false,
        showSnackbarOnly: Boolean = false,
        onPicker: (MutableState<String?>) -> Unit = {},
        writeSave: suspend (String, Uri) -> ArtifactSaveResult = { _, _ ->
            ArtifactSaveResult.Saved
        },
    ): () -> LocalPreviewExport {
        lateinit var export: LocalPreviewExport
        compose.setContent {
            InteractiveTheme {
                val pickerTarget = remember { mutableStateOf<String?>(null) }.also(onPicker)
                export =
                    rememberLocalPreviewExport(
                        activeKey = activeKey,
                        pickerTarget = pickerTarget,
                        feedbackKey = feedbackKey,
                        writeSave = writeSave,
                    )
                if (showFullOverlay || showSnackbarOnly) {
                    Box(Modifier.fillMaxSize()) {
                        val bottom = Modifier.align(Alignment.BottomCenter)
                        if (showFullOverlay) {
                            ViewerActionFeedbackOverlay(
                                feedback =
                                    resolveViewerActionFeedback(
                                        sharing = export.isSharing(activeKey),
                                        saveResult = export.saveResultFor(activeKey),
                                        opening = export.isOpening(activeKey),
                                    ),
                                snackbar = export.snackbar,
                                modifier = bottom,
                            )
                        } else {
                            ArtifactActionFeedback(export.snackbar, bottom)
                        }
                    }
                }
            }
        }
        return { export }
    }

    private fun str(id: Int) = compose.activity.getString(id)

    private fun waitForText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun nextActivityForResult() =
        checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)

    private fun dispatchNextPickerResult(uri: Uri) =
        dispatchPickerResult(nextActivityForResult().requestCode, uri = uri)

    private fun dispatchPickerResult(
        requestCode: Int,
        resultCode: Int = Activity.RESULT_OK,
        uri: Uri? = null,
    ) {
        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    requestCode,
                    resultCode,
                    uri?.let { Intent().setData(it) },
                ),
            )
        }
    }
}
