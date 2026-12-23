package ai.okou.android.chat

import ai.okou.android.DetailTitleGap
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.textLayoutResult
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationProjectSubtitleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theProjectStandsUnderTheTitleAndGivesWayToTheMenu() {
        var project by mutableStateOf("Okou Android")
        compose.setContent {
            OkouTheme {
                WorkspaceDetailTopBar(
                    title = "Chat",
                    subtitle = { ConversationProjectSubtitle(project) },
                    onBack = {},
                    horizontalInset = ConversationPageInset,
                    titleGap = OkouSpace.md,
                    floatingBack = true,
                    actions = {
                        OkouFloatingIconButton(
                            UiR.drawable.okou_ic_more_vert,
                            "More",
                            onClick = {},
                            Modifier.testTag("more"),
                        )
                    },
                )
            }
        }
        val title = text("Chat").getUnclippedBoundsInRoot()
        val back = compose.onNodeWithContentDescription("Back").getUnclippedBoundsInRoot()
        val more = compose.onNodeWithTag("more").getUnclippedBoundsInRoot()
        assertEquals(20.dp, back.left)
        assertEquals(12.dp, title.left - back.right)
        assertEquals(340.dp, more.right)

        val short = text(project).assertIsDisplayed().assertHasNoClickAction()
        assertEquals(title.left, short.getUnclippedBoundsInRoot().left)
        assertTrue(short.getUnclippedBoundsInRoot().top >= title.bottom)

        compose.runOnIdle { project = "A longer project name than the available toolbar width" }
        val long = text(project).assertIsDisplayed()
        assertTrue(long.textLayoutResult().isLineEllipsized(0))
        assertTrue(long.getUnclippedBoundsInRoot().right <= more.left - DetailTitleGap)
    }

    private fun text(value: String) = compose.onNodeWithText(value, useUnmergedTree = true)
}
