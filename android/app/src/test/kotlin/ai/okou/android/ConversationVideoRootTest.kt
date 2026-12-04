package ai.okou.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.height
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ConversationVideoRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun anOpaqueVideoReferenceLoadsOnlyItsPosterUntilPlayed() {
        val fixture = InlineImageFixture(app.fixture, "video00001", "video/mp4")
        fixture.filename = "Demo.mp4"
        fixture.install(latest = "![Watch the demo](</artifacts/video00001>)", earlier = false)
        openChat()

        val play = playTile("Watch the demo")
        compose.waitUntilExactlyOneExists(play, 8_000)
        compose.waitUntil("poster requested", 8_000) { fixture.thumbnails.isNotEmpty() }
        assertTrue(fixture.originals.isEmpty())
        compose.onNode(play).performClick()
        val view = awaitVideoPlayback()
        val frame = compose.onNodeWithTag("artifact_preview_surface").getUnclippedBoundsInRoot()
        val access = compose.onNodeWithText("Preview only").getUnclippedBoundsInRoot()
        assertTrue(access.bottom < frame.top + frame.height / 2)
        assertEquals(
            app.fixture.server.url("/inline-original/video00001").toString(),
            shadowOf(view).videoURIString,
        )
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertFalse(compose.runOnIdle { view.isPlaying })
    }

    @Test
    fun aPublicVideoWithNoPosterCanPlayWithoutAnImageRequest() {
        val fixture = InlineImageFixture(app.fixture)
        val url = app.fixture.server.url("/inline-original/demo.mp4?rev=2")
        fixture.install(latest = "![Public demo](<$url>)", earlier = false)
        openChat()
        val play = playTile("Public demo")
        compose.waitUntilExactlyOneExists(play, 8_000)
        assertTrue(fixture.originals.isEmpty())
        compose.onNode(play).performClick()
        assertEquals(url.toString(), shadowOf(awaitVideoPlayback()).videoURIString)
    }

    @Test
    fun aVideoResultCardPlaysOnTapAndStaysPausedWhenReachedFromAPhoto() {
        val fixture = InlineImageFixture(app.fixture, "video00001.mp4", "video/mp4")
        val source = "/artifacts/${fixture.readyReference}"
        fixture.install(
            latest = "![Cover](/artifacts/${fixture.earlierReference})\n\n[Demo]($source)",
            earlier = false,
        )
        openChat()
        val card = playTile("Demo")
        compose.waitUntilExactlyOneExists(hasContentDescription("Demo"), 8_000)
        compose.onNode(hasContentDescription("Demo")).performScrollTo()
        compose.waitUntilExactlyOneExists(card, 8_000)
        compose.onNode(card).performClick()
        awaitVideoPlayback()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(card and isFocused(), 8_000)

        compose.onNode(hasContentDescription("Cover")).performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription("Cover"),
            8_000,
        )
        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        awaitText("Play")
        assertTrue(
            compose.runOnIdle {
                compose.activity.window.decorView.videoPreview()?.isPlaying != true
            },
        )
    }

    @Test
    fun audioInAnMp4ContainerStillOpensFromItsResultCard() {
        val fixture = InlineImageFixture(app.fixture, "audio00001.mp4", "audio/mp4")
        fixture.filename = "Interview.mp4"
        fixture.install(
            latest = "[Listen to the interview](/artifacts/${fixture.readyReference})",
            earlier = false,
        )
        openChat()
        val card = hasText("Listen to the interview") and hasText("File")
        compose.waitUntilExactlyOneExists(card, 8_000)
        compose.onNode(card).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 8_000)
        assertNull(compose.runOnIdle { compose.activity.window.decorView.videoPreview() })
    }

    @Test
    fun aFileCardOpensPausedWhenVideoAccessReturns() {
        val fixture = InlineImageFixture(app.fixture, "video00001.mp4", "video/mp4")
        fixture.readyReferenceDenied = true
        fixture.install(
            latest = "[Watch the interview](/artifacts/${fixture.readyReference})",
            earlier = false,
        )
        openChat()
        val card = hasText("Watch the interview") and hasText("File")
        compose.waitUntilExactlyOneExists(card, 8_000)
        fixture.readyReferenceDenied = false
        compose.onNode(card).performClick()
        awaitText("Play")
        assertNull(compose.runOnIdle { compose.activity.window.decorView.videoPreview() })
        compose.onNodeWithText("Play").performClick()
        awaitVideoPlayback()
    }

    @Test
    fun revisitingChatRecoversAFailedVideoPoster() {
        val fixture = InlineImageFixture(app.fixture, "video00001", "video/mp4")
        val source = "/artifacts/${fixture.readyReference}"
        fixture.invalidReadyThumbnail = true
        fixture.install(latest = "![Demo]($source)", earlier = false)
        openChat()
        val play = playTile("Demo")
        compose.waitUntilExactlyOneExists(play, 8_000)
        compose.waitUntil("first cover requested", 8_000) { fixture.thumbnails.isNotEmpty() }
        compose.onNode(play).performClick()
        awaitVideoPlayback()
        fixture.invalidReadyThumbnail = false
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(play, 8_000)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntil("authorized cover recovered", 8_000) {
            compose.runOnIdle {
                ready.chatArtifacts.inlineImages.thumbnail(CHAT_PERSONAL, source) != null
            }
        }
        compose.onNode(play).assertExists()
    }

    @Test
    fun aSentBinaryMp4WithNoCoverPlaysUntilTheFileGrantIsRevoked() {
        val api = app.fixture
        val name = "Walkthrough.mp4"
        val url = api.server.url("/artifact-bytes/recording")
        val revoked = AtomicBoolean()
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/web/file-url" && revoked.get())
                MockResponse().setResponseCode(404)
            else if (request.requestUrl?.encodedPath == "/api/web/file-url")
                jsonResponse(
                    """{"url":"$url","downloadUrl":"$url","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}""",
                )
            else respond(request)
        }
        api.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 17,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"file","fileId":"recording","filenameSnapshot":"$name","contentType":"application/octet-stream"}]}}""",
                ),
                historyEventWire(type = "run.completed", payload = "null"),
            ),
        )
        openChat()
        val play = playTile(name)
        compose.waitUntilExactlyOneExists(play, 8_000)
        compose.onNode(play).performClick()
        assertEquals(url.toString(), shadowOf(awaitVideoPlayback()).videoURIString)
        revoked.set(true)
        awaitFileAction("Share file")
        compose.onNodeWithText("Share file").performClick()
        awaitText("Source unavailable")
        assertNull(compose.runOnIdle { compose.activity.window.decorView.videoPreview() })
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(hasContentDescription(name), 8_000)
        compose.onNode(play).assertDoesNotExist()
    }

    private fun openChat() {
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
    }

    private fun playTile(label: String) =
        hasContentDescription(label) and
            SemanticsMatcher("Play action") {
                SemanticsActions.OnClick in it.config &&
                    it.config[SemanticsActions.OnClick].label == "Play"
            }
}
