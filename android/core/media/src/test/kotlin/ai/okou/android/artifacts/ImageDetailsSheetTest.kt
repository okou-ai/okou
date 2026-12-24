package ai.okou.android.artifacts

import ai.okou.android.LocalPagerSettled
import ai.okou.android.core.media.R
import ai.okou.android.keyboardInputModeManager
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import com.github.panpf.zoomimage.compose.rememberZoomState
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
    private val source = mutableStateOf(MediaImageSource())

    private fun showViewer(initial: MediaImageSource, keyboard: Boolean = false) {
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
    fun reducedMotionKeepsAnimatedFactsAndMovingOffThePageDiscardsThePanel() {
        val file = temporary.newFile().apply { writeBytes(AnimatedImageTestFixtures.animatedGif) }
        showViewer(
            MediaImageSource(isLocalSource = true, localFileState = LocalFileState.Ready(file)),
        )
        openDetails()
        compose.waitUntilExactlyOneExists(hasText("Animated image"), 5_000)
        compose.onNodeWithText("1 × 1 px").assertExists()
        compose.onNodeWithText("Basic information").assertDoesNotExist()
        compose.runOnIdle { settled.value = false }
        compose.onNodeWithContentDescription("Image actions").assertDoesNotExist()
        compose.onNodeWithText("Animated image").assertDoesNotExist()
        compose.runOnIdle { settled.value = true }
        compose.onNodeWithContentDescription("Image actions").assertExists()
        compose.onNodeWithText("Image details").assertDoesNotExist()
    }

    @Test
    fun detailsStayOpenWhenThePinnedOriginalReplacesTheStagedAttachment() {
        val staged = temporary.newFile().apply { writeBytes(AnimatedImageTestFixtures.animatedGif) }
        val downloaded = staged.copyTo(temporary.root.resolve("downloaded"))
        showViewer(
            MediaImageSource(hasCatalog = true, localFileState = LocalFileState.Ready(staged)),
        )
        openDetails()
        compose.waitUntilExactlyOneExists(hasText("Animated image"), 5_000)

        compose.runOnIdle { source.value = source.value.copy(originalName = "sample.gif") }
        compose.onNodeWithText("Animated image").assertExists()
        compose.runOnIdle {
            source.value =
                source.value.copy(sourceFile = PinnedDiskFile(downloaded, "upload", { null }, {}))
        }
        compose.onNodeWithText("Animated image").assertExists()

        // A different attachment can have the same display name.
        compose.runOnIdle {
            source.value =
                source.value.copy(
                    localFileState = null,
                    sourceFile = PinnedDiskFile(downloaded, "replacement", { null }, {}),
                )
        }
        compose.onNodeWithText("Image details").assertDoesNotExist()
    }

    @Test
    fun keyboardMenuFocusReturnsAfterDismissingDetails() {
        val file = temporary.newFile().apply { writeBytes(AnimatedImageTestFixtures.staticPng) }
        showViewer(
            MediaImageSource(isLocalSource = true, localFileState = LocalFileState.Ready(file)),
            keyboard = true,
        )
        val actions = compose.onNodeWithContentDescription("Image actions")
        actions.performSemanticsAction(SemanticsActions.RequestFocus)
        actions.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithText("Image details").performClick()
        compose.waitUntilExactlyOneExists(hasText("Original resolution"), 5_000)
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntilDoesNotExist(hasText("Image details"), 5_000)
        actions.assertIsFocused()
    }

    @Test
    fun renderedSvgHasNoFixedResolutionOrBitmapMetadata() {
        showViewer(
            MediaImageSource(
                hasCatalog = true,
                fallbackBitmap = Bitmap.createBitmap(48, 24, Bitmap.Config.ARGB_8888),
                originalName = "Coast.svg",
                originalSize = 1200,
                svgPreview = true,
            ),
        )
        openDetails()
        compose.waitUntilExactlyOneExists(hasText("No fixed resolution"), 5_000)
        compose.onNodeWithText("Coast.svg").assertExists()
        compose.onNodeWithText("SVG").assertExists()
        compose.onNodeWithText("File size").assertExists()
        compose.onNodeWithText("Pixel count").assertDoesNotExist()
        compose.onNodeWithText("Original image details are unavailable.").assertDoesNotExist()
    }

    @Test
    fun previewOnlyImageShowsAccessInDetailsWhileDownloadableOmitsIt() {
        val file = temporary.newFile().apply { writeBytes(AnimatedImageTestFixtures.staticPng) }
        showViewer(
            MediaImageSource(
                sourceFile = PinnedDiskFile(file, "preview-only-png", { null }, {}),
                previewOnly = true,
            ),
        )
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
            MediaImageSource(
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
