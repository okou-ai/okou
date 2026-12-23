package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.artifacts.ArtifactsTestApplication
import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.IntentCompat
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ArtifactsTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationMermaidViewerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val request =
        MermaidRenderRequest(
            "flowchart LR\n  A[Draft] --> B[Review] --> C[Publish] --> D[Complete]",
            Color.WHITE,
            Color.WHITE,
            Color.BLACK,
            Color.GRAY,
            Color.BLUE,
            Color.WHITE,
        )

    @Test
    fun cancelThenSaveWritesTheBoundedViewerPngAndConfirmsIt() {
        val visit = showDiagram()
        compose.onNodeWithTag("artifact_preview_title").assertTextEquals("Mermaid diagram")
        pick(Activity.RESULT_CANCELED, null)
        val destination = Uri.parse("content://save-fixture/diagram.png")
        val output = ByteArrayOutputStream()
        shadowOf(compose.activity.contentResolver).registerOutputStream(destination, output)
        pick(Activity.RESULT_OK, Intent().setData(destination))
        compose.waitUntilExactlyOneExists(hasText("File saved"), 5_000)
        val data = output.toByteArray()
        val png = checkNotNull(BitmapFactory.decodeByteArray(data, 0, data.size))
        assertTrue(png.width > visit.preview.width)
        assertTrue(maxOf(png.width, png.height) <= 4096)
        assertTrue(png.width * png.height <= 4_000_000)
        assertTrue(png.sameAs(checkNotNull(visit.image)))
    }

    @Test
    fun invalidDestinationReportsFailureAndLeavesDiagramUsable() {
        showDiagram()
        pick(Activity.RESULT_OK, Intent().setData(Uri.parse("file:///invalid.png")))
        compose.waitUntilExactlyOneExists(hasText("Couldn’t save the file."), 5_000)
        compose.onNodeWithContentDescription("Image actions").assertIsDisplayed()
    }

    @Test
    fun chooserReceivesAReadablePngWithOnlyReadAccess() {
        val activity = compose.activity
        val authority = "${activity.packageName}.artifact-shares"
        val visit = showDiagram()
        val share = hasContentDescription("Share image") and isEnabled()
        compose.waitUntilExactlyOneExists(share, 5_000)
        compose.onNode(share).performClick()
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(activity).nextStartedActivity
            launched != null
        }
        val chooser = checkNotNull(launched)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send =
            checkNotNull(
                IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java),
            )
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/png", send.type)
        assertEquals(
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
            send.flags and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
        )
        val uri =
            checkNotNull(
                IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java),
            )
        assertEquals(authority, uri.authority)
        assertEquals(uri, send.clipData?.getItemAt(0)?.uri)
        val png =
            checkNotNull(
                activity.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it)
                },
            )
        assertTrue(png.sameAs(checkNotNull(visit.image)))
    }

    @Test
    fun leavingBeforeThePickerReturnsDoesNotWriteTheOldDiagram() {
        var current = true
        val visit = showDiagram { current }
        val destination = Uri.parse("content://save-fixture/stale.png")
        val output = ByteArrayOutputStream()
        shadowOf(compose.activity.contentResolver).registerOutputStream(destination, output)
        pick(Activity.RESULT_OK, Intent().setData(destination)) { current = false }
        compose.runOnIdle { assertFalse(visit.picking) }
        assertEquals(0, output.size())
        compose.onNodeWithText("File saved").assertDoesNotExist()
    }

    @Test
    fun coveredViewerDiscardsThePickerResultAndCanSaveAfterReturning() {
        val interactive = mutableStateOf(true)
        showDiagram(interactive = { interactive.value })
        val destination = Uri.parse("content://save-fixture/covered.png")
        val output = ByteArrayOutputStream()
        shadowOf(compose.activity.contentResolver).registerOutputStream(destination, output)
        pick(Activity.RESULT_OK, Intent().setData(destination)) {
            compose.runOnIdle { interactive.value = false }
            compose.waitForIdle()
        }
        compose.runOnIdle { interactive.value = true }
        val next = Uri.parse("content://save-fixture/active.png")
        val saved = ByteArrayOutputStream()
        shadowOf(compose.activity.contentResolver).registerOutputStream(next, saved)
        pick(Activity.RESULT_OK, Intent().setData(next))
        compose.waitUntilExactlyOneExists(hasText("File saved"), 5_000)
        assertEquals(0, output.size())
        assertTrue(saved.size() > 0)
    }

    @Test
    fun wideDiagramGetsMoreZoomDetailWithoutReplacingTheCachedPreview() {
        val renderer = ConversationMermaidRenderer(compose.activity.applicationContext)
        val wide =
            request.copy(source = "flowchart LR\n" + (1..14).joinToString(" --> ") { "N$it" })
        runBlocking {
            val preview = checkNotNull(renderer.render(wide).bitmap)
            val larger = checkNotNull(renderer.renderViewer(wide))
            assertTrue(preview.width <= 2560)
            assertTrue(larger.width in 2561..4096)
            assertTrue(larger.width * larger.height <= 4_000_000)
            assertSame(preview, renderer.cached(wide)?.bitmap)
        }
    }

    private fun showDiagram(
        interactive: () -> Boolean = { true },
        current: () -> Boolean = { true },
    ): MermaidDiagramVisit {
        val renderer = ConversationMermaidRenderer(compose.activity.applicationContext)
        val preview = checkNotNull(runBlocking { renderer.render(request) }.bitmap)
        val visit = MermaidDiagramVisit(preview, renderer, request)
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive()) {
                    ChatDiagramViewer(visit, "Mermaid diagram", false, {}, current)
                }
            }
        }
        return visit
    }

    private fun action(label: String) {
        compose.onNodeWithContentDescription("Image actions").performClick()
        compose.waitUntilExactlyOneExists(hasText(label) and isEnabled(), 5_000)
        compose.onNodeWithText(label).performClick()
    }

    private fun pick(code: Int, result: Intent?, beforeResult: () -> Unit = {}) {
        action("Save image")
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        assertEquals("image/png", launch.intent.type)
        assertEquals("diagram.png", launch.intent.getStringExtra(Intent.EXTRA_TITLE))
        beforeResult()
        compose.activityRule.scenario.onActivity {
            assertTrue(it.activityResultRegistry.dispatchResult(launch.requestCode, code, result))
        }
    }
}
