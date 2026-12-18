@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.chat.WorkspaceSearchType
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.job
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val NET_FAIL = "Couldn’t reach Okou. Check your connection and try again."
private const val CAL_TAG = "connector-$CONNECTOR_CALENDAR"
private const val GMAIL_TAG = "connector-gmail"
private const val FILTER_TAG = "connector_filter"
private const val SEARCH_TAG = "chat_search_query"
private const val SHEET_TAG = "connector-sheet"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class ConnectorSkeletonTimingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun lateMountedLoadingRowsWaitOnlyForTheRestOfTheReadGracePeriod() {
        val clock = TestTimeSource()
        val startedAt = clock.markNow()
        clock += 160.milliseconds
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                OkouTheme(false) {
                    ConnectorSkeleton(
                        "Loading connectors",
                        rows = 1,
                        visible = rememberContentReadSkeleton(startedAt),
                    )
                }
            }
            val skeleton = compose.onNodeWithContentDescription("Loading connectors")
            compose.mainClock.advanceTimeBy(48)
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(100)
            skeleton.assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class ConnectorAccountFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val onSheet = hasAnyAncestor(hasTestTag(SHEET_TAG))

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun tag(name: String) = compose.onNodeWithTag(name)

    private fun sheet(label: String) = compose.onNode(hasText(label) and onSheet)

    private fun policyNode(label: String) =
        compose.onNode(hasText("Access policy") and hasText(label))

    private fun click(vararg labels: String) = labels.forEach { text(it).performClick() }

    private fun shown(vararg labels: String) = labels.forEach { text(it).assertIsDisplayed() }

    private fun absent(vararg labels: String) = labels.forEach { text(it).assertDoesNotExist() }

    private fun enabled(vararg labels: String) = labels.forEach { text(it).assertIsEnabled() }

    private fun disabled(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertIsNotEnabled()
    }

    private fun sheetShown(vararg labels: String) = labels.forEach {
        sheet(it).assertIsDisplayed()
    }

    private fun filter(vararg options: String) = options.forEach {
        tag(FILTER_TAG).performClick()
        text(it).performClick()
    }

    private fun back() {
        compose.onNodeWithContentDescription("Back").performClick()
    }

    private fun await(text: String) = compose.waitUntilAtLeastOneExists(hasText(text), 10_000)

    private fun awaitTag(tag: String) = compose.waitUntilAtLeastOneExists(hasTestTag(tag), 10_000)

    private fun awaitNode(m: SemanticsMatcher) = compose.waitUntilAtLeastOneExists(m, 10_000)

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun SemanticsNodeInteraction.focus() {
        performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
    }

    private fun SemanticsNodeInteraction.assertPolite() {
        assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    private fun SemanticsNodeInteraction.assertState(value: String) {
        assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value))
    }

    private fun withLatch(attach: (CountDownLatch) -> Unit, block: (CountDownLatch) -> Unit) {
        val latch = CountDownLatch(1)
        attach(latch)
        try {
            block(latch)
        } finally {
            latch.countDown()
        }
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
    fun directoryControlsKeepKeyboardFocusWhenCachedResultsRefresh() = withKeyboard {
        withCalendar { fixture, model ->
            assertEquals(
                33.dp,
                text("Accounts").bounds().top - text("查看日程、查找空闲时间和创建会议。").bounds().bottom,
            )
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
            compose.waitUntilDoesNotExist(hasTestTag("connector-slack"), 10_000)
            filter.assertIsFocused().assertIsEnabled()
            filter.assertState("Connected only")
            val search = tag(SEARCH_TAG)
            search.performTextReplacement("Missing service")
            click("Clear search")
            search.assertIsFocused()
            filter.performClick()
            text("Connected only").assertIsSelected()
            click("Meetings and scheduling")
            search.performTextReplacement("calendar")
            awaitTag(CAL_TAG)
            val calendar = tag(CAL_TAG)
            calendar.focus()
            calendar.performKeyInput { pressKey(Key.Enter) }
            await("Permission update required")
            back()
            calendar.assertIsDisplayed().assertIsFocused()
            search.assertTextContains("calendar")
            filter.assertState("Connected only · Meetings and scheduling")
        }
    }

    @Test
    fun emptyConnectedScopeReturnsFocusToTheFilter() = withKeyboard {
        withDirectory(awaitCalendar = true, configure = { it.removeAllAccounts() }) { _, _ ->
            filter("Connected only")
            await("No accounts connected yet")
            click("Discover connectors")
            tag(FILTER_TAG).assertIsFocused()
            await("Google Calendar")
        }
    }

    @Test
    fun wideDirectoryChangesKeepTheSelectedPreviewUntilTheDetailResponds() = withKeyboard {
        val restoration = StateRestorationTester(compose)
        withDirectory(
            listWidth = 180,
            restoration = restoration,
            awaitCalendar = true,
            configure = { it.omittedFromDefaultBrowse = setOf("gmail") },
        ) { fixture, _ ->
            val search = tag(SEARCH_TAG)
            search.performTextReplacement("gmail")
            awaitTag(GMAIL_TAG)
            val gmailDetail =
                compose.onNode(hasText("Gmail") and hasAnyAncestor(hasTestTag("connector-detail")))
            fixture.denyCatalogDetail = true
            withLatch({ fixture.detailReplyGate = it }) {
                val gmail = tag(GMAIL_TAG)
                gmail.focus()
                gmail.performKeyInput { pressKey(Key.Enter) }
                gmail.assertIsSelected().assertIsFocused()
                gmailDetail.assertIsDisplayed()
                search.performTextReplacement("calendar")
                awaitTag(CAL_TAG)
                gmail.assertDoesNotExist()
                gmailDetail.assertIsDisplayed()
                filter("Connected only", "Meetings and scheduling")
                awaitTag(CAL_TAG)
                search.assertTextContains("calendar")
                gmailDetail.assertIsDisplayed()
                restoration.emulateSavedInstanceStateRestore()
                search.assertTextContains("calendar")
                gmailDetail.assertIsDisplayed()
            }
            await("Couldn’t load connectors.")
            gmailDetail.assertDoesNotExist()
            fixture.denyCatalogDetail = false
            tag(CAL_TAG).performClick()
            await("Permission update required")
            gmailDetail.assertDoesNotExist()
        }
    }

    @Test
    fun directoryKeepsCachedResultsAndViewportWhenRefreshingFails() =
        withDirectory(configure = { it.removeAllAccounts() }) { fixture, model ->
            val empty = "No accounts connected yet"
            filter("Connected only")
            await(empty)
            tag(FILTER_TAG).performClick()
            compose.onNode(hasText("All") and hasAnyAncestor(isPopup())).performClick()
            await("Google Calendar")
            val directory = tag("connector-directory")
            val calendar = tag(CAL_TAG)
            val directoryBounds = directory.bounds()
            val rowBounds = calendar.bounds()
            fixture.discoveryRetryAfterSeconds = 0
            fixture.failDiscovery = true
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            val feedback = hasText("Couldn’t refresh. Showing the last loaded connectors.")
            awaitNode(feedback)
            compose
                .onNode(feedback and !hasAnyAncestor(hasTestTag("connector-directory")))
                .assertIsDisplayed()
            assertEquals(directoryBounds, directory.bounds())
            assertEquals(rowBounds, calendar.bounds())
            filter("Connected only")
            shown(empty)
            compose.onNode(feedback).assertDoesNotExist()
            fixture.failDiscovery = false
            filter("Email")
            await("No connectors in this category")
            click("Clear category filter")
            shown(empty)
        }

    @Test
    fun uncachedAccountsAndPermissionsLoadInTheSelectedService() = withDirectory { fixture, _ ->
        await("Gmail")
        withLatch({ fixture.detailReplyGate = it }) {
            tag(GMAIL_TAG).performClick()
            shown("Gmail")
            absent("Connect account")
        }
        awaitNode(hasText("Connect account") and isEnabled())
        val accounts = text("Accounts").bounds()
        val connect = text("Connect account")
        val action = connect.bounds()
        val touch = connect.fetchSemanticsNode().touchBoundsInRoot
        val permissions = text("Permissions")
        assertEquals(accounts.left, action.left)
        assertTrue(action.right < permissions.bounds().right)
        assertTrue(touch.height >= with(compose.density) { 48.dp.toPx() })
        assertEquals(accounts.bottom + 8.dp, with(compose.density) { touch.top.toDp() })
        permissions.performClick()
        await("读取邮件")
        absent(NET_FAIL)
    }

    @Test
    fun firstAccountReadFailureAnnouncesTheErrorAndKeepsBack() = withDirectory { fixture, _ ->
        await("Gmail")
        fixture.denyAccountReads = true
        tag(GMAIL_TAG).performClick()
        await("Couldn’t load accounts.")
        text("Couldn’t load accounts.").assertWidthIsAtLeast(300.dp).assertPolite()
        back()
        tag(GMAIL_TAG).assertIsDisplayed()
    }

    @Test
    fun firstPermissionReadFailureAnnouncesTheErrorAndKeepsBack() = withDirectory { fixture, _ ->
        await("Gmail")
        tag(GMAIL_TAG).performClick()
        await("Permissions")
        fixture.denyPermissionReads = true
        click("Permissions")
        await("Couldn’t load permissions.")
        text("Couldn’t load permissions.").assertWidthIsAtLeast(300.dp).assertPolite()
        back()
        shown("Permissions")
    }

    @Test
    fun unavailableServicePermissionsCanCloseAfterTheirLaunchControlDisappears() =
        withDirectory(configure = { it.authorizeGmail() }) { fixture, model ->
            await("Gmail")
            tag(GMAIL_TAG).performClick()
            await("gmail@example.com")
            await("Permissions")
            click("Permissions")
            await("读取邮件")
            fixture.unavailableCatalogSlugs = setOf("gmail")
            compose.runOnIdle { model.resume() }
            await("Couldn’t load permissions.")
            absent("读取邮件")
            back()
            await("Couldn’t load connectors.")
            absent("Permissions")
            back()
            filter("Connected only")
            tag(GMAIL_TAG).performClick()
            shown("Couldn’t load connectors.")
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
            await("Gmail")
            withLatch({ fixture.discoveryGate = it }) {
                filter("Email")
                absent("No connectors in this category")
            }
            await("Gmail")
            tag(SEARCH_TAG).performTextReplacement("gmail@example.com")
            tag(GMAIL_TAG).assertIsDisplayed()
            tag(CAL_TAG).assertDoesNotExist()
        }

    @Test
    fun memberPolicyUpdatesOptimisticallyWithoutLockingAccountActions() =
        withCalendar { fixture, _ ->
            click("工作日历")
            withLatch({ fixture.policyWriteReplyGate = it }) {
                policyNode("Allow always").performClick()
                click("Deny")
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                policyNode("Deny").assertIsDisplayed().assertIsEnabled()
                absent("Submitting…")
                enabled("Rename", "Disconnect account")
            }
            awaitNode(hasText("Access policy") and hasText("Deny"))
            assertEquals(
                listOf(CONNECTOR_CALENDAR_PRIMARY to "deny"),
                fixture.policyWriteChoices.toList(),
            )
        }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun accountPanelUsesTheSharedWideWidth() = withCalendar { _, _ ->
        click("工作日历")
        tag(SHEET_TAG).assertIsDisplayed().assertWidthIsEqualTo(460.dp)
        policyNode("Allow always").assertIsDisplayed()
    }

    @Test
    fun reauthorizationKeepsTheSelectedAccountFromLoadingThroughReturn() = withKeyboard {
        withDirectory(awaitCalendar = true) { fixture, _ ->
            val updatePermissions = sheet("Update permissions")
            withLatch({ fixture.detailReplyGate = it }) {
                tag(CAL_TAG).performClick()
                await("Permission update required")
                tag("connector-account-$CONNECTOR_CALENDAR_SECONDARY").performClick()
                updatePermissions.performClick()
                shown("Update permissions · Google Calendar")
                sheetShown("协作日历")
                enabled("Cancel")
                absent("Continue to provider")
            }
            await("Continue to provider")
            click("Cancel")
            updatePermissions.assertIsEnabled().assertIsFocused()
            updatePermissions.performClick()
            click("Continue to provider")
            await("Check authorization")
            val cancelBounds = text("Cancel").bounds()
            val reopen = text("Open provider page")
            val reopenBounds = reopen.bounds()
            val check = text("Check authorization")
            val checkBounds = check.bounds()
            assertTrue(reopenBounds.top >= cancelBounds.top)
            assertTrue(checkBounds.top >= reopenBounds.top)
            reopen.assertIsEnabled().performClick()
            check.assertIsEnabled()
            fixture.reauthorizeCalendar()
            withLatch({ fixture.oauthCompletionReplyGate = it }) { releaseReceipt ->
                withLatch({ fixture.calendarReadbackReplyGate = it }) {
                    check.performClick()
                    await("Checking…")
                    val checking = text("Checking…")
                    disabled(checking, reopen, text("Cancel"))
                    assertEquals(checkBounds, checking.bounds())
                    absent("Checking account…")
                    sheetShown("协作日历")
                    releaseReceipt.countDown()
                    compose.waitUntil(10_000) {
                        compose.runOnIdle { fixture.calendarReadbackStarted.count == 0L }
                    }
                    disabled(reopen, checking)
                    assertEquals(checkBounds, checking.bounds())
                    sheetShown("协作日历")
                }
            }
            await("Rename")
            sheetShown("协作日历", "team@example.com", "Rename")
            sheet("Reconnect").assertIsDisplayed().assertIsFocused()
            absent("Permission update required")
        }
    }

    @Test
    fun deniedMethodsKeepTheAuthorizationPanelAndReturnToTheAccount() =
        withDirectory(awaitCalendar = true) { fixture, _ ->
            fixture.denyCatalogDetail = true
            tag(CAL_TAG).performClick()
            await("Permission update required")
            click("协作日历", "Update permissions")
            shown("Update permissions · Google Calendar")
            sheet("Couldn’t load connectors.").assertIsDisplayed().assertPolite()
            absent("Continue to provider")
            click("Cancel")
            enabled("Update permissions")
        }

    @Test
    fun removingTheTargetAccountDoesNotTurnReauthorizationIntoAdd() = withCalendar { fixture, _ ->
        click("协作日历", "Update permissions")
        enabled("Continue to provider")
        fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        reenter(Lifecycle.State.STARTED)
        await("This account is no longer available.")
        absent("Continue to provider")
        click("Close")
        text("工作日历").assertExists()
    }

    @Test
    fun renameComparesTrimmedNamesAndExplainsInvalidInput() = withCalendar { _, _ ->
        click("工作日历", "Rename")
        absent("Enter an account name.")
        val input = tag("connector-input").performClick()
        val save = text("Save")
        input.performTextReplacement("  工作日历  ")
        save.assertIsNotEnabled()
        input.performTextReplacement("   ")
        save.assertIsNotEnabled()
        shown("Enter an account name.")
        input.assertIsFocused()
        input.performTextReplacement("x".repeat(256))
        save.assertIsNotEnabled()
        shown("The account name exceeds the character limit of 255.")
        input.performTextReplacement("  Meeting calendar  ")
        save.performClick()
        await("Meeting calendar")
    }

    @Test
    fun removingTheAccountWhileRenamingLeavesADismissibleExplanation() =
        withCalendar { fixture, _ ->
            click("工作日历", "Rename")
            shown("Rename account")
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            reenter(Lifecycle.State.STARTED)
            await("This account is no longer available.")
            absent("Rename account")
            click("Close")
            shown("协作日历")
        }

    @Test
    fun removingAnAccountDoesNotCarryItsDisconnectConfirmationToAnotherAccount() =
        withCalendar { fixture, _ ->
            val confirmation = "Disconnect this account?"
            click("工作日历", "Disconnect account")
            shown(confirmation)
            reenter(Lifecycle.State.CREATED) { fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY) }
            await("This account is no longer available.")
            click("Close", "协作日历")
            enabled("Update permissions")
            absent(confirmation)
        }

    @Test
    fun aFailedRenameCanBeDismissedBeforeNormalRefreshFindsTheNewName() =
        withCalendar { fixture, model ->
            click("工作日历", "Rename")
            tag("connector-input").performTextReplacement("Meeting calendar")
            fixture.loseRenameReply = true
            fixture.failAccountReads = true
            click("Save")
            await("Couldn’t save. Your changes are kept.")
            text("Cancel").assertIsEnabled().performClick()
            absent("Rename account")
            enabled("Rename")
            await("工作日历")
            fixture.failAccountReads = false
            compose.runOnIdle { model.resume() }
            await("Meeting calendar")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun renameShowsNetworkFailureOnlyAfterSubmitAndKeepsTheFocusedInput() =
        withCalendar { fixture, _ ->
            awaitNode(hasText("Add account") and isEnabled())
            click("工作日历")
            text("Rename").assertIsEnabled().performClick()
            val input = tag("connector-input").assertHeightIsAtLeast(56.dp).performClick()
            input.performTextReplacement("Meeting calendar")
            val save = text("Save").assertIsEnabled()
            absent(NET_FAIL)
            fixture.rejectConnection = true
            save.performClick()
            await(NET_FAIL)
            input.assertIsFocused()
            await("Meeting calendar")
            save.assertIsEnabled()
            fixture.rejectConnection = false
            save.performClick()
            awaitNode(hasText("Rename") and isEnabled())
            sheetShown("Meeting calendar")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun disconnectKeepsFeedbackInTheConfirmationAndReturnsToTheSelectedAccount() =
        withKeyboard(recreate = false) {
            withCalendar { fixture, _ ->
                awaitNode(hasText("Add account") and isEnabled())
                click("工作日历")
                val inConfirm = hasAnyAncestor(isDialog()) and !onSheet
                fun confirmNode(text: String) = compose.onNode(hasText(text) and inConfirm)
                val trigger = sheet("Disconnect account")
                val confirm = confirmNode("Disconnect account")
                val cancel = confirmNode("Cancel")
                val impact = "2 chats have explicitly selected this account."
                trigger.assertIsEnabled().performClick()
                await(impact)
                fixture.rejectConnection = true
                confirm.assertIsEnabled().performClick()
                await(NET_FAIL)
                compose.onAllNodes(hasText(NET_FAIL)).assertCountEquals(1)
                confirmNode(NET_FAIL).assertIsDisplayed()
                cancel.assertIsEnabled().performClick()
                trigger.assertIsEnabled().assertIsFocused()
                absent(NET_FAIL)
                assertEquals(0, fixture.disconnectRequests.get())
                fixture.rejectConnection = false
                trigger.performClick()
                await(impact)
                withLatch({ fixture.disconnectReplyGate = it }) {
                    confirm.assertIsEnabled().performClick()
                    val submitting = "Submitting…"
                    await(submitting)
                    compose.onAllNodes(hasText(submitting)).assertCountEquals(1)
                    disabled(confirmNode(submitting), cancel)
                    confirmNode("工作日历").assertIsDisplayed()
                }
                compose.waitUntilDoesNotExist(hasText("工作日历"), 10_000)
                shown("协作日历")
                assertEquals(1, fixture.disconnectRequests.get())
            }
        }

    private fun withCalendar(exercise: (ConnectorApiFixture, ConnectorModel) -> Unit) =
        withDirectory(awaitCalendar = true) { fixture, model ->
            tag(CAL_TAG).performClick()
            await("Permission update required")
            exercise(fixture, model)
        }

    private fun withDirectory(
        listWidth: Int? = null,
        restoration: StateRestorationTester? = null,
        awaitCalendar: Boolean = false,
        configure: (ConnectorApiFixture) -> Unit = {},
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture().use { fixture ->
            val store = ViewModelStore()
            configure(fixture)
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        store,
                        viewModelFactory {
                            initializer {
                                ConnectorModel(fixture.service, { true }) {
                                    throw AssertionError("Unexpected session failure", it)
                                }
                            }
                        },
                    )[ConnectorModel::class]
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            try {
                val content: @Composable () -> Unit = {
                    OkouTheme(false) {
                        WorkspaceHubStandalone(
                            WorkspaceSearchType.Connectors,
                            connectors = model,
                            listWidth = listWidth,
                            onClose = {},
                        )
                    }
                }
                if (restoration == null) compose.setContent(content)
                else restoration.setContent(content)
                if (awaitCalendar) await("Google Calendar")
                exercise(fixture, model)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    compose.runOnUiThread { store.clear() }
                    compose.waitUntil(10_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }

    private fun withKeyboard(recreate: Boolean = true, exercise: () -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.setInTouchMode(false)
        try {
            if (recreate) compose.activityRule.scenario.recreate()
            exercise()
        } finally {
            inst.resetInTouchMode()
        }
    }
}
