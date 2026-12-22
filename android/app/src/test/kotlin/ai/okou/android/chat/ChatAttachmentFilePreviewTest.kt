package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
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
class ChatAttachmentFilePreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun chatAttachmentFilePreviewGatesSaveWhilePickingAndReportsInvalidDestination() {
        val archive = File(temporary.root, "bundle.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        compose.setContent { AttachmentFilePreviewHost(archive) }

        val saveButton = compose.onNodeWithText(str(UiR.string.instructions_save))
        saveButton.assertIsEnabled().performClick()
        val firstLaunch = nextActivityForResult()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, firstLaunch.intent.action)
        saveButton.assertIsNotEnabled()

        dispatchPickerResult(firstLaunch.requestCode, Activity.RESULT_CANCELED)
        saveButton.assertIsEnabled().performClick()
        dispatchPickerResult(
            nextActivityForResult().requestCode,
            uri = Uri.parse("file:///invalid.bin"),
        )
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
        restoration.setContent { AttachmentFilePreviewHost(archive) }

        val saveButton = compose.onNodeWithText(str(UiR.string.instructions_save))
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

    @Composable
    private fun AttachmentFilePreviewHost(archive: File) {
        OkouTheme(dark = false) {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                ChatAttachmentFilePreview(
                    filename = archive.name,
                    contentType = "application/octet-stream",
                    size = archive.length(),
                    file = LocalFileState.Ready(archive),
                    close = {},
                )
            }
        }
    }

    private fun str(id: Int) = compose.activity.getString(id)

    private fun waitForText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun nextActivityForResult() =
        checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)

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
