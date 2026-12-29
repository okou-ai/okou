package ai.okou.android

import ai.okou.android.designsystem.components.listsandrows.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.ui.test.*
import org.junit.*
import org.junit.Assert.assertEquals
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DirectoryCardAndEntryPageTest : CoreUiActivityFixture() {

    @Test
    fun aLoadingCardKeepsTheRealCardsTextEdge() {
        compose.setOkouContent {
            Column {
                OkouDirectoryCard(title = "GitHub", selected = false, onClick = {}, mark = {}) {
                    Text("Issues and pull requests")
                }
                OkouDirectoryCardSkeleton()
            }
        }

        val title = compose.onNodeWithText("GitHub", useUnmergedTree = true)
        val line =
            compose
                .onAllNodes(hasTestTag("workspace_tool_skeleton_text"), useUnmergedTree = true)
                .onFirst()
        assertEquals(title.bounds().left.value, line.bounds().left.value, 0.5f)
    }
}
