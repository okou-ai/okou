package ai.okou.android

import android.view.KeyEvent
import androidx.compose.ui.test.*
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Keep the API 32 native graphics sandbox on one worker. Each case gets a fresh Activity.
@Config(sdk = [32])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class Api32NativeRootTest : ArtifactCatalogRootTestFixture() {
    @Before fun preparePermissions() = prepareTestApplicationPermissions(app)

    @Test
    fun chatActionsMenuTakesBackBeforeTheConversationMoves() {
        startOnList()
        text("Personal chat").performClick()
        val conversation = tag("conversation")
        desc("Chat actions").performClick()
        val popup = tag("workspace_popup").assertIsDisplayed()
        val bounds = conversation.bounds()

        compose.runOnIdle {
            val window = testPopupWindows().single()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) assertTrue(
                window.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_BACK)),
            )
        }
        assertEquals(bounds, conversation.bounds())
        assertMissingThenDisplayed(popup, conversation)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h840dp")
    fun fullCodeCopyUsesTheSharedFiveSecondTimeout() {
        val source = codeLines()
        startCodeChat(settledCodeReply("```kt\n$source```"))
        awaitText("Showing 12 / 16 lines")
        openFullCode()
        desc("Copy code").performClick()
        val notice = awaitAnyMatch(hasText("Code copied"))
        advanceAndExpect(4_700) { notice.assertIsDisplayed() }
        advanceAndExpect(650) { notice.assertDoesNotExist() }
        assertCodeClipboard(source)
    }

    @Test
    fun previewOnlyImageCopiesTheOwnerLinkWhileAnotherArtifactsPolicyIsPending() {
        val fixture = installPreviewOnlyImage()
        val reads = CopyOnWriteArrayList<String>()
        val releaseChecklist = CountDownLatch(1)
        interceptCommands { request, previous ->
            val match =
                Regex("^/api/artifacts/([^/]+)/visibility$").matchEntire(request.path.orEmpty())
            if (match != null) {
                assertEquals("GET", request.method)
                val id = match.groupValues[1]
                reads += id
                if (id == fixture.checklist.id) check(releaseChecklist.await(15, TimeUnit.SECONDS))
                artifactPolicy(id)
            } else previous(request)
        }
        releaseLatches(releaseChecklist) {
            openFilteredItem(fixture, null, fixture.checklist.title)
            fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
            compose.waitUntil(5_000) { reads == listOf(fixture.checklist.id) }
            desc("More actions").clickAndExpect { awaitText("Checking access…") }
            assertEquals(listOf(fixture.checklist.id), reads)
            closeArtifactActions()
            desc("Back to artifacts").performClick()
            clickAfter(fixture.image.title)
            copyPreviewOnlyImageLink()
            waitExists(hasText(PRIVATE_LINK_CONFIRMATION), 5_000)
            val feedback = tag("artifact_action_feedback").bounds()
            val count = tag("artifact_preview_count").bounds()
            text("Preview only").assertDoesNotExist()
            assertTrue(
                "Snackbar $feedback must stay above count $count",
                feedback.bottom < count.top,
            )
        }
        assertEquals(listOf(fixture.checklist.id, fixture.image.id), reads)
        desc("Image actions").performClick()
        clickAfter("Image details")
        awaitText("Access")
        awaitText("Preview only")
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }
}
