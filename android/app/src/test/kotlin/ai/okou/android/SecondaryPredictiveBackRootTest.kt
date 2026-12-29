package ai.okou.android

import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.navigationevent.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SecondaryPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun backDragPausesTheResourceVideoAndCancellationDoesNotRestartIt() {
        val players = openResourceVideo()
        waitIdle { players.current?.isPlaying == true }
        val player = checkNotNull(players.current)
        val back = PredictiveBackGesture(compose)
        back.assertSlides(tag("artifact_preview_surface"))
        compose.runOnIdle { assertTrue(!player.playWhenReady && !player.released) }
        back.cancel()
        compose.runOnIdle { assertTrue(!player.playWhenReady && players.current === player) }
    }

    @Test
    fun resourcesBackKeepsConversationInlineImagesCacheOnlyUntilCommit() {
        val image = InlineImageFixture(app.fixture)
        val imageSource = "/artifacts/${image.readyReference}"
        image.install(latest = "![${image.readyAlt}]($imageSource)", earlier = false)
        openChat()
        val images = ready.chatArtifacts.inlineImages
        waitMainIdle(8_000) { images.thumbnail(CHAT_PERSONAL, imageSource) != null }
        val beforeImages = image.references.toList()
        clickThrough(desc("Chat actions"), text("Chat resources"))
        val resources = tag("chat_artifact_resources").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val cachedImage = unmergedNode(hasContentDescription(image.readyAlt) and hasClickAction())
        back.assertSlides(resources)
        cachedImage.assertExists()
        compose.runOnIdle { images.invalidate(setOf(CHAT_PERSONAL)) }
        cachedImage.assertDoesNotExist()
        back.cancel()
        resources.assertIsDisplayed()
        assertEquals(beforeImages, image.references.toList())
        back.assertSlides(resources)
        cachedImage.assertDoesNotExist()
        assertEquals(beforeImages, image.references.toList())
        back.commit()
        tag("conversation").assertIsDisplayed()
        waitMainIdle(8_000) { images.thumbnail(CHAT_PERSONAL, imageSource) != null }
        assertTrue(image.references.size > beforeImages.size)
    }

    @Test
    fun artifactSourceChatReturnsToItsHubPreview() {
        val (_, body) = openHubSummarySource(awaitBody = true)
        val chat = tag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(chat)
        text(body, substring = true, useUnmergedTree = true).assertExists()
        partialText(body).assertDoesNotExist()
        back.commit()
        awaitSource()
        chat.assertDoesNotExist()
    }

    private fun installResourcesFixture(includeVideo: Boolean = false) =
        ArtifactApiFixture(app.fixture, includeVideo = includeVideo).apply {
            install()
            app.responseGate.countDown()
            openChatResources(sourceTitle)
        }

    private fun openResourceVideo(): FakeMediaPlayerRegistry {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        clickAfter(installResourcesFixture(includeVideo = true).video.title)
        awaitDescription("Play").performClick()
        return players
    }

    private fun openHubSummarySource(awaitBody: Boolean = false): Pair<ArtifactApiFixture, String> {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        app.responseGate.signalAndAwait { awaitText(fixture.sourceTitle) }
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        awaitSource()
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        if (awaitBody) awaitText(body, partial = true)
        openSource()
        return fixture to body
    }

    private fun openChat(title: String = "Personal chat") {
        app.responseGate.countDown()
        clickAfter(title)
    }
}
