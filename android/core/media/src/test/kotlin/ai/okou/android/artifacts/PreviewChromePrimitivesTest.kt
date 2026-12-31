package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactSaveResult as SaveResult
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

        fun dismissPrompt(filename: String, dismiss: () -> Unit) {
            openPackage(activeKey.value, filename)
            compose.onNodeWithText(filename, substring = true).assertIsDisplayed()
            compose.runOnIdle {
                assertFalse(export().enabled)
                assertNull(openedConfirmed)
            }
            dismiss()
            compose.onNodeWithText(title).assertDoesNotExist()
            compose.runOnIdle {
                assertTrue(export().enabled)
                assertNull(openedConfirmed)
            }
        }
        dismissPrompt("release.apk") { compose.onNodeWithText(cancel).performClick() }
        dismissPrompt("release.apk") { compose.runOnIdle { activeKey.value = "apk-2" } }
        dismissPrompt("bundle.xapk") { compose.runOnIdle { export().cancelHandoff() } }

        // Confirming passes allowPackageInstall = true to performOpen.
        openPackage("apk-2", "bundle.xapk")
        compose.onNodeWithText(confirm).performClick()
        compose.waitUntil(5_000) { openedConfirmed == true }
        compose.onNodeWithText(title).assertDoesNotExist()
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

    private fun setExportContent(
        activeKey: () -> String,
        feedbackKey: () -> Any = { Unit },
        interactive: () -> Boolean = { true },
        showFullOverlay: Boolean = false,
        showSnackbarOnly: Boolean = false,
        onPicker: (MutableState<String?>) -> Unit = {},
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

    private fun waitForText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)
}
