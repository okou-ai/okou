package ai.okou.android

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h892dp",
    application = ChatConnectorRootApplication::class,
)
class ChatConnectorPermissionsNavigationTest : ChatConnectorOptionsTestFixture() {
    @Test
    fun permissionsOpensFullWindowAndBackRestoresTheServiceRow() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            openNewChat()
            openPicker()
            val permissions = compose.onNodeWithTag("chat-connector-permissions")
            permissions.performScrollTo()
            instrumentation.setInTouchMode(false)
            permissions.performSemanticsAction(SemanticsActions.RequestFocus)
            permissions.assertIsFocused().performKeyInput { pressKey(Key.Enter) }

            val screen = hasTestTag("connector-permissions-screen")
            waitTag("connector-permissions-screen")
            waitText("Apply")
            permissions.assertDoesNotExist()
            compose
                .onNode(hasAnyAncestor(screen) and hasContentDescription("Back"))
                .performSemanticsAction(SemanticsActions.OnClick)

            waitTag("chat-connector-permissions")
            permissions.assertIsDisplayed().assertIsFocused()
            compose.onNodeWithTag(repairTag).assertExists()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
