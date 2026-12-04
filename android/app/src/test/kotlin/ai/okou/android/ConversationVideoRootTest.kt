package ai.okou.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun aSentBinaryMp4WithNoCoverPlaysFromItsAttachment() {
        val api = app.fixture
        val name = "Walkthrough.mp4"
        val url = api.server.url("/artifact-bytes/recording")
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/web/file-url")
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
