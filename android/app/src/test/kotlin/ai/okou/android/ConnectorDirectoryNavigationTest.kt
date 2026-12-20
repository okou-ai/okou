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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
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
internal class ConnectorDirectoryNavigationTest : MainActivityComposeFixture {
    @get:Rule
    override val compose =
        createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    private val app
        get() = compose.activity.application as ConnectorDirectoryRootApplication

    private val permissionsScreen
        get() = tag("connector-permissions-screen")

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
        waitAnyText("Personal chat")
        desc("Search workspace").performClick()
        tag("chat_search_query").performTextInput("SCHEDULE-OWNER")
        waitAnyText("Google Calendar")
        text("Google Calendar").assertIsDisplayed()
        tag("search_type_Connectors").performScrollTo().performClick()
        waitAnyTag("connector-$CONNECTOR_CALENDAR")
        tag("connector-$CONNECTOR_CALENDAR").assertIsDisplayed()
        text("Connected").assertIsDisplayed()
    }

    @Test
    fun phoneHubConnectorKeepsDetailVisibleWhileExiting() {
        openConnectorsHub()
        val calendar = tag("connector-$CONNECTOR_CALENDAR")
        waitAnyTag("connector-$CONNECTOR_CALENDAR")
        calendar.performClick()
        waitAnyTag("connector-detail")
        waitAnyText("team@example.com")

        compose.runWithManualClock {
            desc("Back").performClick()
            advance(80)
            tag("connector-detail", useUnmergedTree = true).assertExists()
            text("team@example.com", useUnmergedTree = true).assertExists()
            advance(250)
        }
        tag("connector-detail").assertDoesNotExist()
        waitAnyTag("connector-$CONNECTOR_CALENDAR")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h900dp")
    fun cleanDirectoryPermissionsMovesOnlyTheDetailPaneAndRestoresRowFocus() =
        withTouchModeDisabled {
            val row = directoryPermissionRow()
            row.performSemanticsAction(SemanticsActions.RequestFocus)
            row.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            waitAnyText("Apply")
            val directory = tag("connector-directory")
            val bounds = directory.getUnclippedBoundsInRoot()

            val back = PredictiveBackGesture(compose)
            back.assertSlides(permissionsScreen)
            tag("connector-detail", useUnmergedTree = true).assertExists()
            tag("connector-detail").assertDoesNotExist()
            assertEquals(bounds, directory.getUnclippedBoundsInRoot())
            back.commit()
            row.assertIsDisplayed().assertIsFocused()
            assertEquals(bounds, directory.getUnclippedBoundsInRoot())

            row.performClick()
            waitAnyText("Apply")
            permissionsBack().performClick()
            text("Accounts").assertIsDisplayed()
            tag("connector-$CONNECTOR_CALENDAR").assertIsDisplayed()
        }

    @Test
    fun readOnlyDirectoryPermissionsPreviewsTheService() {
        directoryPermissionRow("gmail").performClick()
        waitAnyText("Connect an account to edit these permissions.")
        val back = PredictiveBackGesture(compose)
        back.assertSlides(permissionsScreen)
        back.commit()
        text("Permissions").assertIsDisplayed()
        permissionsScreen.assertDoesNotExist()
    }

    @Test
    fun phoneDirectoryPermissionsGuardsPredictiveBackWithEditsAndDuringSaving() {
        directoryPermissionRow().performClick()
        waitAnyText("Apply")
        text("读取日历与日程").performClick()
        text("Allow for 1 hour").performClick()
        val apply = text("Apply").assertIsEnabled()
        val back = PredictiveBackGesture(compose)
        val bounds = permissionsScreen.getUnclippedBoundsInRoot()
        val discard = text("Discard unsaved changes?")
        back.start()
        assertEquals(bounds, permissionsScreen.getUnclippedBoundsInRoot())
        discard.assertDoesNotExist()
        back.commit()
        discard.assertIsDisplayed()
        node(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()

        val gate = CountDownLatch(1)
        app.connectors.firewallWriteGate = gate
        releaseLatches(gate) {
            apply.performClick()
            compose.waitUntil(5_000) { app.connectors.firewallWriteStarted.count == 0L }
            permissionsBack().assertIsNotEnabled()
            back.start()
            assertEquals(bounds, permissionsScreen.getUnclippedBoundsInRoot())
            back.commit()
            permissionsScreen.assertIsDisplayed()
            discard.assertDoesNotExist()
        }
    }

    private fun openConnectorsHub() {
        waitAnyTag("workspace_search_entry")
        tag("workspace_search_entry").performClick()
        tag("search_type_Connectors").performScrollTo().performClick()
    }

    private fun permissionsBack() =
        node(
            hasContentDescription("Back") and
                hasAnyAncestor(hasTestTag("connector-permissions-screen")),
        )

    private fun directoryPermissionRow(
        slug: String = CONNECTOR_CALENDAR,
    ): SemanticsNodeInteraction {
        openConnectorsHub()
        val entry = "connector-$slug"
        waitAnyTag(entry)
        tag(entry).performClick()
        waitAnyText("Permissions")
        return text("Permissions").performScrollTo()
    }

    private fun waitAnyTag(name: String) = waitAny(hasTestTag(name))

    private fun waitAnyText(label: String) = waitAny(hasText(label))
}
