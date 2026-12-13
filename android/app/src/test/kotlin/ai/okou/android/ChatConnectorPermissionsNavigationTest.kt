package ai.okou.android

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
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
    private val permissionsScreen
        get() = compose.onNodeWithTag("connector-permissions-screen")

    @Test
    fun cleanDirectPermissionsDelegatesPredictiveBackAndRestoresTheServiceRow() {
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

            waitTag("connector-permissions-screen")
            waitText("Apply")
            permissions.assertDoesNotExist()
            val bounds = permissionsScreen.getUnclippedBoundsInRoot()
            val back = PredictiveBackGesture(compose)
            back.assertShrinks(permissionsScreen)
            back.cancel()
            assertEquals(bounds, permissionsScreen.getUnclippedBoundsInRoot())
            back.assertShrinks(permissionsScreen)
            instrumentation.setInTouchMode(false)
            back.commit()

            compose.waitUntilAtLeastOneExists(
                hasTestTag("chat-connector-permissions") and isFocused(),
                5_000,
            )
            permissions.assertIsDisplayed().assertIsFocused()
            compose.onNodeWithTag(repairTag).assertExists()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun readOnlyDirectPermissionsDelegatesPredictiveBackToChatOptions() {
        openNewChat()
        openPicker()
        app.connectors.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
        app.connectors.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        compose.onNodeWithTag("chat-connector-permissions").performScrollTo().performClick()
        waitText("Connect an account to edit these permissions.")

        val back = PredictiveBackGesture(compose)
        back.assertShrinks(permissionsScreen)
        back.commit()
        waitTag("connector-sheet")
        permissionsScreen.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h900dp")
    fun cleanDirectoryPermissionsMovesOnlyTheDetailPaneAndRestoresRowFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            val row = directoryPermissionRow()
            instrumentation.setInTouchMode(false)
            row.performSemanticsAction(SemanticsActions.RequestFocus)
            row.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            waitText("Apply")
            val directory = compose.onNodeWithTag("connector-directory")
            val bounds = directory.getUnclippedBoundsInRoot()

            val back = PredictiveBackGesture(compose)
            back.assertShrinks(permissionsScreen)
            compose.onNodeWithTag("connector-detail", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("connector-detail").assertDoesNotExist()
            assertEquals(bounds, directory.getUnclippedBoundsInRoot())
            back.commit()
            row.assertIsDisplayed().assertIsFocused()
            assertEquals(bounds, directory.getUnclippedBoundsInRoot())
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun readOnlyDirectoryPermissionsPreviewsTheService() {
        directoryPermissionRow("gmail").performClick()
        waitText("Connect an account to edit these permissions.")
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(permissionsScreen)
        back.commit()
        compose.onNodeWithText("Permissions").assertIsDisplayed()
        permissionsScreen.assertDoesNotExist()
    }

    @Test
    fun directPermissionsGuardsPredictiveBackWithEditsAndDuringSaving() {
        openNewChat()
        openPicker()
        compose.onNodeWithTag("chat-connector-permissions").performScrollTo().performClick()
        assertPermissionBackGuards()
    }

    @Test
    fun phoneDirectoryPermissionsGuardsPredictiveBackWithEditsAndDuringSaving() {
        directoryPermissionRow().performClick()
        assertPermissionBackGuards()
    }

    private fun directoryPermissionRow(
        slug: String = CONNECTOR_CALENDAR,
    ): SemanticsNodeInteraction {
        waitTag("workspace_search_entry")
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
        val entry = "connector-$slug"
        waitTag(entry)
        compose.onNodeWithTag(entry).performClick()
        waitText("Permissions")
        return compose.onNodeWithText("Permissions").performScrollTo()
    }

    private fun assertPermissionBackGuards() {
        waitText("Apply")
        compose.onNodeWithText("读取日历与日程").performClick()
        compose.onNodeWithText("Allow for 1h").performClick()
        val apply = compose.onNodeWithText("Apply").assertIsEnabled()
        val back = PredictiveBackGesture(compose)
        val bounds = permissionsScreen.getUnclippedBoundsInRoot()
        val discard = compose.onNodeWithText("Discard unsaved changes?")
        back.start()
        assertEquals(bounds, permissionsScreen.getUnclippedBoundsInRoot())
        discard.assertDoesNotExist()
        back.commit()
        discard.assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()

        val gate = CountDownLatch(1)
        app.connectors.firewallWriteGate = gate
        try {
            apply.performClick()
            compose.waitUntil(5_000) { app.connectors.firewallWriteStarted.count == 0L }
            val toolbarBack =
                compose.onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasTestTag("connector-permissions-screen")),
                )
            toolbarBack.assertIsNotEnabled()
            back.start()
            assertEquals(bounds, permissionsScreen.getUnclippedBoundsInRoot())
            back.commit()
            permissionsScreen.assertIsDisplayed()
            discard.assertDoesNotExist()
        } finally {
            gate.countDown()
        }
    }
}
