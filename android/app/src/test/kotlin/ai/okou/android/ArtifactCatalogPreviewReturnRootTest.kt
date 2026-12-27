package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.graphics.Color
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class ArtifactCatalogPreviewReturnRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCatalogRestoresFocusWithoutReplacingTheVisibleList() = verifyReturnAfterImageRemoval()

    @Test
    @KeyboardInput
    fun artifactsCategoryReceivesFocusWhenThePreviewWasTheLastResult() =
        verifyReturnAfterImageRemoval(removeAll = true)

    @Test
    @KeyboardInput
    fun recreatedCatalogReturnsToTheNearestResultWhenTheOpenedImageIsRemoved() =
        verifyReturnAfterImageRemoval(recreateActivity = true)

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun closingAWidePreviewRestoresTheOpeningRowAndViewport() = withQualifiers {
        val fixture = installAndOpen(HUB, extraFiles = 12, awaitItem = { it.checklist.title })
        val list = tag("artifact_list")
        val openingItem = fixture.allItems.first { it.title == "Launch reference 6" }
        val openingRow = row(openingItem.title)
        list.performScrollToNode(openingRow)
        val opened = node(openingRow)
        opened.focus()
        val openingBounds = opened.bounds()
        opened.press(Key.Enter)
        tag("artifact_preview_title").assertTextContains(openingItem.title)
        list.performScrollToNode(hasText(fixture.checklist.title))
        opened.assertDoesNotExist()
        backToArtifacts()
        opened.assertDisplayedAndFocused()
        assertEquals(openingBounds, opened.bounds())
        opened.press(Key.Enter)
        fixture.removedCatalogIds =
            fixture.allItems.drop(1).takeWhile { it != openingItem }.map { it.id }.toSet()
        resumeArtifactRoute()
        waitMainIdle("catalog refreshed without the removed rows") {
            catalogItems().orEmpty().let { items ->
                items.any { it.id == openingItem.id } &&
                    items.none { it.id in fixture.removedCatalogIds }
            }
        }
        list.performScrollToNode(hasText("Launch reference 12"))
        opened.assertDoesNotExist()
        RuntimeEnvironment.setQualifiers("en-rUS-w1180dp-h300dp")
        recreate()
        backToArtifacts()
        opened.assertDisplayedAndFocused()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun returningToAPartlyVisibleNeighborKeepsTheCatalogPosition() {
        val fixture = installAndOpen(HUB, includeVideo = true, awaitItem = { it.checklist.title })
        val list = tag("artifact_list")
        val opened = text(fixture.image.title)
        list.performScrollToNode(hasText(fixture.image.title))
        opened.focus().press(Key.Enter)
        waitTag("artifact_image_toolbar")
        fixture.removedCatalogIds = setOf(fixture.image.id)
        resumeArtifactRoute()
        awaitRemovedFromCatalog(fixture.image.id)
        val neighbor = text(fixture.video.title)
        list.performScrollToNode(hasText(fixture.video.title))
        val viewportBottom = list.bounds().bottom
        val neighborBounds = neighbor.bounds()
        val visibleHeight = viewportBottom - neighborBounds.top
        // Whole pixels: the list keeps half a pixel aside and may apply it at its next layout.
        list.scrollBy(
            with(compose.density) { round((neighborBounds.height / 2 - visibleHeight).toPx()) },
        )
        val before = neighbor.displayedBounds()
        assertTrue(before.top < viewportBottom && before.bottom > viewportBottom)
        backToArtifacts()
        neighbor.assertIsFocused()
        assertEquals(before, neighbor.bounds())
        opened.assertDoesNotExist()
        neighbor.press(Key.DirectionUp)
        text(fixture.slides.title).assertIsFocused().press(Key.DirectionDown)
        assertTrue(neighbor.assertIsFocused().bounds().bottom <= viewportBottom)
    }

    private fun verifyReturnAfterImageRemoval(
        recreateActivity: Boolean = false,
        removeAll: Boolean = false,
    ) {

        val fixture = installAndOpen(HUB)
        val query = search("launch")
        val opened = awaitAnyMatch(hasText(fixture.image.title))
        opened.focus()
        fun openImage() {
            opened.press(Key.Enter)
            waitTag("artifact_image_toolbar")
        }
        openImage()
        backToArtifacts()
        opened.assertIsFocused()
        openImage()
        fixture.removedCatalogIds =
            if (removeAll) fixture.allItems.map { it.id }.toSet() else setOf(fixture.image.id)
        if (recreateActivity) {
            recreate()
            waitTag("artifact_image_toolbar")
        } else resumeArtifactRoute()
        awaitRemovedFromCatalog(fixture.image.id, ArtifactQuery(keyword = "launch"))
        backToArtifacts()
        query.assertTextContains("launch").assertIsNotFocused()
        opened.assertDoesNotExist()
        val target =
            (if (removeAll) hasTestTag("search_type_Artifacts")
            else hasText(fixture.slides.title)) and isFocused()
        awaitMatch(target).assertIsDisplayed().apply {
            if (!removeAll) assertHeightIsAtLeast(72.dp)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun refreshedCatalogReplacesTheThumbnailWithoutMovingTheRow() {
        val fixture = ArtifactApiFixture(app.fixture)
        val original = Color.rgb(220, 190, 164)
        val replacement = Color.BLUE
        val requestGate = LatchGate()
        fixture.imageResponse = {
            requestGate.hold(10)
            MockResponse().setBody(Buffer().write(fixture.sampleImage(replacement)))
        }
        installAndOpen(HUB, fixture, awaitItem = { it.image.title })
        val row = node(row(fixture.image.title))
        val bounds = row.bounds()
        fun thumbnailColor(): Int {
            val image = row.pixels()
            return with(compose.density) { image[36.dp.roundToPx(), 36.dp.roundToPx()].toArgb() }
        }
        releaseLatches(requestGate.release) {
            compose.waitUntil(5_000) { thumbnailColor() == original }
            val replacementUrl = app.fixture.server.url("/artifact-bytes/image-preview").toString()
            fixture.imageThumbnailUrl = replacementUrl
            resumeArtifactRoute()
            waitMainIdle("replacement thumbnail in refreshed catalog", 5_000) {
                catalogItems()?.firstOrNull { it.id == fixture.image.id }?.thumbnail ==
                    replacementUrl
            }
            awaitLatch(requestGate.started, "replacement thumbnail request", 5_000)
            val fallback = thumbnailColor()
            assertTrue(fallback != original && fallback != replacement)
            assertEquals(bounds, row.bounds())
            requestGate.release.countDown()
            compose.waitUntil(5_000) { thumbnailColor() == replacement }
            assertEquals(bounds, row.bounds())
            fixture.imageThumbnailUrl = null
            resumeArtifactRoute()
            compose.waitUntil(5_000) { thumbnailColor() == fallback }
            assertEquals(bounds, row.bounds())
        }
    }

    @Test
    fun uncachedFiltersStartTheirOwnSkeletonDelay() {
        val release = CountDownLatch(1)
        installAndOpen { removedCatalogIds = setOf(slides.id) }
        holdPath("/api/artifacts/catalog", release)
        val skeletons = compose.onAllNodes(hasTestTag("artifact_row_skeleton"))
        tag("workspace_search_entry").performClick()
        val artifacts = tag("search_type_Artifacts").performScrollTo()
        manualClock(release) {
            artifacts.performClick()
            advanceFrame()
            advanceAndExpect(144) { assertFalse(hasSkeletons()) }
            fun pickFilter(label: String) {
                tag("artifact_type_filter").performClick()
                advanceFrame()
                node(hasText(label) and hasAnyAncestor(isPopup())).performClick()
                advanceFrame()
            }
            pickFilter("Images")
            advanceAndExpect(144) { assertFalse(hasSkeletons()) }
            advanceAndExpect(144) { assertTrue(hasSkeletons()) }
            val search = tag("chat_search_bar").bounds()
            val placeholder = skeletons[0].bounds()
            assertEquals(16.dp, placeholder.left)
            assertEquals(search.right, placeholder.right)
            pickFilter("Presentations")
            assertFalse(hasSkeletons())
            advanceAndExpect(288) { assertTrue(hasSkeletons()) }
        }
        awaitText("No artifacts of this type")
        assertFalse(hasSkeletons())
    }

    @Test
    @Config(fontScale = 2f, qualifiers = "en-rUS-w720dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun catalogSkeletonReservesRoomForLargeText() {
        val releaseCatalog = CountDownLatch(1)
        val fixture = installFixture { beforeCatalog = { releaseCatalog.waitOrFail() } }
        releaseLatches(releaseCatalog) {
            compose.activityRule.scenario.onActivity {
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            app.responseGate.signalAndAwait { awaitText(fixture.sourceTitle) }
            openArtifactsHub()
            compose.waitUntil(5_000) { hasSkeletons() }
            val first = compose.onAllNodes(hasTestTag("artifact_row_skeleton"))[0].displayedBounds()
            assertTrue("Large-font skeleton height was ${first.height}", first.height > 80.dp)
            val slot =
                compose
                    .onAllNodesWithTag("artifact_row_trailing", useUnmergedTree = true)[0]
                    .displayedBounds()
            val actions =
                hasContentDescription("Artifact actions") and
                    hasAnyAncestor(hasTestTag("artifact_list"))
            compose.onAllNodes(actions).assertCountEquals(0)
            releaseCatalog.signalAndAwait { awaitText(fixture.checklist.title) }
            assertFalse(hasSkeletons())
            val loaded = compose.onAllNodes(hasTestTag("artifact_row"))[0].displayedBounds()
            assertEquals(first.left, loaded.left)
            assertEquals(first.top.value, loaded.top.value, 1f)
            assertEquals(slot.cx, compose.onAllNodes(actions)[0].displayedBounds().cx, 1f)
        }
    }

    @Test
    fun firstCatalogReadRespectsRetryAfterAndReportsExhaustedRetries() {
        val release = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        val attempts = CopyOnWriteArrayList<Long>()
        val fixture = installAndOpen()
        val respond =
            interceptPath("/api/artifacts/catalog") { _, _ ->
                attempts.add(SystemClock.uptimeMillis())
                when (attempts.size) {
                    1 -> httpStatusResponse(503, "4").also { release.await() }
                    2 -> httpStatusResponse(503).also { releaseRetry.await() }
                    else -> httpStatusResponse(503)
                }
            }
        val failureText = "Couldn’t load"
        releaseLatches(release, releaseRetry) {
            openArtifactsHub()
            waitMainIdle { attempts.size == 1 && hasSkeletons() }
            text(failureText).assertDoesNotExist()
            release.countDown()
            compose.waitThroughRetries {
                assertTrue(hasSkeletons())
                attempts.size == 2
            }
        }
        compose.waitForRetryError(failureText)
        desc("Search").assertIsDisplayed()
        assertFalse(hasSkeletons())
        assertEquals(3, attempts.size)
        assertTrue(attempts[1] - attempts[0] >= 4_000)
        assertTrue(attempts[2] - attempts[1] >= 3_000)
        val bounds = tag("artifact_read_failure").displayedBounds()
        val label = text(failureText).assertIsDisplayed().assert(politeLiveRegion).bounds()
        assertTrue(abs(((label.left - bounds.left) - (bounds.right - label.right)).value) <= 1f)
        assertTrue(label.top > bounds.top)
        shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.SECONDS)
        assertEquals(3, attempts.size)
        app.fixture.commandResponse = respond
        resumeArtifactRoute()
        awaitText(fixture.summary.title)
    }

    @Test
    fun resourcesIllustrationWaitsForBothRelatedReadsAndClearsWhenARelationArrives() {
        val fixture = installFixture { removedCatalogIds = allItems.map { it.id }.toSet() }
        installSecondChat(fixture.sourceTitle, "Related conversation")
        val communication = CountDownLatch(1)
        val related = AtomicBoolean()
        interceptChatRelations {
            communication.await()
            val items =
                if (related.get())
                    """{"threadId":"$CHAT_IN_PROJECT","title":"Related conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}"""
                else ""
            """{"items":[$items]}""".toJsonResponse()
        }
        val art = tag("content-empty-illustration")
        releaseLatches(communication) {
            app.responseGate.countDown()
            openChatResources(fixture.sourceTitle)
            awaitText("No artifacts yet")
            art.assertDoesNotExist()
        }
        awaitText("No chat resources yet")
        art.assertIsDisplayed()
        related.set(true)
        realtime.invalidate()
        awaitText("Related chats")
        assertShown("Related conversation", "No artifacts yet")
        art.assertDoesNotExist()
    }

    @Test
    fun chatResourcesRestartsItsSkeletonDelayOnlyWhenTheQueuedReadStarts() {
        val releaseFirst = CountDownLatch(1)
        val releaseFollowUp = CountDownLatch(1)
        val reads = AtomicInteger()
        val fixture = installAndOpen()
        interceptPath("/api/artifacts/catalog") { request, respond ->
            if (reads.incrementAndGet() == 1) {
                releaseFirst.waitOrFail()
                httpStatusResponse(400)
            } else {
                releaseFollowUp.waitOrFail()
                respond(request)
            }
        }
        releaseLatches(releaseFirst, releaseFollowUp) {
            openChatResources(fixture.sourceTitle)
            val catalog = chatCatalog
            waitMainIdle(5_000) { reads.get() == 1 }
            manualClock {
                advanceAndExpect(320) { assertTrue(hasSkeletons()) }
                val firstRound = checkNotNull(catalog.value.initialReadRound)
                realtime.invalidate(ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)))
                shadowOf(Looper.getMainLooper()).idle()
                advanceFrame()
                assertSame(firstRound, catalog.value.initialReadRound)
                assertTrue(hasSkeletons())
                assertEquals(1, reads.get())

                releaseFirst.countDown()
                waitMainIdle(5_000) {
                    catalog.value.initialReadRound?.let { it !== firstRound } == true
                }
                advanceFrame()
                assertNull(catalog.value.failedRead)
                assertFalse(hasSkeletons())
                advanceAndExpect(320) { assertTrue(hasSkeletons()) }
            }
        }
        awaitText(fixture.summary.title)
        assertEquals(2, reads.get())
        assertFalse(hasSkeletons())
    }

    @Test
    fun workspaceRefreshFeedbackFollowsTheActiveFilter() {
        val fixture = installAndOpen(HUB, includeVideo = true, awaitItem = { it.summary.title })
        val failRefresh = AtomicBoolean(true)
        failPath("/api/artifacts/catalog", 400, whenFlag = failRefresh, oneShot = true)
        resumeArtifactRoute()
        awaitText(REFRESH_FAILURE)
        assertDisplayed(text(fixture.summary.title), tag("artifact_refresh_feedback"))
        advanceAndExpect(5_500L) { text(REFRESH_FAILURE).assertDoesNotExist() }
        failRefresh.set(true)
        resumeArtifactRoute()
        awaitText(REFRESH_FAILURE)
        selectArtifactFilter("Presentations")
        awaitText(fixture.slides.title)
        assertArtifactFilterSelected("Presentations")
        text(REFRESH_FAILURE).assertDoesNotExist()
    }
}
