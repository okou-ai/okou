package ai.okou.android

import ai.okou.android.designsystem.foundations.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

/** Controls and content edges on the grouped ground of Settings. */
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GroupedGroundTest : CoreUiActivityFixture() {

    private fun pixels(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    private fun assertColor(expected: Color, actual: Color) {
        assertEquals(expected.red, actual.red, 0.01f)
        assertEquals(expected.green, actual.green, 0.01f)
        assertEquals(expected.blue, actual.blue, 0.01f)
    }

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
}
