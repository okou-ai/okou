package ai.okou.android

import ai.okou.android.artifacts.ArtifactPreviewEdge
import android.os.Looper
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h850dp", application = ChatListApplication::class)
internal class ArtifactPreviewEdgeRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun workspaceResumesFailedFilteredEdgeAndKeepsFocusOnArrival() = compose.withKeyboardInput {
        val fixture = ArtifactApiFixture(app.fixture, includeGalleryImages = true)
        fixture.pageSize = 1
        fixture.install()
        val appends = AtomicInteger()
        val releaseList = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = response@{ request ->
            val url = checkNotNull(request.requestUrl)
            if (
                url.encodedPath == "/api/artifacts/catalog" &&
                    url.queryParameter("kind") == "file" &&
                    url.queryParameter("keyword") == "Launch" &&
                    url.queryParameter("cursor") == "1"
            ) {
                when (appends.incrementAndGet()) {
                    1 -> check(releaseList.await(10, TimeUnit.SECONDS))
                    2 -> return@response MockResponse().setResponseCode(400)
                    3 -> check(releaseRetry.await(10, TimeUnit.SECONDS))
                }
            }
            respond(request)
        }
        try {
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            selectArtifactFilter("Files")
            val query = compose.onNodeWithTag("chat_search_query")
            query.performTextReplacement("Launch")
            awaitText(fixture.summary.title)
            compose.waitUntil(5_000) { appends.get() >= 1 }
            compose.onNodeWithText(fixture.summary.title).performClick()
            awaitText("Couldn’t load more")
            assertPassiveStatus("Couldn’t load more")
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(2, appends.get())

            resumeArtifactRoute()
            compose.waitUntil(5_000) { appends.get() >= 3 }
            val source = compose.onNodeWithTag("artifact_source_conversation")
            source.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            assertPassiveEdgeLoader("Loading more artifacts…")
            compose.onNodeWithText("Loading more artifacts…").assertDoesNotExist()
            releaseRetry.countDown()

            val next = awaitPagingActions(fixture.summary.title)
            source.assertIsFocused().assertIsDisplayed()
            compose.onNodeWithContentDescription("Loading more artifacts…").assertDoesNotExist()
            pageForward(next)
            compose.waitUntilExactlyOneExists(
                hasTestTag("artifact_image_transform") and
                    hasContentDescription(fixture.galleryImages.first().title),
                5_000,
            )
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            compose.onNodeWithText(fixture.summary.title).assertIsDisplayed().assertIsFocused()
            assertArtifactFilterSelected("Files")
            query.assertTextContains("Launch")
        } finally {
            releaseList.countDown()
            releaseRetry.countDown()
        }
    }

    @Test
    fun chatResourcesContinuesTheCanceledCursorAfterReturningToTheForeground() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.pageSize = 1
        fixture.install()
        val appends = AtomicInteger()
        val releaseOld = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val url = checkNotNull(request.requestUrl)
            if (
                url.encodedPath == "/api/artifacts/catalog" &&
                    url.queryParameter("chatThreadId") == CHAT_PERSONAL &&
                    url.queryParameter("cursor") == "1" &&
                    appends.incrementAndGet() <= 2
            ) {
                check(releaseOld.await(10, TimeUnit.SECONDS))
            }
            respond(request)
        }
        try {
            app.responseGate.countDown()
            openChatResources(fixture.sourceTitle)
            awaitText(fixture.checklist.title)
            compose.waitUntil(5_000) { appends.get() >= 1 }
            compose.onNodeWithText(fixture.checklist.title).performClick()
            compose.waitUntil(5_000) { appends.get() >= 2 }
            compose.waitUntilExactlyOneExists(
                hasContentDescription("Loading more artifacts…"),
                5_000,
            )
            compose.onNodeWithText("Loading more artifacts…").assertDoesNotExist()
            val model = ready.chatArtifacts
            val visit = checkNotNull(model.previewVisit)
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            compose.waitUntil("stopped preview continuation is canceled", 5_000) {
                // Cancellation returns from IO through the paused Robolectric main looper.
                shadowOf(Looper.getMainLooper()).idle()
                !model.active && visit.edge == ArtifactPreviewEdge.Idle
            }
            assertEquals(2, appends.get())
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(5_000) { appends.get() >= 3 }

            awaitText("Check the release notes", partial = true)
            pageForward(awaitPagingActions(fixture.checklist.title))
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(3, appends.get())
        } finally {
            releaseOld.countDown()
        }
    }

    private fun awaitPagingActions(title: String): SemanticsNodeInteraction {
        val node =
            hasContentDescription(title) and
                SemanticsMatcher("has paging actions") {
                    it.config.getOrNull(SemanticsActions.CustomActions)?.isNotEmpty() == true
                }
        compose.waitUntilExactlyOneExists(node, 5_000)
        return compose.onNode(node)
    }

    private fun pageForward(page: SemanticsNodeInteraction) {
        val action = page.fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnIdle { assertTrue(action.action()) }
    }

    private fun assertPassiveStatus(text: String) {
        compose
            .onNodeWithText(text)
            .assertIsDisplayed()
            .assertHasNoClickAction()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
    }

    private fun assertPassiveEdgeLoader(description: String) {
        compose
            .onNodeWithContentDescription(description)
            .assertIsDisplayed()
            .assertHasNoClickAction()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
    }
}
