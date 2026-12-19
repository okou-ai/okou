package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import android.os.Looper
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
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
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class ConnectorDirectoryRootApplication : TestOkouApplication() {
    internal lateinit var connectors: ConnectorApiFixture
    internal lateinit var chats: ComposerApiFixture

    override fun onCreate() {
        connectors = ConnectorApiFixture()
        chats = ComposerApiFixture()
        connectorService = connectors.service
        chatService = chats.service
        composerService = chats.service
        journalStore =
            ComposerJournalStore(
                this,
                noBackupFilesDir.resolve("connector-directory-${UUID.randomUUID()}"),
            )
        super.onCreate()
    }
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h892dp",
    application = ConnectorDirectoryRootApplication::class,
)
class ConnectorDirectoryNavigationTest {
    @get:Rule
    val compose =
        createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    private val app
        get() = compose.activity.application as ConnectorDirectoryRootApplication

    private val permissionsScreen
        get() = compose.onNodeWithTag("connector-permissions-screen")

    @After
    fun close() {
        val application = app
        application.connectors.overviewReplyGate?.countDown()
        try {
            val jobs = compose.runOnIdle {
                ViewModelProvider(compose.activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.let {
                        listOfNotNull(
                            it.chats.viewModelScope.coroutineContext[Job],
                            it.composer.viewModelScope.coroutineContext[Job],
                            it.connectors?.viewModelScope?.coroutineContext?.get(Job),
                        )
                    }
                    .orEmpty()
            }
            compose.activityRule.scenario.close()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                jobs.all { it.isCompleted }
            }
        } finally {
            application.connectors.use {
                application.chats.use {
                    runBlocking { checkNotNull(application.journalStore).close() }
                }
            }
        }
    }

    @Test
    fun accountUsernameFindsAConnectedServiceInAllAndConnectorsWhenEmailIsPresent() {
        waitText("Personal chat")
        compose.onNodeWithContentDescription("Search workspace").performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("SCHEDULE-OWNER")
        waitText("Google Calendar")
        compose.onNodeWithText("Google Calendar").assertIsDisplayed()
        compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
        waitTag("connector-$CONNECTOR_CALENDAR")
        compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR").assertIsDisplayed()
        compose.onNodeWithText("Connected").assertIsDisplayed()
    }

    @Test
    fun phoneHubConnectorKeepsDetailVisibleWhileExiting() {
        waitTag("workspace_search_entry")
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
        val calendar = compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR")
        waitTag("connector-$CONNECTOR_CALENDAR")
        calendar.performClick()
        waitTag("connector-detail")
        waitText("team@example.com")

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Back").performClick()
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithTag("connector-detail", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("team@example.com", useUnmergedTree = true).assertExists()
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("connector-detail").assertDoesNotExist()
        waitTag("connector-$CONNECTOR_CALENDAR")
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
            back.assertSlides(permissionsScreen)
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
        back.assertSlides(permissionsScreen)
        back.commit()
        compose.onNodeWithText("Permissions").assertIsDisplayed()
        permissionsScreen.assertDoesNotExist()
    }

    @Test
    fun phoneDirectoryPermissionsGuardsPredictiveBackWithEditsAndDuringSaving() {
        directoryPermissionRow().performClick()
        waitText("Apply")
        compose.onNodeWithText("读取日历与日程").performClick()
        compose.onNodeWithText("Allow for 1 hour").performClick()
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

    private fun waitTag(tag: String) =
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }

    private fun waitText(label: String) =
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
}
