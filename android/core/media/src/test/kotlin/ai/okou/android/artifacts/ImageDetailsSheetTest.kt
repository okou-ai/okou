package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.MediaImageSource as ImageSource
import ai.okou.android.core.media.R
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.github.panpf.zoomimage.compose.rememberZoomState
import org.junit.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = MediaTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageDetailsSheetTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val temporary = TemporaryFolder()
    private val settled = mutableStateOf(true)
    private val source = mutableStateOf(ImageSource())

    private fun showViewer(initial: ImageSource, keyboard: Boolean = false) {
        val keyboardMode = keyboardInputModeManager()
        source.value = initial
        compose.setContent {
            val mode = if (keyboard) keyboardMode else LocalInputModeManager.current
            CompositionLocalProvider(LocalInputModeManager provides mode) {
                MaterialTheme {
                    ImageViewerSurface(
                        wide = false,
                        expanded = false,
                        setExpanded = {},
                        toolbar = { _, _ ->
                            ImageViewerToolbar(
                                backLabel = R.string.artifact_previous_item,
                                onBack = {},
                                wide = false,
                                expanded = false,
                                onExpand = null,
                                saveEnabled = false,
                                onSave = null,
                                onShare = null,
                                onSource = null,
                            )
                        },
                    ) { modifier ->
                        CompositionLocalProvider(LocalPagerSettled provides settled.value) {
                            ImageViewerPage(
                                source.value,
                                "sample.gif",
                                rememberZoomState(),
                                null,
                                modifier,
                                animationScale = 0f,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun openDetails() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Image actions"), 5_000)
        compose.onNodeWithContentDescription("Image actions").performClick()
        compose.onNodeWithText("Image details").performClick()
    }

    @Test
    fun previewOnlyImageShowsAccessInDetailsWhileDownloadableOmitsIt() {
        val file = temporary.newFile().apply { writeBytes(AnimatedImageTestFixtures.staticPng) }
        val sourceFile = PinnedDiskFile(file, "preview-only-png", { null }, {})
        showViewer(ImageSource(sourceFile = sourceFile, previewOnly = true))
        compose.onNodeWithText("Preview only").assertDoesNotExist()
        openDetails()
        compose.waitUntilExactlyOneExists(hasText("Original resolution"), 5_000)
        compose.onNodeWithText("Access").assertExists()
        compose.onNodeWithText("Preview only").assertExists()

        compose.runOnIdle { source.value = source.value.copy(previewOnly = false) }
        compose.waitUntilDoesNotExist(hasText("Preview only"), 5_000)
        compose.onNodeWithText("Access").assertDoesNotExist()
        compose.onNodeWithText("Original resolution").assertExists()
    }

    @Test
    fun thumbnailOnlyFailureDoesNotRevealPreviewDimensionsAndDenialDismissesDetails() {
        showViewer(
            ImageSource(
                hasCatalog = true,
                thumbnail = Bitmap.createBitmap(48, 24, Bitmap.Config.ARGB_8888),
                problem = ArtifactProblem.Temporary,
                previewOnly = true,
            ),
        )
        compose.onNodeWithText("Preview only").assertDoesNotExist()
        openDetails()
        val unavailable = "Original image details are unavailable."
        compose.waitUntilExactlyOneExists(hasText(unavailable), 5_000)
        compose.onNodeWithText("Access").assertExists()
        compose.onNodeWithText("Preview only").assertExists()
        compose.onNodeWithText("Original resolution").assertDoesNotExist()
        compose.runOnIdle { source.value = source.value.copy(problem = ArtifactProblem.Denied) }
        compose.onNodeWithText(unavailable).assertDoesNotExist()
        compose.onNodeWithText("Preview only").assertDoesNotExist()
        compose.onNodeWithContentDescription("Image actions").assertDoesNotExist()
    }
}
