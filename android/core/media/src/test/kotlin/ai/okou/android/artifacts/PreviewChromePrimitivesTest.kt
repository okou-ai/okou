package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactSaveResult as SaveResult
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = MediaTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class PreviewChromePrimitivesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val hasLiveRegion = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
    private val noLiveRegion = SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion)
    private val politeLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    @Test
    fun viewerFeedbackFallbackAndDocumentIntentInvalidMimeNormalizeSafely() {
        val fallback = MediaR.string.artifact_preview_only
        assertNull(SaveResult.Saved.toShareFailureMessageRes())
        assertNull(SaveResult.Saving.toShareFailureMessageRes())
        for (result in listOf(SaveResult.Saved, SaveResult.Denied, SaveResult.Failed)) assertEquals(
            fallback,
            resolveViewerActionFeedback(false, result, fallback),
        )
        val expected = MediaR.string.artifact_share_preparing
        assertEquals(expected, resolveViewerActionFeedback(true, SaveResult.Failed, fallback))
        val textIntent = createDocumentIntent("report.txt", "text/plain; charset=utf-8")
        assertTrue(textIntent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals("text/plain", textIntent.type)
        assertEquals("application/octet-stream", createDocumentIntent("blob.bin", "invalid").type)
    }

    @Test
    fun viewerStartupPlaceholderHonorsLoadingInteractivityAndBottomReserve() {
        val loading = mutableStateOf(false)
        val interactive = mutableStateOf(true)
        val mode = mutableStateOf<ArtifactPreviewMode?>(null)
        val scale = mutableFloatStateOf(0f)
        compose.setContent {
            InteractiveTheme(interactive.value, scale) {
                val previewMode = mode.value
                if (previewMode == null)
                    ViewerStartupPlaceholder(
                        loading = loading.value,
                        ratio = 16f / 9f,
                        loadingLabel = MediaR.string.inline_video_loading,
                        tag = "test_startup_skeleton",
                        modifier = Modifier.size(320.dp, 300.dp).testTag("test_startup_container"),
                        bottomReservedHeight = 72.dp,
                    )
                else ArtifactStartupPlaceholder(previewMode, true, Modifier.size(320.dp, 300.dp))
            }
        }

        val skeleton = tag("test_startup_skeleton")
        skeleton.assertDoesNotExist()
        compose.runOnIdle { loading.value = true }
        skeleton.assertIsDisplayed().assert(hasLiveRegion)
        val containerBounds = tag("test_startup_container").getUnclippedBoundsInRoot()
        assertTrue(
            skeleton.getUnclippedBoundsInRoot().bottom <= containerBounds.bottom - 72.dp + 1.dp,
        )
        compose.runOnIdle { interactive.value = false }
        skeleton.assertIsDisplayed().assert(noLiveRegion)

        listOf(
                ArtifactPreviewMode.Image to "artifact_image_loading_skeleton",
                ArtifactPreviewMode.Video to "artifact_video_loading_skeleton",
                ArtifactPreviewMode.Pdf to "artifact_pdf_loading_skeleton",
                ArtifactPreviewMode.HostedWeb to "artifact_preview_loading",
            )
            .forEach { (previewMode, tagName) ->
                compose.runOnIdle {
                    mode.value = previewMode
                    interactive.value = true
                }
                tag(tagName).assertIsDisplayed().assert(hasLiveRegion)
                compose.runOnIdle { interactive.value = false }
                tag(tagName).assertIsDisplayed().assert(noLiveRegion)
            }
    }

    @Test
    fun viewportPagingFocusRestoresFocusAndAllowsFocusToLeave() = withKeyboardInput {
        val restorePending = mutableStateOf(false)
        var restored = 0
        compose.setContent {
            InteractiveTheme {
                Column(Modifier.size(360.dp, 400.dp)) {
                    Button(onClick = {}, modifier = Modifier.testTag("sibling")) { Text("Sibling") }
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
        val sibling = tag("sibling")
        slides.assertExists().assertIsNotFocused()
        compose.runOnIdle { restorePending.value = true }
        compose.waitForIdle()
        assertEquals(1, restored)
        assertFalse(restorePending.value)
        slides.assertIsFocused()
        sibling.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        sibling.assertIsFocused()
        slides.assertIsNotFocused()
    }

    @Test
    fun viewportUsesTheModeAtPagerSettlementAndConsumesTouchReturns() = withKeyboardInput {
        var mode by mutableStateOf(InputMode.Touch)
        var settled by mutableStateOf(false)
        var pending by mutableStateOf(false)
        compose.setContent {
            InteractiveTheme {
                FocusReturnTestContent(mode) {
                    CompositionLocalProvider(LocalPagerSettled provides settled) {
                        Box(
                            Modifier.size(160.dp)
                                .viewportPagingFocus(
                                    enabled = true,
                                    contentDescription = "Slides",
                                    pagingActions = emptyList(),
                                    focusOnEntry = { true },
                                    onFocusRestored = if (pending) ({ pending = false }) else null,
                                    focusOnCondition = true,
                                ),
                        )
                    }
                }
            }
        }
        val slides = compose.onNodeWithContentDescription("Slides")
        val anchor = compose.onNodeWithText("Anchor")
        for ((opening, returning) in focusReturnModes) {
            anchor.performSemanticsAction(SemanticsActions.RequestFocus)
            compose.runOnIdle {
                mode = opening
                settled = false
                pending = true
            }
            slides.assertIsNotFocused()
            compose.runOnIdle {
                assertTrue(pending)
                mode = returning
                settled = true
            }
            compose.runOnIdle { assertFalse(pending) }
            if (returning == InputMode.Keyboard) slides.assertIsFocused()
            else {
                slides.assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                slides.assertIsNotFocused()
                anchor.assertIsFocused()
            }
        }
    }

    @Test
    fun localPreviewExportGatesBusyActionsAndSeparatesSaveAndShareChannels() {
        val writeGate = CompletableDeferred<SaveResult>()
        val shareGate = CompletableDeferred<SaveResult>()
        var shareStarts = 0
        val export =
            setExportContent({ "item-1" }, showFullOverlay = true) { _, _ -> writeGate.await() }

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
                SaveResult.Saved
            }
        }
        assertNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(0, shareStarts)

        dispatchPickerResult(launch.requestCode, uri = Uri.parse("content://okou.test/notes.txt"))
        waitForText(str(MediaR.string.artifact_saving))
        textRes(MediaR.string.artifact_saving).assertIsDisplayed().assert(politeLiveRegion)
        compose.runOnIdle {
            assertEquals(SaveResult.Saving, export().saveResultFor("item-1"))
            assertFalse(export().enabled)
        }

        writeGate.complete(SaveResult.Saved)
        waitForText(str(MediaR.string.artifact_saved))
        compose.runOnIdle {
            assertEquals(SaveResult.Saved, export().saveResultFor("item-1"))
            assertTrue(export().enabled)
            export().share("item-1") {
                shareStarts++
                shareGate.await()
            }
        }
        waitForText(str(MediaR.string.artifact_share_preparing))
        compose.runOnIdle { assertFalse(export().enabled) }

        shareGate.complete(SaveResult.Denied)
        waitForText(str(MediaR.string.artifact_share_denied))
        tag("artifact_action_feedback").assertIsDisplayed()
        textRes(MediaR.string.artifact_save_denied).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(export().enabled)
            assertEquals(1, shareStarts)
        }
    }

    @Test
    fun replacingTheSourceCancelsAnAcceptedSaveAndEnablesTheNewItem() {
        val activeKey = mutableStateOf("original")
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val export =
            setExportContent({ activeKey.value }, showFullOverlay = true) { _, _ ->
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }

        compose.runOnIdle { export().save("original", "notes.txt", "text/plain") }
        dispatchNextPickerResult(Uri.parse("content://okou.test/notes.txt"))
        waitForText(str(MediaR.string.artifact_saving))
        compose.waitUntil(5_000) { started.isCompleted }
        compose.runOnIdle { activeKey.value = "replacement" }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(cancelled.isCompleted)
            assertTrue(export().enabled)
            assertNull(export().saveResultFor("replacement"))
        }
    }

    @Test
    fun localPreviewExportClearsPickerTargetAndReportsFailureWhenPickerCannotLaunch() {
        lateinit var pickerTarget: MutableState<String?>
        val export = setExportContent({ "item-2" }, onPicker = { pickerTarget = it })

        val appShadow = shadowOf(compose.activity.application)
        appShadow.checkActivities(true)
        try {
            compose.runOnIdle { export().save("item-2", "doc.pdf", "application/pdf") }
            compose.waitForIdle()
            compose.runOnIdle {
                assertNull(pickerTarget.value)
                assertTrue(export().enabled)
                assertEquals(SaveResult.Failed, export().saveResultFor("item-2"))
            }
        } finally {
            appShadow.checkActivities(false)
        }
    }

    @Test
    fun localPreviewExportShareFailureRetiresPendingCopyNotice() {
        val shareGate = CompletableDeferred<SaveResult>()
        val export = setExportContent({ "doc" }, feedbackKey = { "doc" }, showSnackbarOnly = true)
        val copiedLabel = str(UiR.string.conversation_code_copied)
        val shareFailedLabel = str(MediaR.string.artifact_share_failed)

        compose.runOnIdle {
            export().share("doc") { shareGate.await() }
            export().reportFeedback(CopyFeedbackNotice(UiR.string.conversation_code_copied))
            shareGate.complete(SaveResult.Failed)
        }
        waitForText(shareFailedLabel)
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()

        compose.runOnIdle { export().snackbar.currentSnackbarData?.dismiss() }
        compose.waitForIdle()
        compose.onNodeWithText(shareFailedLabel).assertDoesNotExist()
        compose.onNodeWithText(copiedLabel).assertDoesNotExist()
    }

    @Test
    fun localPreviewExportSaveFailureRoutesThroughSnackbarAndRetiresCopyNotice() {
        val writeGate = CompletableDeferred<SaveResult>()
        val export =
            setExportContent({ "doc" }, feedbackKey = { "doc" }, showFullOverlay = true) { _, _ ->
                writeGate.await()
            }
        val copiedLabel = str(UiR.string.conversation_code_copied)
        val saveDeniedLabel = str(MediaR.string.artifact_save_denied)
        val saveFailedLabel = str(MediaR.string.artifact_save_failed)

        fun dismissAndVerifyCleared(errorLabel: String) {
            tag("artifact_action_feedback").assertIsDisplayed()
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
            writeGate.complete(SaveResult.Denied)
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
        val export =
            setExportContent(
                activeKey = { activeKey.value },
                feedbackKey = { activeKey.value },
                showFullOverlay = true,
                shouldReportShareFailure = { key -> key == activeKey.value },
            )
        // Switching activeKey cancels the in-flight open job, re-enables export on the new page,
        // and ignores stale-key openWith callbacks once activeKey has moved on.
        assertOpenCancelledAndRefusesRestart(
            export = export,
            key = "first",
            filename = "report.pdf",
            mimeType = "application/pdf",
            triggerCancel = { activeKey.value = "second" },
            extraChecks = { assertFalse(it.isOpening("second")) },
        )
    }

    @Test
    fun localPreviewExportCancelsInFlightOpenWithWhenDestinationBecomesNonInteractive() {
        val interactive = mutableStateOf(true)
        val export =
            setExportContent(
                activeKey = { "archive" },
                feedbackKey = { "archive" },
                interactive = { interactive.value },
                showFullOverlay = true,
            )
        // Pushing an overlay or starting a back transition cancels openWith without switching key
        // and refuses new openWith starts while non-interactive.
        assertOpenCancelledAndRefusesRestart(
            export = export,
            key = "archive",
            filename = "archive.zip",
            mimeType = "application/zip",
            triggerCancel = { interactive.value = false },
        )
    }

    @Test
    fun localPreviewExportCancelHandoffCancelsSynchronouslyBeforeRecomposition() {
        val export = setExportContent({ "doc" }, feedbackKey = { "doc" }, showFullOverlay = true)
        assertCancelsHandoffSynchronously(
            export(),
            MediaR.string.artifact_open_preparing,
            ArtifactOpenResult.Denied,
            { isOpening("doc") },
        ) { awaitGate ->
            export().openWith("doc", "doc.pdf", "application/pdf") { _ -> awaitGate() }
        }
        // Unified handoff cancellation also cancels in-flight share synchronously.
        assertCancelsHandoffSynchronously(
            export(),
            MediaR.string.artifact_share_preparing,
            SaveResult.Denied,
            { isSharing("doc") },
        ) { awaitGate ->
            export().share("doc") { awaitGate() }
        }
    }

    @Test
    fun localPreviewExportPromptsForPackageOpenAndDismissesOnCancelSwitchOrCancelHandoff() {
        val activeKey = mutableStateOf("apk-1")
        var openedConfirmed: Boolean? = null
        val export =
            setExportContent(activeKey = { activeKey.value }, feedbackKey = { activeKey.value })

        val title = str(MediaR.string.artifact_open_package_title)
        val confirm = str(MediaR.string.artifact_open_package_confirm)
        val cancel = str(UiR.string.settings_cancel)

        fun openPackage(key: String, filename: String) {
            compose.runOnIdle {
                export().openWith(key, filename, "application/octet-stream") { confirmed ->
                    openedConfirmed = confirmed
                    ArtifactOpenResult.Opened
                }
            }
            waitForText(title)
        }

        fun assertDismissesPackagePrompt(
            key: String,
            filename: String,
            beforeDismiss: () -> Unit = {},
            dismiss: () -> Unit,
        ) {
            openPackage(key, filename)
            beforeDismiss()
            dismiss()
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            compose.runOnIdle {
                assertTrue(export().enabled)
                assertNull(openedConfirmed)
            }
        }

        // Requesting APK open shows confirmation without running performOpen; Cancel aborts.
        assertDismissesPackagePrompt(
            "apk-1",
            "release.apk",
            beforeDismiss = {
                compose.onNodeWithText("release.apk", substring = true).assertIsDisplayed()
                compose.runOnIdle {
                    assertFalse(export().isOpening("apk-1"))
                    assertFalse(export().enabled)
                    assertNull(openedConfirmed)
                }
            },
        ) {
            compose.onNodeWithText(cancel).performClick()
        }

        // Switching activeKey and cancelHandoff both dismiss an open confirmation dialog.
        assertDismissesPackagePrompt("apk-1", "release.apk") {
            compose.runOnIdle { activeKey.value = "apk-2" }
        }
        assertDismissesPackagePrompt("apk-2", "bundle.xapk") {
            compose.runOnIdle { export().cancelHandoff() }
        }

        // Confirming passes allowPackageInstall = true to performOpen.
        openPackage("apk-2", "bundle.xapk")
        compose.onNodeWithText(confirm).performClick()
        compose.waitUntil(5_000) { openedConfirmed == true }
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    @Test
    fun overflowWaitsForThePanelAndUsesItsDismissalMode() = withKeyboardInput {
        var mode by mutableStateOf(InputMode.Touch)
        var panel by mutableStateOf(false)
        compose.setContent {
            InteractiveTheme {
                FocusReturnTestContent(mode) {
                    ViewerOverflowMenu(
                        UiR.string.chat_more_actions,
                        overflowActions = ViewerOverflowActions(panelOpen = panel),
                        previewItems = listOf(WorkspaceMenuItem("Details") { panel = true }),
                    )
                }
            }
        }
        val more = compose.onNodeWithContentDescription("More actions")
        for ((opening, returning) in focusReturnModes) {
            compose.runOnIdle { mode = opening }
            if (opening == InputMode.Keyboard) {
                more.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            } else more.assertIsNotFocused()
            more.performClick()
            compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
            more.assertIsNotFocused()
            compose.onNodeWithText("Details").performClick()
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
            compose.runOnIdle { assertTrue(panel) }
            more.assertIsNotFocused()
            compose.runOnIdle { mode = returning }
            more.assertIsNotFocused()
            compose.runOnIdle { panel = false }
            if (returning == InputMode.Keyboard) more.assertIsFocused()
            else {
                more.assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                more.assertIsNotFocused()
            }
        }
    }

    @Test
    fun previewBackHandoffUsesModeWhenReplacementBecomesInteractive() = withKeyboardInput {
        var mode by mutableStateOf(InputMode.Keyboard)
        var interactive by mutableStateOf(true)
        var toolbar by mutableIntStateOf(0)
        val backFocus = ArtifactPreviewBackFocus()
        compose.setContent {
            InteractiveTheme {
                FocusReturnTestContent(mode, interactive) {
                    key(toolbar) {
                        ImageViewerToolbar(
                            backLabel = UiR.string.okou_back,
                            onBack = {},
                            wide = false,
                            expanded = false,
                            onExpand = null,
                            saveEnabled = false,
                            onSave = null,
                            onShare = null,
                            onSource = null,
                            startupBackFocus = backFocus,
                        )
                    }
                }
            }
        }
        val back = compose.onNodeWithContentDescription("Back")
        for ((replacement, returning) in focusReturnModes) {
            back.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            compose.runOnIdle { interactive = false }
            compose.runOnIdle {
                mode = replacement
                toolbar++
            }
            back.assertIsNotFocused()
            compose.runOnIdle { mode = returning }
            back.assertIsNotFocused()
            compose.runOnIdle { interactive = true }
            if (returning == InputMode.Keyboard) back.assertIsFocused()
            else {
                back.assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                back.assertIsNotFocused()
                compose.runOnIdle { toolbar++ }
                back.assertIsNotFocused()
            }
        }
    }

    private fun withKeyboardInput(block: () -> Unit) =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            block()
        }

    @Composable
    private fun InteractiveTheme(
        interactive: Boolean = true,
        animationScale: FloatState? = null,
        content: @Composable () -> Unit,
    ) =
        OkouTheme(dark = false) {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive,
                LocalPlatformAnimationScale provides
                    (animationScale ?: LocalPlatformAnimationScale.current),
                content = content,
            )
        }

    private data class GatedHandoff<T>(
        val gate: CompletableDeferred<T>,
        val isCancelled: () -> Boolean,
    )

    private fun <T> startGatedHandoff(
        preparingTextRes: Int,
        start: (suspend () -> T) -> Unit,
    ): GatedHandoff<T> {
        val gate = CompletableDeferred<T>()
        var started = false
        var cancelled = false
        compose.runOnIdle {
            start {
                started = true
                try {
                    gate.await()
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
        }
        waitForText(str(preparingTextRes))
        compose.waitUntil(5_000) { started }
        return GatedHandoff(gate) { cancelled }
    }

    private fun assertHandoffCleared(
        export: LocalPreviewExport,
        preparingTextRes: Int,
        stillActive: LocalPreviewExport.() -> Boolean,
    ) {
        compose.waitForIdle()
        textRes(preparingTextRes).assertDoesNotExist()
        tag("artifact_action_feedback").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(export.stillActive())
            assertTrue(export.enabled)
        }
    }

    private fun assertOpenCancelledAndRefusesRestart(
        export: () -> LocalPreviewExport,
        key: String,
        filename: String,
        mimeType: String,
        triggerCancel: () -> Unit,
        extraChecks: (LocalPreviewExport) -> Unit = {},
    ) {
        val open =
            startGatedHandoff<ArtifactOpenResult>(MediaR.string.artifact_open_preparing) { awaitGate
                ->
                export().openWith(key, filename, mimeType) { _ -> awaitGate() }
            }
        compose.runOnIdle {
            assertTrue(export().isOpening(key))
            assertFalse(export().enabled)
        }

        compose.runOnIdle(triggerCancel)
        compose.waitForIdle()
        assertTrue(open.isCancelled())
        textRes(MediaR.string.artifact_open_preparing).assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(export().isOpening(key))
            extraChecks(export())
            assertTrue(export().enabled)
            var restarted = false
            export().openWith(key, filename, mimeType) { _ ->
                restarted = true
                ArtifactOpenResult.Opened
            }
            assertFalse(restarted)
            assertFalse(export().isOpening(key))
            assertTrue(export().enabled)
        }
        tag("artifact_action_feedback").assertDoesNotExist()
    }

    private fun <T> assertCancelsHandoffSynchronously(
        export: LocalPreviewExport,
        preparingRes: Int,
        completion: T,
        stillActive: LocalPreviewExport.() -> Boolean,
        start: (suspend () -> T) -> Unit,
    ) {
        val handoff = startGatedHandoff(preparingRes, start)
        val clock = compose.mainClock
        val autoAdvance = clock.autoAdvance
        clock.autoAdvance = false
        try {
            compose.runOnUiThread {
                export.cancelHandoff()
                handoff.gate.complete(completion)
                clock.scheduler.runCurrent()
            }
            assertTrue(handoff.isCancelled())
        } finally {
            clock.autoAdvance = autoAdvance
        }
        assertHandoffCleared(export, preparingRes, stillActive)
    }

    private fun setExportContent(
        activeKey: () -> String,
        feedbackKey: () -> Any = { Unit },
        interactive: () -> Boolean = { true },
        showFullOverlay: Boolean = false,
        showSnackbarOnly: Boolean = false,
        onPicker: (MutableState<String?>) -> Unit = {},
        shouldReportShareFailure: (String) -> Boolean = { true },
        writeSave: suspend (String, Uri) -> SaveResult = { _, _ -> SaveResult.Saved },
    ): () -> LocalPreviewExport {
        lateinit var export: LocalPreviewExport
        compose.setContent {
            InteractiveTheme(interactive = interactive()) {
                val key = activeKey()
                val pickerTarget = remember { mutableStateOf<String?>(null) }.also(onPicker)
                export =
                    rememberLocalPreviewExport(
                        activeKey = key,
                        pickerTarget = pickerTarget,
                        feedbackKey = feedbackKey(),
                        writeSave = writeSave,
                        shouldReportShareFailure = shouldReportShareFailure,
                    )
                if (showFullOverlay || showSnackbarOnly)
                    Box(Modifier.fillMaxSize()) {
                        val bottom = Modifier.align(Alignment.BottomCenter)
                        if (showFullOverlay)
                            ViewerActionFeedbackOverlay(
                                feedback =
                                    resolveViewerActionFeedback(
                                        sharing = export.isSharing(key),
                                        saveResult = export.saveResultFor(key),
                                        opening = export.isOpening(key),
                                    ),
                                snackbar = export.snackbar,
                                modifier = bottom,
                            )
                        else ArtifactActionFeedback(export.snackbar, bottom)
                    }
            }
        }
        return { export }
    }

    private fun str(id: Int) = compose.activity.getString(id)

    private fun tag(value: String) = compose.onNodeWithTag(value)

    private fun textRes(id: Int) = compose.onNodeWithText(str(id))

    private fun waitForText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun nextActivityForResult() =
        checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)

    private fun dispatchNextPickerResult(uri: Uri) =
        dispatchPickerResult(nextActivityForResult().requestCode, uri = uri)

    private fun dispatchPickerResult(requestCode: Int, uri: Uri) {
        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(uri),
                ),
            )
        }
    }
}
