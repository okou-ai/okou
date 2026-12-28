@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.inTag
import ai.okou.android.stateDesc
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.CountDownLatch
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private const val NET_FAIL = "Couldn’t reach Okou. Check your connection and try again."
private const val CAL_TAG = "connector-$CONNECTOR_CALENDAR"
private const val GMAIL_TAG = "connector-gmail"
private const val FILTER_TAG = "connector_filter"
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

    private fun filter(vararg options: String) = options.forEach {
        compose.selectPopupOption(FILTER_TAG, it)
    }

    private fun back(): Unit = clickBack()

    private fun awaitNode(m: SemanticsMatcher) = compose.waitUntilAtLeastOneExists(m, 10_000)

    private fun SemanticsNodeInteraction.focus() {
        performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
    }

    private fun SemanticsNodeInteraction.assertState(value: String) {
        assert(stateDesc(value))
    }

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

    private fun ConnectorApiFixture.removeAllAccounts() {
        removeAccount(CONNECTOR_CALENDAR_PRIMARY)
        removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        removeAccount(CONNECTOR_SLACK_ACCOUNT)
    }

    @Test
    @KeyboardInput
    fun directoryControlsKeepKeyboardFocusWhenCachedResultsRefresh() {
        withCalendar { fixture, model ->
            // The hero card keeps 20dp under its actions; the Accounts heading follows 16dp below.
            val addTouch = text("Add account").fetchSemanticsNode().touchBoundsInRoot
            assertTrue(
                text("查看日程、查找空闲时间和创建会议。").bounds().bottom <
                    with(compose.density) { addTouch.top.toDp() },
            )
            val actual =
                text("Accounts").bounds().top - with(compose.density) { addTouch.bottom.toDp() }
            assertEquals(36.dp, actual)
            back()
            val filter = tag(FILTER_TAG)
            filter("Connected only")
            val slack = tag("connector-slack").assertIsDisplayed()
            val directory = tag("connector-directory")
            val directoryBounds = directory.bounds()
            filter.focus()
            compose.runOnIdle { model.pause() }
            filter.assertIsFocused()
            slack.assertIsDisplayed()
            assertEquals(directoryBounds, directory.bounds())
            fixture.removeAccount(CONNECTOR_SLACK_ACCOUNT)
            compose.runOnIdle { model.resume() }
            compose.waitGoneTag("connector-slack")
            filter.assertIsFocused().assertIsEnabled()
            filter.assertState("Connected only")
            val search = tag(SEARCH_TAG)
            search.performTextReplacement("Missing service")
            click("Clear search")
            search.assertIsFocused()
            filter.clickAndExpect { text("Connected only").assertIsSelected() }
            click("Meetings")
            search.performTextReplacement("calendar")
            val calendar = compose.awaitNode(hasTestTag(CAL_TAG))
            calendar.focus()
            calendar.press(Key.Enter)
            compose.waitText("Permission update required")
            back()
            calendar.assertDisplayedAndFocused()
            search.assertTextContains("calendar")
            filter.assertState("Connected only · Meetings")
        }
    }

    @Test
    @KeyboardInput
    fun emptyConnectedScopeReturnsFocusToTheFilter() {
        withDirectory(awaitCalendar = true, configure = { it.removeAllAccounts() }) { _, _ ->
            filter("Connected only")
            compose.waitText("No accounts connected yet")
            click("Discover connectors")
            tag(FILTER_TAG).assertIsFocused()
            compose.waitText("Google Calendar")
        }
    }

    @Test
    @KeyboardInput
    fun wideDirectoryChangesKeepTheSelectedPreviewUntilTheDetailResponds() {
        val restoration = StateRestorationTester(compose)
        withDirectory(
            listWidth = 180,
            restoration = restoration,
            awaitCalendar = true,
            configure = { it.omittedFromDefaultBrowse = setOf("gmail") },
        ) { fixture, _ ->
            val search = tag(SEARCH_TAG)
            search.replaceTextAndExpect("gmail") { compose.waitTag(GMAIL_TAG) }
            val gmailDetail = node(hasText("Gmail") and inTag("connector-detail"))
            fixture.denyCatalogDetail = true
            withLatch({ fixture.detailReplyGate = it }) {
                val gmail = tag(GMAIL_TAG)
                gmail.focus()
                gmail.press(Key.Enter)
                gmail.assertIsSelected().assertIsFocused()
                gmailDetail.assertIsDisplayed()
                search.replaceTextAndExpect("calendar") { compose.waitTag(CAL_TAG) }
                gmail.assertDoesNotExist()
                gmailDetail.assertIsDisplayed()
                filter("Connected only", "Meetings")
                compose.waitTag(CAL_TAG)
                search.assertTextContains("calendar")
                gmailDetail.assertIsDisplayed()
                restoration.emulateSavedInstanceStateRestore()
                search.assertTextContains("calendar")
                gmailDetail.assertIsDisplayed()
            }
            compose.waitText("Couldn’t load connectors.")
            gmailDetail.assertDoesNotExist()
            fixture.denyCatalogDetail = false
            tag(CAL_TAG).clickAndExpect { compose.waitText("Permission update required") }
            gmailDetail.assertDoesNotExist()
        }
    }

    @Test
    fun directoryKeepsCachedResultsAndViewportWhenRefreshingFails() =
        withDirectory(configure = { it.removeAllAccounts() }) { fixture, model ->
            val empty = "No accounts connected yet"
            filter("Connected only")
            compose.waitText(empty)
            filter("All")
            compose.waitText("Google Calendar")
            val directory = tag("connector-directory")
            val calendar = tag(CAL_TAG)
            val directoryBounds = directory.bounds()
            val rowBounds = calendar.bounds()
            fixture.discoveryRetryAfterSeconds = 0
            fixture.failDiscovery = true
            compose.pauseAndResume(model)
            val feedback = hasText("Couldn’t refresh. Showing the last loaded connectors.")
            awaitNode(feedback)
            node(feedback and !inTag("connector-directory")).assertIsDisplayed()
            assertEquals(directoryBounds, directory.bounds())
            assertEquals(rowBounds, calendar.bounds())
            filter("Connected only")
            assertDisplayed(empty)
            node(feedback).assertDoesNotExist()
            fixture.failDiscovery = false
            filter("Email")
            compose.waitText("No connectors in this category")
            click("Clear category filter")
            assertDisplayed(empty)
        }

    @Test
    fun uncachedAccountsAndPermissionsLoadInTheSelectedService() = withDirectory { fixture, _ ->
        compose.waitText("Gmail")
        withLatch({ fixture.detailReplyGate = it }) {
            tag(GMAIL_TAG).performClick()
            assertDisplayedWithout("Gmail", "Connect")
        }
        awaitNode(hasText("Connect") and isEnabled())
        // With no account yet the hero's Connect stands alone: no Accounts heading or card.
        assertMissing("Accounts")
        val connect = text("Connect")
        val action = connect.bounds()
        val touch = connect.fetchSemanticsNode().touchBoundsInRoot
        val permissions = text("Permissions")
        val permissionsBounds = permissions.bounds()
        // Connect leads Permissions on one row at equal widths, 8dp apart, under the hero text.
        assertTrue(text("Gmail").bounds().bottom < action.top)
        assertEquals(action.top, permissionsBounds.top)
        assertEquals(action.width.value, permissionsBounds.width.value, 1f)
        assertEquals((action.right + 8.dp).value, permissionsBounds.left.value, 1f)
        assertTrue(touch.height >= with(compose.density) { 48.dp.toPx() })
        assertTrue(
            permissions.fetchSemanticsNode().touchBoundsInRoot.height >=
                with(compose.density) { 48.dp.toPx() },
        )
        permissions.clickAndExpect { compose.waitText("读取邮件") }
        assertMissing(NET_FAIL)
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
    fun unavailableServicePermissionsCanCloseAfterTheirLaunchControlDisappears() =
        withDirectory(configure = { it.authorizeGmail() }) { fixture, model ->
            compose.waitText("Gmail")
            tag(GMAIL_TAG).clickAndExpect { compose.waitText("gmail@example.com") }
            compose.waitText("Permissions")
            click("Permissions")
            compose.waitText("读取邮件")
            fixture.unavailableCatalogSlugs = setOf("gmail")
            compose.runOnIdle { model.resume() }
            compose.waitText("Couldn’t load permissions.")
            assertMissing("读取邮件")
            back()
            compose.waitText("Couldn’t load connectors.")
            assertMissing("Permissions")
            back()
            filter("Connected only")
            tag(GMAIL_TAG).clickAndExpect { assertDisplayed("Couldn’t load connectors.") }
        }

    @Test
    fun connectedCategoryFindsAccountsOutsideTheDefaultBrowseSnapshot() =
        withDirectory(
            awaitCalendar = true,
            configure = {
                it.omittedFromDefaultBrowse = setOf("gmail")
                it.authorizeGmail()
            },
        ) { fixture, _ ->
            filter("Connected only")
            compose.waitText("Gmail")
            withLatch({ fixture.discoveryGate = it }) {
                filter("Email")
                assertMissing("No connectors in this category")
            }
            compose.waitText("Gmail")
            tag(SEARCH_TAG).performTextReplacement("gmail@example.com")
            assertDisplayedWithout(tag(GMAIL_TAG), tag(CAL_TAG))
        }

    @Test
    fun memberPolicyUpdatesOptimisticallyWithoutLockingAccountActions() =
        withCalendar { fixture, _ ->
            click("工作日历")
            withLatch({ fixture.policyWriteReplyGate = it }) {
                policyNode("Allow always").performClick()
                click("Deny")
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                policyNode("Deny").assertDisplayedAndEnabled()
                assertMissing("Submitting…")
                enabled("Rename", "Disconnect account")
            }
            awaitNode(hasText("Access policy") and hasText("Deny"))
            val expected = listOf(CONNECTOR_CALENDAR_PRIMARY to "deny")
            assertEquals(expected, fixture.policyWriteChoices.toList())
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
            compose.waitText("Continue to provider")
            click("Cancel")
            updatePermissions.assertIsEnabled().assertFocusedWhenDialogGainsFocus()
            updatePermissions.performClick()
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
        enabled("Continue to provider")
        fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        reenter(Lifecycle.State.STARTED)
        compose.waitText("This account is no longer available.")
        assertMissing("Continue to provider")
        click("Close")
        text("工作日历").assertExists()
    }

    @Test
    fun renameComparesTrimmedNamesAndExplainsInvalidInput() = withCalendar { _, _ ->
        click("工作日历", "Rename")
        assertMissing("Enter an account name.")
        val input = tag("connector-input").performClick()
        val save = text("Save")
        input.replaceTextAndExpect("  工作日历  ") { save.assertIsNotEnabled() }
        input.replaceTextAndExpect("   ") { save.assertIsNotEnabled() }
        assertDisplayed("Enter an account name.")
        input.assertIsFocused()
        input.replaceTextAndExpect("x".repeat(256)) { save.assertIsNotEnabled() }
        assertDisplayed("The account name exceeds the character limit of 255.")
        input.performTextReplacement("  Meeting calendar  ")
        save.clickAndExpect { compose.waitText("Meeting calendar") }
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
            enabled("Update permissions")
            assertMissing(confirmation)
        }

    @Test
    fun aFailedRenameCanBeDismissedBeforeNormalRefreshFindsTheNewName() =
        withCalendar { fixture, model ->
            click("工作日历", "Rename")
            tag("connector-input").performTextReplacement("Meeting calendar")
            fixture.loseRenameReply = true
            fixture.failAccountReads = true
            click("Save")
            compose.waitText("Couldn’t save. Your changes are kept.")
            text("Cancel").assertIsEnabled().clickAndExpect { assertMissing("Rename account") }
            enabled("Rename")
            compose.waitText("工作日历")
            fixture.failAccountReads = false
            compose.runOnIdle { model.resume() }
            compose.waitText("Meeting calendar")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun renameShowsNetworkFailureOnlyAfterSubmitAndKeepsTheFocusedInput() =
        withCalendar { fixture, _ ->
            awaitNode(hasText("Add account") and isEnabled())
            click("工作日历")
            text("Rename").assertEnabledAndClick()
            val input = tag("connector-input").assertHeightIsAtLeast(56.dp).performClick()
            input.performTextReplacement("Meeting calendar")
            val save = text("Save").assertIsEnabled()
            assertMissing(NET_FAIL)
            fixture.rejectConnection = true
            save.clickAndExpect { compose.waitText(NET_FAIL) }
            input.assertIsFocused()
            compose.waitText("Meeting calendar")
            save.assertIsEnabled()
            fixture.rejectConnection = false
            save.clickAndExpect { awaitNode(hasText("Rename") and isEnabled()) }
            sheetShown("Meeting calendar")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun disconnectBlocksConfirmationAfterZeroUntilTheOpenDialogRecovers() =
        withCalendar { fixture, model ->
            val inConfirm = hasAnyAncestor(isDialog()) and !onSheet
            val confirm = hasText("Disconnect account") and inConfirm
            val error = "Couldn’t check where this account is used."
            fixture.impactCount = 0
            click("工作日历")
            compose
                .awaitNode(hasText("Disconnect account") and onSheet and isEnabled())
                .performClick()
            awaitNode(confirm and isEnabled())
            assertMissing("0 chats have explicitly selected this account.")

            reenter(Lifecycle.State.STARTED) { fixture.failImpactReads = true }
            compose.waitText(error)
            node(hasText(error) and inConfirm).assertIsDisplayed()
            node(confirm).assertIsNotEnabled()
            node(hasText("Cancel") and inConfirm).assertIsEnabled()

            fixture.failImpactReads = false
            fixture.impactCount = 3
            compose.runOnIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = false, resync = true)
            }
            val count = "3 chats have explicitly selected this account."
            compose.waitText(count)
            node(hasText(count) and inConfirm).assertIsDisplayed()
            assertMissing(error)
            node(confirm).assertIsEnabled()
        }

    @Test
    @KeyboardInput
    fun disconnectKeepsFeedbackInTheConfirmationAndReturnsToTheSelectedAccount() {
        withCalendar { fixture, _ ->
            awaitNode(hasText("Add account") and isEnabled())
            click("工作日历")
            val inConfirm = hasAnyAncestor(isDialog()) and !onSheet
            fun confirmNode(text: String) = node(hasText(text) and inConfirm)
            val trigger = sheet("Disconnect account")
            val confirm = confirmNode("Disconnect account")
            val cancel = confirmNode("Cancel")
            val impact = "2 chats have explicitly selected this account."
            trigger.assertIsEnabled().clickAndExpect { compose.waitText(impact) }
            fixture.rejectConnection = true
            confirm.assertIsEnabled().clickAndExpect { compose.waitText(NET_FAIL) }
            compose.onAllNodes(hasText(NET_FAIL)).assertCountEquals(1)
            confirmNode(NET_FAIL).assertIsDisplayed()
            cancel.assertIsEnabled().clickAndExpect {
                trigger.assertIsEnabled().assertFocusedWhenDialogGainsFocus()
            }
            assertMissing(NET_FAIL)
            assertEquals(0, fixture.disconnectRequests.get())
            fixture.rejectConnection = false
            trigger.clickAndExpect { compose.waitText(impact) }
            withLatch({ fixture.disconnectReplyGate = it }) {
                confirm.assertEnabledAndClick()
                val submitting = "Submitting…"
                compose.waitText(submitting)
                compose.onAllNodes(hasText(submitting)).assertCountEquals(1)
                disabled(confirmNode(submitting), cancel)
                confirmNode("工作日历").assertIsDisplayed()
            }
            waitGone(hasText("工作日历"))
            assertDisplayed("协作日历")
            text("Add account").assertIsFocused()
            assertEquals(1, fixture.disconnectRequests.get())
        }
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
