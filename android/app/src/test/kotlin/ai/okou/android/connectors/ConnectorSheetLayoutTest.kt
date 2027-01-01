package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.connectors.R as ConnectorsR
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorDirectoryLayoutTest : ActivityComposeFixture() {
    @Test
    @KeyboardInput
    @Config(fontScale = 2f, qualifiers = "es-rES-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeTextConnectorScopesKeepFullLabelsAndAllowKeyboardNavigationToCategory() {
        compose.withConnectorHub { _, _ ->
            fun assertFullLabelVisible(label: String) {
                val labelNode = unmergedText(label)
                val layout = labelNode.textLayoutResult()
                assertEquals(1, layout.lineCount)
                assertEquals(label.length, layout.getLineEnd(0, visibleEnd = true))
                assertFalse(layout.isLineEllipsized(0) || layout.didOverflowHeight)
                // The scroll strip can give the semantics paragraph extra layout width.
                assertTrue(
                    "$label extends beyond its text bounds",
                    layout.getLineLeft(0) >= -1f &&
                        layout.getLineRight(0) <= layout.size.width + 1f,
                )
                assertEquals(
                    "$label is clipped by the scrollable filter strip",
                    layout.size.width.toFloat(),
                    labelNode.fetchSemanticsNode().boundsInRoot.width,
                    1f,
                )
            }
            val connectors = tag("search_type_Connectors").assertIsSelected()
            connectors.focus(assertSuccess = false).assertIsFocused()
            assertFullLabelVisible("Conectores")
            val computers = tag("search_type_Computers")
            val filter = node(hasContentDescription("Filtrar conectores"))
            connectors.press(Key.DirectionRight)
            computers.assertIsFocused()
            assertFullLabelVisible("Equipos")
            connectors.assertIsSelected()
            computers.press(Key.DirectionRight)
            filter.assertIsFocused()
            connectors.assertIsSelected()
            filter.press(Key.DirectionLeft)
            connectors.assertIsSelected().assertIsFocused()
        }
    }
}

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorSheetLayoutTest : ActivityComposeFixture() {
    private val inputTag = "connector-input"
    private val refreshFeedback = hasText("Couldn’t refresh. Showing the last loaded connectors.")

    @Test
    fun permissionFirstReadFailureUsesThePageIllustrationAndKeepsBack() =
        compose.withConnectorHub(configure = { it.failPermissionReads = true }) { _, _ ->
            openCalendarPermissions()
            val failure = "Couldn’t load"
            val label = compose.awaitNode(hasText(failure)).assertIsDisplayed()
            val illustration =
                unmergedTag("content-read-failure-illustration")
                    .assertWidthIsEqualTo(OkouControl.emptyStateMark)
            assertEquals(16.dp, label.bounds().top - illustration.bounds().bottom)
            desc("Back").assertIsEnabled().clickAndExpect { assertDisplayed("Permissions") }
        }

    @Test
    fun accountRefreshFeedbackKeepsTheRenameDraftAndDoesNotReplayOnReturn() =
        compose.withConnectorHub { fixture, model ->
            openCalendarRename()
            val rename = hasText("Rename") and isEnabled()
            val input = tag(inputTag)
            val save = text("Save")
            val draft = "New calendar name"
            input.performTextReplacement(draft)
            val inputBounds = input.bounds()
            val saveBounds = save.assertIsEnabled().bounds()
            fixture.accountRetryAfterSeconds = 0
            fixture.failAccountReads = true
            compose.runOnIdle { model.resume() }
            val inPopup = hasAnyAncestor(isPopup())
            waitAny(refreshFeedback and inPopup)
            assertMissing(node(refreshFeedback and !inPopup))
            val popup = node(isPopup() and hasAnyDescendant(refreshFeedback)).fetchSemanticsNode()
            assertTrue(
                popup.positionOnScreen.y + popup.size.height <=
                    input.fetchSemanticsNode().positionOnScreen.y,
            )
            assertEquals(inputBounds, input.bounds())
            assertEquals(saveBounds, save.assertIsEnabled().bounds())
            input.assertTextContains(draft)
            val updatedDraft = "Updated calendar name"
            input.replaceTextAndExpect(updatedDraft) { input.assertTextContains(updatedDraft) }
            text("Cancel").performClick()
            assertDisplayedWithout(node(rename), node(refreshFeedback))
        }

    @Test
    fun cancellingDisconnectDoesNotReplayAccountRefreshFeedback() =
        compose.withConnectorHub { fixture, model ->
            openCalendarAccount()
            val disconnect = hasText("Disconnect account") and isEnabled()
            waitAny(disconnect)
            fixture.accountRetryAfterSeconds = 0
            fixture.failAccountReads = true
            compose.runOnIdle { model.resume() }
            awaitAnyMatch(refreshFeedback).assertIsDisplayed()
            node(disconnect).performClick()
            assertDisplayedWithout(text("Disconnect account?"), node(refreshFeedback))
            text("Cancel").performClick()
            assertDisplayedWithout(node(disconnect), node(refreshFeedback))
        }

    private fun openCalendarRename() {
        openCalendarAccount()
        awaitAnyMatch(hasText("Rename") and isEnabled()).performClick()
    }

    private fun openCalendarAccount() {
        waitAndClick("Google Calendar")
        val account = "connector-account-$CONNECTOR_CALENDAR_PRIMARY"
        compose.awaitNode(hasTestTag(account)).performClick()
    }

    private fun openCalendarPermissions() {
        waitAndClick("Google Calendar")
        waitAndClick("Permissions")
    }

    private fun waitAndClick(label: String) {
        compose.awaitNode(hasText(label)).performClick()
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConnectorDetailLoadingTest : ActivityComposeFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp", fontScale = 1.5f)
    fun permissionsStayInPlaceWhenConnectAppears() =
        assertPermissionsPositionAfterAccounts("gmail", "Connect")

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp", fontScale = 2f)
    fun permissionsStayInPlaceWhenAddAccountAppears() =
        assertPermissionsPositionAfterAccounts(CONNECTOR_CALENDAR, "Add account")

    @Test
    @Config(qualifiers = "fr-rFR-w320dp-h892dp", fontScale = 2f)
    fun permissionsStayInPlaceWhenAddAccountWraps() =
        assertPermissionsPositionAfterAccounts(
            CONNECTOR_CALENDAR,
            "Ajouter un compte",
            expectWrap = true,
        )

    private fun assertPermissionsPositionAfterAccounts(
        slug: String,
        action: String,
        expectWrap: Boolean = false,
    ) {
        val release = CountDownLatch(1)
        releaseLatches(release) {
            compose.withConnectorHost(
                configure = {
                    it.overviewReplyGate = release
                    it.syncReplyGate = release
                    it.accountsReplyGate = release
                },
                content = { DirectConnectorDetailScreen(it, slug) {} },
            ) { _, _ ->
                val activity = compose.activity
                val label = activity.getString(ConnectorsR.string.connector_permissions)
                val loading = activity.getString(ConnectorsR.string.connector_loading_accounts)
                val permissions = compose.awaitNode(hasText(label) and isEnabled())
                compose.awaitNode(hasContentDescription(loading))
                val before = permissions.displayedBounds()
                assertMissing(
                    activity.getString(ConnectorsR.string.connector_connect_button),
                    activity.getString(ConnectorsR.string.connector_add),
                )
                val button = release.signalAndAwait { compose.awaitNode(hasText(action)) }
                val bounds = button.assertTextEquals(action).displayedBounds()
                if (expectWrap) assertTrue(unmergedText(action).textLayoutResult().lineCount > 1)
                assertTrue(bounds.bottom < permissions.bounds().top)
                assertEquals(before, permissions.displayedBounds())
            }
        }
    }
}
