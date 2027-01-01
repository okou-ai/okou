package ai.okou.android.connectors

import ai.okou.android.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private const val NAMING_UI_SHEET_TAG = "connector-sheet"
private const val NAMING_UI_PRESETS_TAG = "connector-name-presets"

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorAccountNamingUiTest : ActivityComposeFixture() {

    private val onSheet = inTag(NAMING_UI_SHEET_TAG)

    @Test
    @KeyboardInput
    fun reauthorizationDeduplicatedAddAndManualRenameDoNotShowNamingPromptOrPresets() {
        compose.withConnectorHub { fixture, _ ->
            // Manual Account -> Rename stays free of preset chips and optional Skip framing.
            openConnectorRow("connector-$CONNECTOR_CALENDAR")
            waitAndClick("工作日历")
            waitAndClick("Rename")
            compose.waitText("Rename account")
            assertNoNamingPrompt()
            text("Cancel").performClick()
            // Reauthorizing an existing account returns to the Account sheet, never naming.
            dismissAccountSheet()
            tag("connector-account-$CONNECTOR_CALENDAR_SECONDARY").performClick()
            waitAndClick("Update permissions")
            compose.waitText("+ calendar.events")
            waitAndClick("Continue to provider")
            compose.waitText("Check authorization")
            fixture.reauthorizeCalendar()
            text("Check authorization").clickAndExpect { compose.waitText("Rename") }
            assertNoNamingPrompt()
            // Deduplicated OAuth hitting an already-named account skips naming cleanly.
            dismissAccountSheet()
            clickBack()
            connectGmail(fixture, displayName = "Saved Inbox")
            assertSavedName(fixture, "Saved Inbox", expectedRequests = 0)
            assertMissing("Name your Gmail account")
        }
    }

    @Test
    fun serverConfirmedExpiryOverridesDeviceClock() {
        val expiresAt = Clock.System.now() + 1.hours
        val policy = ConnectorMemberPolicy(allowed = true, enabled = false, expiresAt = expiresAt)
        compose.setOkouContent {
            ConnectorAccountPolicyRow("Access policy", policy, enabled = true, update = {})
        }
        policyNode("Access expired").assertIsDisplayed().assertEnabledAndClick()
        val choices =
            listOf("Allow for 1 hour", "Allow for 24 hours", "Allow for 7 days", "Allow always")
        val positions = choices.map { text(it).bounds().top }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
    }

    private fun waitAndClick(label: String, scroll: Boolean = false) {
        val target = compose.awaitNode(hasText(label) and isEnabled())
        if (scroll) target.performScrollTo()
        target.performClick()
    }

    private fun assertNoNamingPrompt() = assertMissing(tag(NAMING_UI_PRESETS_TAG), text("Skip"))

    private fun assertSavedName(
        fixture: ConnectorApiFixture,
        expectedName: String,
        expectedRequests: Int = 1,
    ) {
        compose.waitGoneTag(NAMING_UI_SHEET_TAG)
        compose.waitText(expectedName)
        assertEquals(expectedRequests, fixture.renameRequests.get())
    }

    private fun openConnectorRow(rowKey: String) {
        compose.waitText("Google Calendar")
        tag("connector-directory").performScrollToKey(rowKey)
        compose.awaitNode(hasTestTag(rowKey)).performClick()
    }

    private fun dismissAccountSheet() {
        sheetButton("Rename").focus(assertSuccess = false).press(Key.Escape)
        compose.waitGoneTag(NAMING_UI_SHEET_TAG)
    }

    private fun connectGmail(fixture: ConnectorApiFixture, displayName: String? = null) {
        openConnectorRow("connector-gmail")
        waitAndClick("Connect", scroll = true)
        compose.waitText("Check authorization")
        fixture.authorizeGmail(displayName = displayName)
        text("Check authorization").performClick()
        if (displayName == null) compose.waitText("Name your Gmail account")
    }

    private fun sheetButton(label: String) = node(hasText(label) and hasClickAction() and onSheet)

    private fun policyRow(summary: String) = hasText("Access policy") and hasText(summary)

    private fun policyNode(summary: String) = node(policyRow(summary))
}
