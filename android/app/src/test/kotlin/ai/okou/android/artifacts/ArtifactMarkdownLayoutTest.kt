package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ArtifactMarkdownDocument
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h840dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtifactMarkdownLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(fontScale = 2f)
    fun rtlTableKeepsReadingOrderAndProseRemainsSelectableAtLargeFontScale() {
        val source =
            "Selectable\n\n| رقم | اسم |\n|---|---|\n|1|علي|\n\n" +
                "فقرة\n\n".repeat(12) +
                "النهاية"
        val item = ArtifactItem("review", "Review", ArtifactKind.File, null)
        val preview =
            ArtifactPreviewState(
                item.id,
                item,
                content = ArtifactContent.Text(source, ArtifactMarkdownDocument(source)),
            )
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme(dark = true) {
                    ArtifactPreview(
                        preview,
                        rememberScrollState(),
                        wide = false,
                        source = null,
                        restoreSourceFocus = false,
                        onSourceFocusRestored = {},
                        onSource = {},
                        saveResult = null,
                        sharing = false,
                        shareSnackbar = null,
                        onBrowserLaunchFailure = null,
                    )
                }
            }
        }
        val first = compose.onNodeWithText("رقم").assertIsDisplayed().getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("اسم").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(first.left >= second.right)
        val word = compose.onNodeWithText("Selectable")
        word.performMouseInput { doubleClick() }
        word.performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.C)
            keyUp(Key.CtrlLeft)
        }
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Selectable"
            }
        }
        compose.onNodeWithText("النهاية").performScrollTo().assertIsDisplayed()
    }
}
