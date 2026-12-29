package ai.okou.android

import ai.okou.android.designsystem.components.listsandrows.OkouSurfaceCard
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.height
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h820dp")
class SettingsModalLayoutTest : CoreUiActivityFixture() {

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun verticalScrollOffset(): Float =
        compose
            .onNode(hasScrollAction())
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun pinnedSheetKeepsScrollOffsetWhenKeyboardTogglesHeaderScrolling() {
        compose.setOkouContent {
            SettingsSheet(
                title = "Details",
                onDismiss = {},
                pinActions = true,
                actions = { Text("Save", Modifier.height(48.dp)) },
            ) {
                repeat(20) { Text("Row ${it + 1}", Modifier.height(40.dp)) }
            }
        }

        text("Row 20").performScrollTo().assertIsDisplayed()
        val previousOffset = verticalScrollOffset()
        assertTrue(previousOffset > 0f)
        val reservedPx = with(compose.density) { 112.dp.roundToPx() }
        compose.dispatchIme(visible = true) { it - reservedPx }
        assertEquals(previousOffset, verticalScrollOffset())
        compose.dispatchIme(visible = false)
        assertEquals(previousOffset, verticalScrollOffset())
    }

    @Test
    fun surfaceCardStacksDetailsBelow312DpEvenOnAWideScreen() {
        var width by mutableStateOf(311.dp)
        compose.setOkouContent {
            OkouSurfaceCard(Modifier.width(width)) {
                SettingsDetailRow("Total", "42")
                SettingsDetailRow("Remaining", "20")
            }
        }
        fun bounds(label: String) = compose.onNodeWithText(label, useUnmergedTree = true).bounds()
        assertTrue(bounds("42").top >= bounds("Total").bottom)
        assertTrue(bounds("Remaining").top >= bounds("42").bottom)
        compose.runOnIdle { width = 312.dp }
        assertEquals(bounds("Total").top, bounds("42").top)
        assertTrue(bounds("Remaining").top >= bounds("42").bottom)
    }
}
