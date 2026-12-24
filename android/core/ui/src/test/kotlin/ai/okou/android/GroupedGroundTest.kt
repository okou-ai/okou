package ai.okou.android

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouColors
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.graphics.Shader as AndroidShader
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Controls and content edges on the grouped ground of Settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GroupedGroundTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun pixels(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    private fun assertColor(expected: Color, actual: Color) {
        assertEquals(expected.red, actual.red, 0.01f)
        assertEquals(expected.green, actual.green, 0.01f)
        assertEquals(expected.blue, actual.blue, 0.01f)
    }

    private fun assertChipsStandOut(dark: Boolean) {
        lateinit var colors: OkouColors
        compose.setContent {
            OkouTheme(dark = dark) {
                colors = LocalOkouColors.current
                Column(Modifier.background(colors.groupedBackground)) {
                    for (selected in listOf(false, true)) {
                        OkouFilterChip(
                            selected = selected,
                            onClick = {},
                            label = { Text("Today") },
                            modifier = Modifier.testTag("chip_$selected"),
                            grouped = true,
                        )
                    }
                }
            }
        }
        val fills =
            listOf(false, true).map { selected ->
                // Inside the fill, left of the label and clear of the edge.
                pixels("chip_$selected").let { it[6, it.height / 2] }
            }
        assertColor(colors.groupedRow, fills[0])
        assertColor(colors.groupedSelected, fills[1])
        for (fill in fills) assertTrue(fill != colors.groupedBackground)
    }

    @Test fun filterChipsStandOutFromTheLightGround() = assertChipsStandOut(dark = false)

    @Test fun filterChipsStandOutFromTheDarkGround() = assertChipsStandOut(dark = true)

    @Test
    fun contentFadesIntoTheGroundOnlyWhereMoreOfItIsHidden() {
        compose.setContent {
            val scroll = rememberScrollState()
            Box(
                Modifier.size(100.dp)
                    .testTag("page")
                    .topScrollEdge(Color.White) { scroll.value }
                    .bottomScrollEdge(Color.White) { scroll.maxValue - scroll.value }
                    .verticalScroll(scroll),
            ) {
                Box(Modifier.fillMaxWidth().height(400.dp).background(Color.Black))
            }
        }
        fun scrollBy(distance: Float) =
            compose.onNodeWithTag("page").performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(0f, distance))
            }
        val resting = pixels("page")
        assertColor(Color.Black, resting[50, 0])
        assertTrue(resting[50, 99].red > 0.9f)

        scrollBy(60f)

        val scrolled = pixels("page")
        assertTrue(scrolled[50, 0].red > 0.9f)
        assertTrue(scrolled[50, 8].red in 0.3f..0.7f)
        assertColor(Color.Black, scrolled[50, 20])
        assertColor(Color.Black, scrolled[50, 80])
        assertTrue(scrolled[50, 91].red in 0.3f..0.7f)

        scrollBy(240f)
        assertColor(Color.Black, pixels("page")[50, 99])
    }

    @Test
    fun rowsPassBehindFloatingBarsAndDissolveThere() {
        compose.setContent {
            val list = rememberLazyListState()
            // A 64 dp bar, 104 dp of rows and a 64 dp composer, with nothing of the bars drawn.
            Column(Modifier.size(100.dp, 232.dp).testTag("page").background(Color.White)) {
                Box(Modifier.size(100.dp, 64.dp))
                LazyColumn(
                    Modifier.size(100.dp, 104.dp)
                        .testTag("rows")
                        .underFloatingBars(
                            { Color.White },
                            title = 24.dp,
                            above = {
                                if (list.firstVisibleItemIndex > 0) Int.MAX_VALUE
                                else list.firstVisibleItemScrollOffset
                            },
                            below = { Int.MAX_VALUE },
                        ),
                    state = list,
                    contentPadding = PaddingValues(vertical = ScrollUnderBar),
                ) {
                    items(20) { Box(Modifier.size(100.dp, 40.dp).background(Color.Black)) }
                }
            }
        }
        val rows = compose.onNodeWithTag("rows")
        val place = rows.getBoundsInRoot()
        assertEquals(64f, place.top.value, 0.5f)
        assertEquals(168f, place.bottom.value, 0.5f)
        // At rest the first row starts under the bar, and nothing veils it.
        assertColor(Color.White, pixels("page")[50, 62])
        assertColor(Color.Black, pixels("page")[50, 66])

        rows.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 100f)) }

        val page = pixels("page")
        assertColor(Color.White, page[50, 36]) // The title's middle.
        assertTrue(page[50, 62].red in 0.4f..0.6f)
        assertColor(Color.Black, page[50, 82])
        assertColor(Color.Black, page[50, 150])
        assertTrue(page[50, 176].red in 0.4f..0.6f)
        assertColor(Color.White, page[50, 202])
    }

    @Test
    fun underFloatingBarsUpdatesAcrossTransitionsGroundChangesAndEdgeToggles() {
        var ground by mutableStateOf(Color.White)
        var title: Dp? by mutableStateOf(24.dp)
        var above by mutableIntStateOf(8)
        var below: Int? by mutableStateOf(8)

        compose.setContent {
            Column(Modifier.size(100.dp, 232.dp).testTag("page").background(ground)) {
                Box(Modifier.size(100.dp, 64.dp))
                Box(
                    Modifier.size(100.dp, 104.dp)
                        .testTag("rows")
                        .underFloatingBars(
                            { ground },
                            title = title,
                            above = { above },
                            below = below?.let { { below ?: 0 } },
                        )
                        .background(Color.Black),
                )
            }
        }

        val mid = pixels("page")
        assertColor(Color.White, mid[50, 36])
        assertColor(Color.White, mid[50, 43])
        assertTrue(mid[50, 58].red in 0.45f..0.65f)
        assertColor(Color.Black, mid[50, 74])
        assertColor(Color.Black, mid[50, 150])
        assertTrue(mid[50, 176].red in 0.22f..0.40f)
        assertTrue(mid[50, 199].red in 0.65f..0.82f)

        compose.runOnIdle { ground = Color.Red }
        val recolored = pixels("page")
        assertColor(Color.Red, recolored[50, 36])
        assertTrue(recolored[50, 58].red in 0.45f..0.65f)
        assertTrue(recolored[50, 58].green < 0.02f)
        assertTrue(recolored[50, 58].blue < 0.02f)
        assertTrue(recolored[50, 199].red in 0.65f..0.82f)
        assertTrue(recolored[50, 199].green < 0.02f)
        assertTrue(recolored[50, 199].blue < 0.02f)

        compose.runOnIdle {
            title = null
            above = 0
            below = 16
        }
        val bottomOnly = pixels("page")
        assertColor(Color.Red, bottomOnly[50, 62])
        assertColor(Color.Black, bottomOnly[50, 66])
        assertColor(Color.Red, bottomOnly[50, 199])
    }

    @Test
    fun scrollEdgeModifiersReuseCachedShadersAcrossScrollResizeAndRecomposition() {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            val edgeShaders = mutableListOf<AndroidShader>()
            val floatingShaders = mutableListOf<AndroidShader>()
            var ground by mutableStateOf(Color.White)
            var offset by mutableIntStateOf(4)
            var height by mutableStateOf(120.dp)
            var recompositionTick by mutableIntStateOf(0)

            compose.setContent {
                val tick = recompositionTick
                Column(Modifier.testTag("root")) {
                    Box(
                        Modifier.size(100.dp, height)
                            .recordDrawnShaders(bitmap, edgeShaders)
                            .topScrollEdge(ground) { offset + tick * 0 }
                            .bottomScrollEdge(ground) { offset + tick * 0 }
                            .background(Color.Black),
                    )
                    Box(
                        Modifier.size(100.dp, height)
                            .recordDrawnShaders(bitmap, floatingShaders)
                            .underFloatingBars(
                                ground = { ground },
                                title = 24.dp,
                                above = { offset + tick * 0 },
                                below = { offset + tick * 0 },
                            )
                            .background(Color.Black),
                    )
                }
            }

            fun captureShaders(
                update: (() -> Unit)? = null,
            ): Pair<List<AndroidShader>, List<AndroidShader>> {
                if (update != null) {
                    compose.waitForIdle()
                    edgeShaders.clear()
                    floatingShaders.clear()
                    compose.runOnIdle(update)
                }
                compose.onNodeWithTag("root").captureToImage()
                assertTrue(edgeShaders.isNotEmpty() && edgeShaders.size % 2 == 0)
                assertTrue(floatingShaders.isNotEmpty() && floatingShaders.size % 4 == 0)
                return edgeShaders.takeLast(2) to floatingShaders.takeLast(4)
            }

            fun assertSameShaders(expected: List<AndroidShader>, actual: List<AndroidShader>) {
                assertEquals(expected.size, actual.size)
                for (i in expected.indices) {
                    assertSame(expected[i], actual[i])
                }
            }

            val (initialEdges, initialFloating) = captureShaders()
            assertEquals(2, initialEdges.size)
            assertNotSame(initialEdges[0], initialEdges[1])
            assertEquals(4, initialFloating.size)
            assertSame(initialFloating[0], initialFloating[1])
            assertSame(initialFloating[2], initialFloating[3])
            assertNotSame(initialFloating[0], initialFloating[2])

            val (midEdges, midFloating) = captureShaders { offset = 8 }
            assertSameShaders(initialEdges, midEdges)
            assertSameShaders(initialFloating, midFloating)

            val (saturatedEdges, saturatedFloating) = captureShaders { offset = 40 }
            assertSameShaders(initialEdges, saturatedEdges)
            assertSameShaders(initialFloating, saturatedFloating)

            val (resizedEdges, resizedFloating) =
                captureShaders {
                    height = 96.dp
                    recompositionTick = 1
                }
            assertSameShaders(initialEdges, resizedEdges)
            assertSameShaders(initialFloating, resizedFloating)

            val (recoloredEdges, recoloredFloating) = captureShaders { ground = Color.Red }
            assertEquals(2, recoloredEdges.size)
            assertNotSame(initialEdges[0], recoloredEdges[0])
            assertNotSame(initialEdges[1], recoloredEdges[1])
            assertEquals(4, recoloredFloating.size)
            assertSame(recoloredFloating[0], recoloredFloating[1])
            assertSame(recoloredFloating[2], recoloredFloating[3])
            assertNotSame(initialFloating[0], recoloredFloating[0])
            assertNotSame(initialFloating[2], recoloredFloating[2])
        } finally {
            bitmap.recycle()
        }
    }

    private fun Modifier.recordDrawnShaders(
        bitmap: Bitmap,
        shaders: MutableList<AndroidShader>,
    ): Modifier = drawWithContent {
        val recording =
            object : AndroidCanvas(bitmap) {
                override fun drawRect(
                    left: Float,
                    top: Float,
                    right: Float,
                    bottom: Float,
                    paint: AndroidPaint,
                ) {
                    paint.shader?.let(shaders::add)
                    super.drawRect(left, top, right, bottom, paint)
                }
            }
        val previous = drawContext.canvas
        drawContext.canvas = Canvas(recording)
        try {
            drawContent()
        } finally {
            drawContext.canvas = previous
        }
    }
}
