package ai.okou.android

import ai.okou.android.chat.ComposerJournalStore
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class ConnectorDirectoryRootApplication : TestOkouApplication() {
    internal lateinit var connectors: ConnectorApiFixture
    internal lateinit var chats: ComposerApiFixture

    override fun onCreate() {
        connectors = ConnectorApiFixture()
        chats = ComposerApiFixture()
        connectorService = connectors.service
        chatService = chats.workspace
        composerService = chats.service
        journalStore =
            ComposerJournalStore(
                this,
                noBackupFilesDir.resolve("connector-directory-${UUID.randomUUID()}"),
            )
        super.onCreate()
    }
}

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
            closeAndDrainReadyJobs()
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
        desc("Search").performClick()
        tag("chat_search_query").performTextInput("SCHEDULE-OWNER")
        waitAnyText("Google Calendar")
        assertDisplayed("Google Calendar")
        tag("search_type_Connectors").scrollAndClick()
        waitAnyTag("connector-$CONNECTOR_CALENDAR")
        assertDisplayed(tag("connector-$CONNECTOR_CALENDAR"), text("Connected"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h900dp")
    fun cleanDirectoryPermissionsMovesOnlyTheDetailPaneAndRestoresRowFocus() =
        withTouchMode(false) {
            val row = directoryPermissionRow()
            row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            waitAnyText("Apply")
            val directory = tag("connector-directory")
            val bounds = directory.bounds()

            val back = PredictiveBackGesture(compose)
            back.assertSlides(permissionsScreen)
            unmergedTag("connector-detail").assertExists()
            tag("connector-detail").assertDoesNotExist()
            assertEquals(bounds, directory.bounds())
            back.commit()
            row.assertDisplayedAndFocused()
            assertEquals(bounds, directory.bounds())

            row.clickAndExpect { waitAnyText("Apply") }
            permissionsBack().performClick()
            assertDisplayed(text("Accounts"), tag("connector-$CONNECTOR_CALENDAR"))
        }

    @Test
    fun readOnlyDirectoryPermissionsPreviewsTheService() {
        directoryPermissionRow("gmail").performClick()
        waitAnyText("Connect an account to edit these permissions.")
        val back = PredictiveBackGesture(compose)
        back.assertSlides(permissionsScreen)
        back.commit()
        assertDisplayedWithout(text("Permissions"), permissionsScreen)
    }

    private fun openConnectorsHub() {
        awaitAnyMatch(hasTestTag("workspace_search_entry")).performClick()
        tag("search_type_Connectors").scrollAndClick()
    }

    private fun permissionsBack() =
        node(hasContentDescription("Back") and inTag("connector-permissions-screen"))

    private fun directoryPermissionRow(
        slug: String = CONNECTOR_CALENDAR,
    ): SemanticsNodeInteraction {
        openConnectorsHub()
        val entry = "connector-$slug"
        awaitAnyMatch(hasTestTag(entry)).performClick()
        return awaitAnyMatch(hasText("Permissions")).performScrollTo()
    }

    private fun waitAnyTag(name: String) = waitAny(hasTestTag(name))

    private fun waitAnyText(label: String) = waitAny(hasText(label))
}
