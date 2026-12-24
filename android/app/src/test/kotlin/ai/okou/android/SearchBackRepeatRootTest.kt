package ai.okou.android

import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.width
import kotlin.math.abs
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SearchBackRepeatRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun r0PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r1PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r2PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r3PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r4PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r5PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r6PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r7PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r8PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r9PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r10PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r11PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r12PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r13PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r14PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r15PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r16PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r17PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r18PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun r19PhoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
        val titleBounds = text("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("personal")
        awaitAnyMatch(hasText("Personal chat")).performClick()
        tag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.bounds()
        back.drag()
        val dragging = query.bounds()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        val shownInk = titleYs.flatMap { y -> titleXs.map { x -> preview[x, y].luminance() } }
        assertEquals("Home chat title faded or gone", titleInk, shownInk.min(), 0.12f)
        fun rows(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.height)
                .filter { y ->
                    (56 until 160).any { x -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        fun columns(map: androidx.compose.ui.graphics.PixelMap) =
            (0 until map.width)
                .filter { x ->
                    titleYs.any { y -> map[x, y].luminance() < 0.3f }
                }
                .let { all -> all.filter { it - 1 !in all } }
        assertEquals(
            "Home chat title during the drag; ink=$inkX,$inkY title=$titleBounds " +
                "rows ${rows(home)} to ${rows(preview)}, columns ${columns(home)} to ${columns(preview)}",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        // Rows pass behind the header on the page's own ground, whichever that is by now.
        val betweenControls = 230
        val page = preview[betweenControls, titleYs.last]
        assertEquals(
            "Header rows off the page's ground",
            emptyList<Int>(),
            (0 until 64).filter { y -> preview[betweenControls, y] != page },
        )
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.bounds())
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    private fun startOnList() {
        app.responseGate.countDown()
        awaitText("Personal chat")
    }

    private fun startBack(): PredictiveBackGesture {
        startOnList()
        return PredictiveBackGesture(compose)
    }

    private fun PredictiveBackGesture.drag() = start(progress = 0.62f)

    private fun PredictiveBackGesture.dragCommit() {
        drag()
        commit()
    }

    private fun setPeerHistory(content: String) {
        app.fixture.setChatHistory(
            replyEventWire(text = content, thread = CHAT_IN_PROJECT),
            thread = CHAT_IN_PROJECT,
        )
    }

    private fun openLinkedPeerChat(
        linkLabel: String = "Project update",
        peerContent: String = "Peer transcript",
        expectedPeerText: String = peerContent,
        expectedPartial: Boolean = false,
    ) {
        app.fixture.historyReply = "[$linkLabel](/chats/$CHAT_IN_PROJECT)"
        setPeerHistory(peerContent)
        app.responseGate.countDown()
        awaitAnyMatch(hasText("Personal chat")).performClick()
        awaitText(linkLabel, partial = true)
        partialText(linkLabel).performFirstLinkClick()
        awaitText(expectedPeerText, partial = expectedPartial)
    }

    private fun installArtifactToPeerFixture(
        inlineHistory: Boolean = false,
        recordPath: (String) -> Unit = {},
    ): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture).also { it.install() }
        installSourceAndPeerThreads(fixture.sourceTitle)
        if (inlineHistory) fixture.installInlineHistory()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            if (path != null) recordPath(path)
            if (path == "/artifact-bytes/summary") {
                MockResponse().setBody("[Peer chat](/chats/$CHAT_IN_PROJECT)")
            } else respond(request)
        }
        setPeerHistory("Peer transcript")
        return fixture
    }

    private fun PredictiveBackGesture.previewReadOnlyUnderlay(
        conversation: SemanticsNodeInteraction,
        label: String,
    ): SemanticsNodeInteraction {
        val underlay = text(label, substring = true, useUnmergedTree = true)
        assertSlides(conversation)
        underlay.assertExists()
        partialText(label).assertDoesNotExist()
        return underlay
    }

    private fun installSourceAndPeerThreads(sourceTitle: String) {
        val fallback = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                jsonResponse(
                    """{"events":[${chatEventWire(title = sourceTitle)},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, extra = ",\"projectId\":\"$CHAT_PROJECT\"", title = "Project chat")}],"hasMore":false}""",
                )
            } else fallback(request)
        }
    }
}
