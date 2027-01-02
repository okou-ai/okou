@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.inTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.CountDownLatch
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private const val CAL_TAG = "connector-$CONNECTOR_CALENDAR"
private const val GMAIL_TAG = "connector-gmail"
private const val SEARCH_TAG = "chat_search_query"
private const val SHEET_TAG = "connector-sheet"

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorAccountFlowTest : ActivityComposeFixture() {

    private val onSheet = inTag(SHEET_TAG)

    private fun sheet(label: String) = node(hasText(label) and onSheet)

    private fun policyNode(label: String) = node(hasText("Access policy") and hasText(label))

    private fun click(vararg labels: String) = labels.forEach { text(it).performClick() }

    private fun enabled(vararg labels: String) = labels.forEach { text(it).assertIsEnabled() }

    private fun disabled(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertIsNotEnabled()
    }

    private fun sheetShown(vararg labels: String) = labels.forEach { sheet(it).assertIsDisplayed() }

    private fun back(): Unit = clickBack()

    private fun awaitNode(m: SemanticsMatcher) = compose.waitUntilAtLeastOneExists(m, 10_000)

    private fun withLatch(attach: (CountDownLatch) -> Unit, block: (CountDownLatch) -> Unit) {
        val latch = CountDownLatch(1)
        attach(latch)
        releaseLatches(latch) { block(latch) }
    }

    private fun reenter(state: Lifecycle.State, between: () -> Unit = {}) {
        compose.activityRule.scenario.moveToState(state)
        between()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    @Test
    fun firstAccountReadFailureAnnouncesTheErrorAndKeepsBack() = withDirectory { fixture, _ ->
        compose.waitText("Gmail")
        fixture.denyAccountReads = true
        tag(GMAIL_TAG).performClick()
        compose
            .awaitNode(hasText("Couldn’t load accounts."))
            .assertWidthIsAtLeast(300.dp)
            .assert(politeLiveRegion)
        back()
        tag(GMAIL_TAG).assertIsDisplayed()
    }

    @Test
    fun firstPermissionReadFailureAnnouncesTheErrorAndKeepsBack() = withDirectory { fixture, _ ->
        compose.waitText("Gmail")
        tag(GMAIL_TAG).clickAndExpect { compose.waitText("Permissions") }
        fixture.denyPermissionReads = true
        click("Permissions")
        compose
            .awaitNode(hasText("Couldn’t load permissions."))
            .assertWidthIsAtLeast(300.dp)
            .assert(politeLiveRegion)
        back()
        assertDisplayed("Permissions")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun accountPanelUsesTheSharedWideWidth() = withCalendar { _, _ ->
        click("工作日历")
        tag(SHEET_TAG).assertIsDisplayed().assertWidthIsEqualTo(460.dp)
        policyNode("Allow always").assertIsDisplayed()
    }

    @Test
    @KeyboardInput
    fun reauthorizationKeepsTheSelectedAccountFromLoadingThroughReturn() {
        withDirectory(awaitCalendar = true) { fixture, _ ->
            val updatePermissions = sheet("Update permissions")
            withLatch({ fixture.detailReplyGate = it }) {
                tag(CAL_TAG).performClick()
                compose.waitText("Permission update required")
                tag("connector-account-$CONNECTOR_CALENDAR_SECONDARY").performClick()
                updatePermissions.performClick()
                assertDisplayed("Update permissions · Google Calendar")
                sheetShown("协作日历")
                enabled("Cancel")
                assertMissing("Continue to provider")
            }
            compose.waitText("+ calendar.events")
            sheetShown("− calendar.readonly")
            assertTrue(fixture.oauthStartNativeAuthorizations.isEmpty())
            click("Cancel")
            updatePermissions.assertIsEnabled().assertFocusedWhenDialogGainsFocus()
            updatePermissions.performClick()
            compose.waitText("+ calendar.events")
            click("Continue to provider")
            compose.waitText("Check authorization")
            val cancelBounds = text("Cancel").bounds()
            val reopen = text("Open provider page")
            val reopenBounds = reopen.bounds()
            val check = text("Check authorization")
            val checkBounds = check.bounds()
            assertAllTrue(reopenBounds.top >= cancelBounds.top, checkBounds.top >= reopenBounds.top)
            reopen.assertIsEnabled().clickAndExpect { check.assertIsEnabled() }
            fixture.reauthorizeCalendar()
            withLatch({ fixture.oauthCompletionReplyGate = it }) { releaseReceipt ->
                withLatch({ fixture.calendarReadbackReplyGate = it }) {
                    check.performClick()
                    val checking = compose.awaitNode(hasText("Checking…"))
                    disabled(checking, reopen, text("Cancel"))
                    assertEquals(checkBounds, checking.bounds())
                    assertMissing("Checking account…")
                    sheetShown("协作日历")
                    releaseReceipt.countDown()
                    waitIdle { fixture.calendarReadbackStarted.count == 0L }
                    disabled(reopen, checking)
                    assertEquals(checkBounds, checking.bounds())
                    sheetShown("协作日历")
                }
            }
            compose.waitText("Rename")
            sheetShown("协作日历", "team@example.com", "Rename")
            sheet("Reconnect").assertIsDisplayed().assertFocusedWhenDialogGainsFocus()
            assertMissing("Permission update required")
        }
    }

    @Test
    fun deniedMethodsKeepTheAuthorizationPanelAndReturnToTheAccount() =
        withDirectory(awaitCalendar = true) { fixture, _ ->
            fixture.denyCatalogDetail = true
            tag(CAL_TAG).clickAndExpect { compose.waitText("Permission update required") }
            click("协作日历", "Update permissions")
            assertDisplayed("Update permissions · Google Calendar")
            sheet("Couldn’t load connectors.").assertIsDisplayed().assert(politeLiveRegion)
            assertMissing("Continue to provider")
            click("Cancel")
            enabled("Update permissions")
        }

    @Test
    fun removingTheTargetAccountDoesNotTurnReauthorizationIntoAdd() = withCalendar { fixture, _ ->
        click("协作日历", "Update permissions")
        compose.waitText("+ calendar.events")
        enabled("Continue to provider")
        fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        reenter(Lifecycle.State.STARTED)
        compose.waitText("This account is no longer available.")
        assertMissing("Continue to provider")
        click("Close")
        text("工作日历").assertExists()
    }

    @Test
    fun removingTheAccountWhileRenamingLeavesADismissibleExplanation() =
        withCalendar { fixture, _ ->
            click("工作日历", "Rename")
            assertDisplayed("Rename account")
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            reenter(Lifecycle.State.STARTED)
            compose.waitText("This account is no longer available.")
            assertMissing("Rename account")
            click("Close")
            assertDisplayed("协作日历")
        }

    @Test
    fun removingAnAccountDoesNotCarryItsDisconnectConfirmationToAnotherAccount() =
        withCalendar { fixture, _ ->
            val confirmation = "Disconnect account?"
            click("工作日历", "Disconnect account")
            assertDisplayed(confirmation)
            reenter(Lifecycle.State.CREATED) { fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY) }
            compose.waitText("This account is no longer available.")
            click("Close", "协作日历")
            assertMissing(confirmation)
            // The overview can remove the old account before details confirm the remaining one.
            awaitNode(hasText("Update permissions") and isEnabled())
            enabled("Update permissions")
            assertMissing(confirmation)
        }

    private fun withCalendar(exercise: (ConnectorApiFixture, ConnectorModel) -> Unit) =
        withDirectory(awaitCalendar = true) { fixture, model ->
            tag(CAL_TAG).clickAndExpect { compose.waitText("Permission update required") }
            exercise(fixture, model)
        }

    private fun withDirectory(
        listWidth: Int? = null,
        restoration: StateRestorationTester? = null,
        awaitCalendar: Boolean = false,
        configure: (ConnectorApiFixture) -> Unit = {},
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        compose.withConnectorHub(
            listWidth = listWidth,
            restoration = restoration,
            configure = configure,
        ) { fixture, model ->
            if (awaitCalendar) compose.waitText("Google Calendar")
            exercise(fixture, model)
        }
}

@Config(qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
internal class ConnectorSearchRecoveryTest : ActivityComposeFixture() {
    @Test
    fun replacingAPendingQueryOpensTheServiceInTheNewResults() =
        compose.withConnectorHub { fixture, model ->
            compose.waitText("Google Calendar")
            val first = LatchGate()
            fixture.keywordDiscoveryRequested = first.started
            fixture.keywordDiscoveryGate = first.release
            releaseLatches(first.release) {
                tag(SEARCH_TAG).performTextReplacement("Gmail")
                waitIdle(5_000) { first.started.count == 0L }

                fixture.keywordDiscoveryGate = null
                tag(SEARCH_TAG).performTextReplacement("Drive")
                compose.waitText("Google Drive")
                first.release.countDown()

                tag(SEARCH_TAG).assertTextContains("Drive")
                tag(GMAIL_TAG).assertDoesNotExist()
                text("Google Drive").performClick()
                waitIdle { model.uiState.value.slug == "google-drive" }
            }
        }

    @Test
    fun failedDiscoveryOnlyKeepsAnEmptyResultAfterItWasConfirmed() =
        compose.withConnectorHub { fixture, model ->
            compose.waitText("Google Calendar")
            fixture.discoveryRetryAfterSeconds = 0
            fixture.failDiscoveryForKeyword = { it != null }
            tag(SEARCH_TAG).performTextReplacement("unmatched")
            compose.waitText("Couldn’t load connectors")
            text("No matching connectors").assertDoesNotExist()

            fixture.failDiscoveryForKeyword = null
            compose.pauseAndResume(model)
            compose.waitText("No matching connectors")
            text("No matching connectors").assertIsDisplayed()

            fixture.failDiscoveryForKeyword = { it != null }
            compose.pauseAndResume(model)
            compose.waitText("Couldn’t refresh. Showing the last loaded connectors.")
            text("No matching connectors").assertIsDisplayed()
        }
}
