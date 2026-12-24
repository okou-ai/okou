package ai.okou.android

import ai.okou.android.designsystem.components.listsandrows.OkouDirectoryCard
import ai.okou.android.designsystem.components.listsandrows.OkouDirectoryCardSkeleton
import ai.okou.android.designsystem.components.selectionandinput.OkouTimePickerDialog
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DirectoryCardAndEntryPageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aLoadingCardKeepsTheRealCardsTextEdge() {
        compose.setOkouContent {
            Column {
                OkouDirectoryCard(
                    title = "GitHub",
                    selected = false,
                    onClick = {},
                    mark = {},
                ) {
                    Text("Issues and pull requests")
                }
                OkouDirectoryCardSkeleton()
            }
        }

        val title = compose.onNodeWithText("GitHub", useUnmergedTree = true)
        val line =
            compose
                .onAllNodes(
                    hasTestTag("workspace_tool_skeleton_text"),
                    useUnmergedTree = true,
                )
                .onFirst()
        assertEquals(
            title.getUnclippedBoundsInRoot().left.value,
            line.getUnclippedBoundsInRoot().left.value,
            0.5f,
        )
    }

    @Test
    fun anEntryPagesBrandAndReadingStayWhereTheyAreWhenMoreArrives() {
        val more = mutableStateOf(false)
        compose.setOkouContent {
            EntryPage(footer = { Box(Modifier.testTag("footer").height(52.dp)) }) {
                EntryHeading("Update Okou to continue", "This version is no longer supported.")
                if (more.value) Text("The download didn’t finish.")
            }
        }

        val brand = compose.onNodeWithContentDescription("Okou").assertIsDisplayed()
        val heading = compose.onNodeWithText("Update Okou to continue")
        val footer = compose.onNodeWithTag("footer")
        val before = listOf(brand, heading, footer).map { it.getUnclippedBoundsInRoot() }
        assertEquals(24f, before[0].left.value, 0.5f)
        assertEquals(before[0].left.value, before[1].left.value, 0.5f)

        compose.runOnIdle { more.value = true }
        compose.onNodeWithText("The download didn’t finish.").assertIsDisplayed()
        assertEquals(before, listOf(brand, heading, footer).map { it.getUnclippedBoundsInRoot() })
    }

    @Test
    fun aTypedTimeIsPickedOnlyWhileItIsValid() {
        var picked: Pair<Int, Int>? = null
        compose.setOkouContent {
            OkouTimePickerDialog(
                title = "Time",
                hour = 9,
                minute = 0,
                onDismiss = {},
                onPick = { hour, minute -> picked = hour to minute },
            )
        }

        val inputs = compose.onAllNodes(hasSetTextAction())
        val select = compose.onNodeWithText("Select")
        inputs[1].performTextReplacement("75")
        select.assertIsNotEnabled()
        inputs[1].performTextReplacement("30")
        select.assertIsEnabled().performClick()
        assertEquals(9 to 30, picked)
    }
}
