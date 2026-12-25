package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationProjectSubtitleTest : ActivityComposeFixture() {

    @Test
    fun theProjectStandsUnderTheTitleAndGivesWayToTheMenu() {
        var project by mutableStateOf("Okou Android")
        compose.setSystemThemedContent {
            WorkspaceDetailTopBar(
                title = "Chat",
                subtitle = { ConversationProjectSubtitle(project) },
                onBack = {},
                horizontalInset = ConversationPageInset,
                titleGap = OkouSpace.md,
                floatingBack = true,
            ) {
                OkouFloatingIconButton(
                    UiR.drawable.okou_ic_more_vert,
                    "More",
                    onClick = {},
                    Modifier.testTag("more"),
                )
            }
        }
        val title = unmergedText("Chat").bounds()
        val back = desc("Back").bounds()
        val more = tag("more").bounds()
        assertEquals(20.dp, back.left)
        assertEquals(12.dp, title.left - back.right)
        assertEquals(340.dp, more.right)

        val short = unmergedText(project).assertIsDisplayed().assertHasNoClickAction()
        assertEquals(title.left, short.bounds().left)
        assertTrue(short.bounds().top >= title.bottom)

        onIdle { project = "A longer project name than the available toolbar width" }
        val long = unmergedText(project).assertIsDisplayed()
        assertTrue(long.textLayoutResult().isLineEllipsized(0))
        assertTrue(long.bounds().right <= more.left - DetailTitleGap)
    }
}
