package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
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

    private fun verifyReturnAfterImageRemoval(
        recreateActivity: Boolean = false,
        removeAll: Boolean = false,
    ) {
        val fixture = installAndOpen(HUB)
        val query = search("launch")
        val opened = awaitAnyMatch(hasText(fixture.image.title))
        opened.focus().press(Key.Enter)
        waitTag("artifact_image_toolbar")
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
}
