package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.components.listsandrows.*
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.preferences.*
import ai.okou.android.updates.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import coil3.*
import coil3.request.*
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptivePanelAndIconBaselineTest : ActivityComposeFixture() {

    @Test
    fun theHeaderHoldsTheWorkspaceNamesPlaceAndAFailedPhotoLeavesTheInitial() {
        val name = mutableStateOf<String?>(null)
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(httpStatusResponse(404)) }
            server.start()
            val account =
                NativeAccount("user-a", "ada@okou.test", "Ada", server.url("/photo.png").toString())
            compose.setOkouContent {
                Column {
                    Row { WorkspaceHeaderLabel("org-a", name.value, null, 48.dp) }
                    AccountAvatar(account, 48.dp)
                }
            }
            val placeholder = tag("workspace_name_placeholder").displayedBounds()
            assertEquals(112f, (placeholder.right - placeholder.left).value, 1f)
            compose.waitUntil(10_000) {
                compose
                    .onAllNodesWithText("A", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.runOnIdle { name.value = "Beta Workspace" }
            tag("workspace_name_placeholder").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp")
    fun paletteSelectionSheetUsesSingleColumnWhenChoiceRowChromeConstrainsWords() =
        assertPaletteLayout(twoColumns = false)

    @Test
    @Config(qualifiers = "en-rUS-w420dp-h800dp")
    fun paletteSelectionSheetKeepsTwoColumnsWithoutMidWordWrappingWhenUnconstrained() =
        assertPaletteLayout(twoColumns = true)

    private fun assertPaletteLayout(twoColumns: Boolean) {
        compose.setOkouContent {
            PaletteSelectionSheet("Color theme", {}, MemberColorTheme.DEFAULT) {}
        }
        val defaultBounds = text("Default").displayedBounds()
        val goldenBounds = text("Golden hour").displayedBounds()
        val golden = node(isSelectable() and hasText("Golden hour")).pixels()
        assertTrue(
            "Preview the Golden Hour action fill",
            Color(0xFFBB731B).toArgb() in golden.buffer,
        )
        if (twoColumns) {
            assertEquals(defaultBounds.top.value, goldenBounds.top.value, 1f)
            assertTrue(goldenBounds.left > defaultBounds.right)
        } else {
            assertEquals(defaultBounds.left.value, goldenBounds.left.value, 1f)
            assertTrue(goldenBounds.top >= defaultBounds.bottom)
        }
        assertEquals(1, unmergedText("Daydream").textLayoutResult().lineCount)
    }
}
