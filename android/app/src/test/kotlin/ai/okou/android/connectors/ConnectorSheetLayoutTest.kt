package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.connectors.R as ConnectorsR
import android.content.Intent
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorDirectoryLayoutTest : ActivityComposeFixture() {
    private val skeletonTag = "connector-directory-skeleton-row"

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

    @Test
    fun searchSkeletonWaitsForDispatchAndDisappearsWhenTheReadIsRetired() =
        compose.withConnectorHub(snapshotClock = TestTimeSource()) { fixture, model ->
            val row = hasTestTag("connector-$CONNECTOR_CALENDAR")
            waitAny(row)
            val search = tag("chat_search_query")
            val searchBar = tag("chat_search_bar")
            val filter = node(hasContentDescription("Filter connectors"))
            val skeletons = compose.onAllNodesWithTag(skeletonTag)
            val searchBounds = searchBar.bounds()
            val filterBounds = filter.bounds()
            assertEquals(filterBounds.right, node(row).bounds().right)
            filter
                .assertWidthIsEqualTo(48.dp)
                .assertHeightIsEqualTo(48.dp)
                .assertTouchWidthIsEqualTo(48.dp)
                .assertTouchHeightIsEqualTo(48.dp)
            tag("search_type_Connectors")
                .assertHeightIsAtLeast(32.dp)
                .assertTouchHeightIsEqualTo(48.dp)
            val fastReply = CountDownLatch(1)
            val slowReply = CountDownLatch(1)
            val mainLooper = shadowOf(Looper.getMainLooper())
            compose.runOnIdle {
                model.pause()
                fixture.discoveryGate = fastReply
            }
            compose.runWithManualClock {
                releaseLatches(fastReply, slowReply) {
                    search.performTextReplacement("calendar")
                    advance(320)
                    assertEquals("calendar", model.uiState.value.matches?.filter?.keyword)
                    skeletons.assertCountEquals(0)
                    compose.runOnUiThread { model.resume() }
                    mainLooper.idleFor(250, TimeUnit.MILLISECONDS)
                    checkNotNull(model.uiState.value.matches?.entries?.startedAt)
                    advanceAndExpect(112) { skeletons.assertCountEquals(0) }
                    fastReply.countDown()
                    waitMainIdle { model.uiState.value.matches?.entries?.data != null }
                    advanceAndExpect(64) { node(row).assertIsDisplayed() }
                    skeletons.assertCountEquals(0)
                    fixture.discoveryGate = slowReply
                    search.performTextReplacement("no matching service")
                    advance(48)
                    mainLooper.idleFor(250, TimeUnit.MILLISECONDS)
                    val pending = checkNotNull(model.uiState.value.matches)
                    assertEquals("no matching service", pending.filter.keyword)
                    checkNotNull(pending.entries.startedAt)
                    advanceAndExpect(224) { skeletons.assertCountEquals(0) }
                    advanceAndExpect(64) { skeletons.assertCountEquals(3) }
                    assertEquals(searchBounds, searchBar.bounds())
                    assertEquals(filterBounds, filter.bounds())
                    compose.runOnUiThread { model.pause() }
                    advanceAndExpect(48) { skeletons.assertCountEquals(0) }
                }
            }
        }

    @Test
    fun coldConnectedCategoryWaitsForBothReadsAndKeepsItsSkeleton() {
        val overview = CountDownLatch(1)
        val category = CountDownLatch(1)
        val clock = TestTimeSource()
        compose.withConnectorHub(
            snapshotClock = clock,
            configure = { it.overviewReplyGate = overview },
        ) { fixture, model ->
            val row = hasTestTag("connector-$CONNECTOR_CALENDAR")
            waitMainIdle { model.uiState.value.browse.data != null }
            clock += 1.seconds
            selectConnectedOnlyFilter()
            val meetings = text("Meetings").assertIsDisplayed()
            fixture.discoveryGate = category
            val skeletons = compose.onAllNodesWithTag(skeletonTag)
            compose.runWithManualClock {
                releaseLatches(overview, category) {
                    meetings.performClick()
                    advance(64)
                    checkNotNull(model.uiState.value.matches?.entries?.startedAt)
                    skeletons.assertCountEquals(0)
                    advanceAndExpect(288) { skeletons.assertCountEquals(3) }
                    category.countDown()
                    waitMainIdle { model.uiState.value.matches?.entries?.data != null }
                    advanceAndExpect(64) { skeletons.assertCountEquals(3) }
                    overview.countDown()
                    waitMainIdle { model.uiState.value.connected.data != null }
                    advanceAndExpect(64) { node(row).assertIsDisplayed() }
                    skeletons.assertCountEquals(0)
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun directorySkeletonAndConnectedRowsUseNativeListGeometry() {
        val discovery = CountDownLatch(1)
        compose.withConnectorHub({
            it.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            it.discoveryGate = discovery
        }) { _, _ ->
            releaseLatches(discovery) {
                compose.waitTag(skeletonTag)
                val skeleton = compose.onAllNodesWithTag(skeletonTag)[0]
                skeleton.assertHeightIsEqualTo(72.dp)
                val searchBar = tag("chat_search_bar").bounds()
                val skeletonBounds = skeleton.bounds()
                assertEquals(16.dp, skeletonBounds.left)
                assertEquals(searchBar.right, skeletonBounds.right)
                val matcher = hasTestTag("workspace_tool_skeleton_text") and inTag(skeletonTag)
                val bars = compose.onAllNodes(matcher, useUnmergedTree = true)
                bars.assertCountEquals(6)
                bars[0].assertHeightIsEqualTo(OkouControl.skeletonLine)
                bars[1].assertHeightIsEqualTo(OkouControl.skeletonLine)
            }
            val rowTag = "connector-$CONNECTOR_CALENDAR"
            val connectedRowInitial = tag(rowTag)
            val confirmedRow = hasTestTag(rowTag) and hasText("1 account connected")
            waitAny(confirmedRow)
            val connectedBounds = text("Connected").bounds()
            val recommendedBounds = text("Recommended").bounds()
            val tabTouchBottom =
                with(compose.density) {
                    tag("search_type_Connectors")
                        .fetchSemanticsNode()
                        .touchBoundsInRoot
                        .bottom
                        .toDp()
                }
            val searchBar = tag("chat_search_bar").bounds()
            tag("connector-new-custom").assertDisplayedAndEnabled()
            val newLabelBounds = unmergedText("New").bounds()
            val initialRowBounds = connectedRowInitial.bounds()
            assertEquals(16.dp, connectedBounds.left)
            // The New label ends on the search bar's edge, within a pixel of rounding.
            assertEquals(searchBar.right.value, newLabelBounds.right.value, 1f)
            assertTrue(connectedBounds.top > tabTouchBottom)
            assertTrue(initialRowBounds.top > connectedBounds.bottom)
            assertTrue(initialRowBounds.top - tabTouchBottom >= 48.dp)
            assertTrue(recommendedBounds.top > initialRowBounds.bottom)
            connectedRowInitial.assertHeightIsAtLeast(72.dp)
            tag("connector-gmail").assertHeightIsAtLeast(72.dp)
            val filter = selectConnectedOnlyFilter()
            text("Meetings").performClick()
            filter.assert(stateDesc("Connected only · Meetings"))
            tag("chat_search_query").performTextReplacement("calendar@example.com")
            waitAny(confirmedRow)
            assertMissing(unmergedText("查看日程、查找空闲时间和创建会议。"))
            tag(rowTag).assertHeightIsAtLeast(72.dp).performClick()
            val addAccount = compose.awaitNode(hasText("Add account"))
            val touchBounds = addAccount.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touchBounds.height >= with(compose.density) { 48.dp.toPx() })
            val action = addAccount.bounds()
            val accountRow = tag("connector-account-$CONNECTOR_CALENDAR_PRIMARY").bounds()
            val permissions = text("Permissions")
            val permissionsBounds = permissions.bounds()
            // The hero card's actions share one row inside its 20dp padding, at equal widths 8dp
            // apart, above the accounts card, which spans the same width as the hero card.
            assertEquals(accountRow.left + 20.dp, action.left)
            assertEquals(accountRow.right - 20.dp, permissionsBounds.right)
            assertEquals(action.top, permissionsBounds.top)
            assertEquals(action.width.value, permissionsBounds.width.value, 1f)
            assertEquals((action.right + 8.dp).value, permissionsBounds.left.value, 1f)
            assertTrue(with(compose.density) { touchBounds.bottom.toDp() } < accountRow.top)
            assertTrue(
                permissions.fetchSemanticsNode().touchBoundsInRoot.height >=
                    with(compose.density) { 48.dp.toPx() },
            )
        }
    }

    private fun selectConnectedOnlyFilter(): SemanticsNodeInteraction {
        val filter = node(hasContentDescription("Filter connectors"))
        clickThrough(filter, text("Connected only"))
        filter.performClick()
        return filter
    }
}

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorSheetLayoutTest : ActivityComposeFixture() {
    private val sheetTag = "connector-sheet"
    private val inputTag = "connector-input"
    private val refreshFeedback = hasText("Couldn’t refresh. Showing the last loaded connectors.")

    @Test
    fun deviceSetupUsesACurrentChoiceAndWaitsAfterOpeningTheProvider() =
        compose.withConnectorHub(
            includeGrantExamples = true,
            requireDeviceEnvironment = true,
            configure = { it.devicePollInterval = 1 },
        ) { fixture, model ->
            openServiceConnect("Device authorization", "Device authorization sample")
            val submit = text("Continue to provider")
            submit.assertIsNotEnabled()
            text("Live workspace").assertHeightIsAtLeast(56.dp).performClick().assertIsSelected()
            submit.assertIsEnabled()
            fixture.offerLiveDeviceEnvironment = false
            compose.runOnIdle { model.resume() }
            waitGone(hasText("Live workspace"))
            submit.assertIsNotEnabled()
            text("Test workspace").performClick().assertIsSelected()
            submit.assertEnabledAndClick()
            compose.waitText(CONNECTOR_EXAMPLE_DEVICE_CODE)
            assertEquals(1, fixture.deviceStartRequests.get())

            val footer = inTag("connector-authorization-actions")
            val browserError = "Couldn’t open a browser."
            compose.waitForIdle()
            withCheckedActivities(compose.activity.application) {
                submit.assertEnabledAndClick()
                assertDisplayed(
                    node(hasText(browserError) and footer),
                    text(CONNECTOR_EXAMPLE_DEVICE_CODE),
                )
                assertEquals(0, fixture.devicePollRequests.get())
            }
            fixture.devicePollStatus = "denied"
            submit.assertEnabledAndClick()
            val denial = "The provider denied authorization."
            compose.waitText(denial)
            assertMissing(browserError, CONNECTOR_EXAMPLE_DEVICE_CODE)
            compose.onAllNodes(hasText(denial)).assertCountEquals(1)
            node(hasText(denial) and footer).assertIsDisplayed().assert(politeLiveRegion)
            node(hasText("Continue to provider") and footer)
                .assertIsDisplayed()
                .assertEnabledAndClick()
            compose.waitText(CONNECTOR_EXAMPLE_DEVICE_CODE)
            assertMissing(denial)
            assertEquals(2, fixture.deviceStartRequests.get())
            checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            val touchBounds = submit.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touchBounds.height >= with(compose.density) { 48.dp.toPx() })
            val code = text(CONNECTOR_EXAMPLE_DEVICE_CODE)
            val codeBounds = code.bounds()
            val actionBounds = submit.bounds()
            val poll = CountDownLatch(1)
            val account = CountDownLatch(1)
            fixture.devicePollStatus = "complete"
            fixture.devicePollReplyGate = poll
            fixture.deviceAccountReplyGate = account
            releaseLatches(poll, account) {
                submit.assertEnabledAndClick()
                val waiting = "Waiting for authorization…"
                compose.waitText(waiting)
                assertEquals(actionBounds, text(waiting).assertIsNotEnabled().bounds())
                code.assertIsDisplayed()
                text("Cancel").assertIsEnabled()
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(CONNECTOR_AUTHORIZATION_URL, intent.dataString)
                assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
                poll.signalAndAwait { waitIdle { fixture.deviceAccountReadStarted.count == 0L } }
                assertStableChecking(code to codeBounds, checkingBounds = actionBounds)
                text("Cancel").assertIsNotEnabled()
            }
            compose.waitGoneTag(sheetTag)
            compose.waitText("Device account")
            assertEquals(2, fixture.devicePollRequests.get())
        }

    @Test
    fun directAuthorizationKeepsTheFormThroughAccountConfirmation() =
        compose.withConnectorHub(includeGrantExamples = true) { fixture, _ ->
            openServiceConnect("Manual setup", "Manual setup sample")
            compose.waitTag(inputTag)
            val field = compose.onAllNodesWithTag(inputTag)[0]
            val submit = node(hasText("Connect account") and inTag(sheetTag))
            submit.assertIsNotEnabled()
            field.performTextReplacement("Example workspace")
            val bounds = submit.bounds()
            val fieldBounds = field.bounds()
            val grant = CountDownLatch(1)
            val account = CountDownLatch(1)
            fixture.manualReplyGate = grant
            fixture.manualAccountReplyGate = account
            releaseLatches(grant, account) {
                submit.assertIsEnabled().clickAndExpect { compose.waitText("Checking…") }
                assertStableChecking(field to fieldBounds, checkingBounds = bounds)
                grant.signalAndAwait { waitIdle { fixture.manualAccountReadStarted.count == 0L } }
                assertStableChecking(field to fieldBounds, checkingBounds = bounds)
                field.assertTextContains("Example workspace")
            }
            compose.waitGoneTag(sheetTag)
            compose.waitText("Example workspace")
            assertEquals(1, fixture.manualRequests.get())
        }

    @Test
    fun externalCodeKeepsTheFieldAndActionsThroughValidationAndReceiptReadback() =
        compose.withConnectorHub(includeGrantExamples = true) { fixture, _ ->
            openExternalCodeForm()
            val field = tag(inputTag)
            val cancel = text("Cancel")
            val confirm = text("Confirm code")
            val cancelBounds = cancel.bounds()
            confirm.assertIsNotEnabled()
            field.performTextReplacement(" " + "x".repeat(CONNECTOR_EXTERNAL_CODE_LIMIT) + " ")
            confirm.assertIsEnabled()
            val limitBounds = field.bounds()
            field.performTextReplacement("x".repeat(CONNECTOR_EXTERNAL_CODE_LIMIT + 1) + " ")
            field.assertError("Maximum code length is ${CONNECTOR_EXTERNAL_CODE_LIMIT}.")
            confirm.assertIsNotEnabled()
            assertEquals(limitBounds, field.bounds())
            field.performTextReplacement("invalid-fixture-code")
            val rejectionBounds = field.bounds()
            confirm.assertEnabledAndClick()
            val failure = "Code verification failed."
            compose.waitText(failure)
            field.assertError(failure)
            assertEquals(rejectionBounds, field.bounds())
            assertEquals(cancelBounds, cancel.bounds())
            fixture.loseFirstExternalCodeReply = true
            val codeReplyGate = CountDownLatch(1)
            val accountReplyGate = CountDownLatch(1)
            fixture.externalCodeReplyGate = codeReplyGate
            fixture.externalAccountReplyGate = accountReplyGate
            releaseLatches(codeReplyGate, accountReplyGate) {
                field.performTextReplacement("  $CONNECTOR_EXAMPLE_EXTERNAL_CODE  ")
                val fieldBounds = field.bounds()
                confirm.assertEnabledAndClick()
                compose.waitUntil(10_000) { fixture.externalCodeRequests.get() == 2 }
                assertStableChecking(field to fieldBounds, cancel to cancelBounds)
                codeReplyGate.countDown()
                val check = "Check authorization"
                compose.waitText(check)
                assertDisplayed("The outcome is still unconfirmed.")
                text(check).assertEnabledAndClick()
                waitIdle { fixture.externalAccountReadStarted.count == 0L }
                assertStableChecking(field to fieldBounds, cancel to cancelBounds)
            }
            compose.waitGoneTag(sheetTag)
            assertDisplayed("Verified account")
            assertEquals(3, fixture.externalCodeRequests.get())
        }

    @Test
    fun externalCodeChecksTheOriginalAttemptAfterTheFormIsRecreated() {
        val restoration = StateRestorationTester(compose)
        compose.withConnectorHub(includeGrantExamples = true, restoration = restoration) {
            fixture,
            _ ->
            openExternalCodeForm()
            fixture.loseFirstExternalCodeReply = true
            fixture.externalCodeStillCompleting = true
            val accountReplyGate = CountDownLatch(1)
            fixture.externalAccountReplyGate = accountReplyGate
            releaseLatches(accountReplyGate) {
                tag(inputTag).performTextReplacement(CONNECTOR_EXAMPLE_EXTERNAL_CODE)
                text("Confirm code").performClick()
                val pending = "The outcome is still unconfirmed."
                compose.waitText(pending)
                restoration.emulateSavedInstanceStateRestore()
                compose.waitText(pending)
                val check = text("Check authorization")
                check.assertEnabledAndClick()
                waitIdle { fixture.externalCodeRequests.get() == 2 }
                compose.waitText(pending)
                fixture.externalCodeStillCompleting = false
                check.assertEnabledAndClick()
                waitIdle { fixture.externalAccountReadStarted.count == 0L }
                restoration.emulateSavedInstanceStateRestore()
                compose.waitText("Checking…")
                tag(inputTag).assertIsDisplayed()
                text("Checking…").assertIsNotEnabled()
            }
            compose.waitGoneTag(sheetTag)
            assertDisplayed("Verified account")
            assertEquals(3, fixture.externalCodeRequests.get())
        }
    }

    @Test
    fun dismissedExternalReceiptKeepsCheckingWithoutReopeningTheForm() {
        val restoration = StateRestorationTester(compose)
        val clock = TestTimeSource()
        compose.withConnectorHub(
            includeGrantExamples = true,
            restoration = restoration,
            clock = clock,
        ) { fixture, _ ->
            dismissPendingReceipt(fixture)
            withAccountsGate(fixture) {
                clock += 30.seconds
                restoration.emulateSavedInstanceStateRestore()
                assertDisplayedWithout(tag("connector-detail"), tag(sheetTag))
                fixture.failAccountReads = false
            }
            compose.waitText("Verified account")
            assertMissing(tag(sheetTag))
            assertEquals(1, fixture.externalCodeRequests.get())
        }
    }

    @Test
    @KeyboardInput
    fun dismissedAuthorizationReturnsFocusWhenTheAccountIsVerified() {
        verifyDismissedReceipt { text("Add account").assertIsFocused() }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun verificationKeepsFocusInSearchAfterLeavingTheConnectorDetail() {
        verifyDismissedReceipt(
            listWidth = 344,
            whilePending = {
                tag("chat_search_query").assertIsNotFocused().focus().assertIsFocused()
            },
        ) {
            tag("chat_search_query").assertIsFocused()
            text("Add account").assertIsNotFocused()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w760dp-h892dp")
    fun bottomSheetUsesAvailableSpaceAndKeepsActionsBelowTheScrollBody() =
        assertLongSheetFooter(expectedWidth = 640.dp, bottomGap = 22.dp, minHeight = 760.dp)

    @Test
    fun firstAccountReadFailureStaysInTheSectionUntilRecovery() =
        compose.withConnectorHub({
            it.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            it.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            it.accountRetryAfterSeconds = 0
            it.failAccountReads = true
        }) { fixture, model ->
            waitAndClick("Google Calendar")
            val failure = "Couldn’t load"
            compose.waitText(failure)
            assertDisplayed("Google Calendar", "Accounts")
            val permissions = text("Permissions").assertIsEnabled()
            assertMissing("Couldn’t load accounts.", "Connect")

            fixture.failAccountReads = false
            compose.pauseAndResume(model)
            compose.waitText("Connect")
            text("Connect").assertIsEnabled()
            assertMissing(text(failure))
            permissions.assertIsEnabled()
        }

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
    fun permissionRefreshFeedbackKeepsThePageContentInPlace() =
        compose.withConnectorHub { fixture, model ->
            openCalendarPermissions()
            val ready = "读取日历与日程"
            compose.waitText(ready)
            val apply = text("Apply").assertIsDisplayed()
            val applyBounds = apply.bounds()
            val permission = text(ready)
            val permissionBounds = permission.bounds()
            fixture.failPermissionReads = true
            compose.pauseAndResume(model)
            waitAny(refreshFeedback)
            assertEquals(applyBounds, apply.bounds())
            assertEquals(permissionBounds, permission.bounds())
            clickBackAndExpect { assertDisplayed("Permissions") }
        }

    @Test
    fun restoringTheRenameKeepsInvalidInputAndReturnsToTheSameAccount() {
        val restoration = StateRestorationTester(compose)
        compose.withConnectorHub(restoration = restoration) { fixture, _ ->
            openCalendarRename()
            val input = tag(inputTag)
            val selection = TextRange(1, 2)
            input.performClick().performTextReplacement("   ")
            input.performTextInputSelection(selection)
            restoration.emulateSavedInstanceStateRestore()
            input.assertSelection(selection)
            assertDisplayed("Enter an account name.")
            text("Save").assertIsNotEnabled()
            text("Cancel").performClick()
            val rename = hasText("Rename") and isEnabled()
            val panel = inTag(sheetTag)
            node(hasText("工作日历") and panel).assertIsDisplayed()
            awaitAnyMatch(rename).performClick()
            input.assertTextContains("工作日历").performTextReplacement("  Team calendar  ")
            text("Save").assertEnabledAndClick()
            awaitAnyMatch(hasText("Team calendar") and panel).assertIsDisplayed()
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    fun confirmedReadsAdoptThePristineNameAndPreserveADirtySelection() =
        compose.withConnectorHub { fixture, _ ->
            openCalendarRename()
            val input = tag(inputTag).performClick()
            val selection = TextRange(1, 3)
            val save = text("Save")
            fun refreshName(name: String) {
                compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                fixture.setAccountName(CONNECTOR_CALENDAR_PRIMARY, name)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                waitAny(
                    hasTestTag("connector-account-$CONNECTOR_CALENDAR_PRIMARY") and hasText(name),
                )
            }
            input.performTextInputSelection(selection)
            refreshName("Shared calendar")
            waitAny(hasTestTag(inputTag) and hasText("Shared calendar"))
            input.assertSelection(selection)
            save.assertIsNotEnabled()
            input.performTextReplacement("Edited calendar")
            input.performTextInputSelection(selection)
            refreshName("Remote calendar")
            input.assertTextContains("Edited calendar").assertSelection(selection)
            save.assertIsEnabled()
            assertEquals(0, fixture.renameRequests.get())
        }

    @Test
    fun aRejectedRenameKeepsTheDraftWithFieldFeedback() =
        compose.withConnectorHub(configure = { it.rejectRename = true }) { fixture, _ ->
            openCalendarRename()
            val input = tag(inputTag).performClick()
            val draft = "Meeting calendar"
            val selection = TextRange(0, 7)
            val save = text("Save")
            val message = "Couldn’t save. Your changes are kept."
            input.performTextReplacement(draft)
            input.performTextInputSelection(selection)
            val saveBounds = save.bounds()
            save.clickAndExpect { compose.waitText(message) }
            input.assertTextContains(draft).assertError(message).assertSelection(selection)
            save.assertIsEnabled()
            assertEquals(saveBounds, save.bounds())
            assertEquals(1, fixture.renameRequests.get())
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
    fun disconnectBlocksConfirmationAfterZeroUntilTheOpenDialogRecovers() =
        compose.withConnectorHub { fixture, model ->
            val inConfirm = hasAnyAncestor(isDialog()) and !inTag(sheetTag)
            val confirm = hasText("Disconnect account") and inConfirm
            val error = "Couldn’t check where this account is used."
            fixture.impactCount = 0
            openCalendarAccount()
            awaitAnyMatch(hasText("Disconnect account") and isEnabled()).performClick()
            waitAny(confirm and isEnabled())
            assertMissing("0 chats have explicitly selected this account.")

            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            fixture.failImpactReads = true
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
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

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h440dp")
    fun shortAccountRenameKeepsTheFieldAndFooterReachable() =
        compose.withConnectorHub { fixture, _ ->
            openCalendarRename()
            val rename = hasText("Rename") and isEnabled()
            val panel = tag(sheetTag).assertWidthIsEqualTo(820.dp)
            node(hasContentDescription("Back") and inTag(sheetTag)).assertIsDisplayed()
            val input = tag(inputTag).assertIsDisplayed().assertHeightIsAtLeast(56.dp)
            val cancel = text("Cancel")
            val footer = cancel.displayedBounds()
            assertEquals(12.dp, panel.bounds().bottom - footer.bottom)
            val save = text("Save").assertIsNotEnabled()
            input.replaceTextAndExpect("   ") { save.assertIsNotEnabled() }
            input.replaceTextAndExpect("Renamed calendar") { save.assertIsEnabled() }
            assertEquals(footer, cancel.bounds())
            cancel.clickAndExpect { node(rename).assertIsDisplayed() }
            assertEquals(0, fixture.renameRequests.get())
        }

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h440dp")
    fun shortAuthorizationUsesFullWidthAndACompactFooter() =
        assertLongSheetFooter(expectedWidth = 820.dp, bottomGap = 12.dp)

    private fun assertStableChecking(
        vararg pinned: Pair<SemanticsNodeInteraction, DpRect>,
        checkingBounds: DpRect? = null,
    ) {
        val checking = text("Checking…").assertIsNotEnabled()
        if (checkingBounds != null) assertEquals(checkingBounds, checking.bounds())
        pinned.forEach { (target, expected) -> assertEquals(expected, target.bounds()) }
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

    private fun openServiceConnect(query: String, service: String) {
        tag("chat_search_query").replaceTextAndExpect(query) { waitAndClick(service) }
        compose
            .awaitNode(hasText("Connect") and isEnabled())
            .focus(assertSuccess = false)
            .performClick()
    }

    private fun openExternalCodeForm() {
        openServiceConnect("External code", "External code sample")
        text("Continue to provider").clickAndExpect { compose.waitTag(inputTag) }
    }

    private fun dismissPendingReceipt(fixture: ConnectorApiFixture) {
        openExternalCodeForm()
        fixture.failAccountReads = true
        fixture.accountRetryAfterSeconds = 30
        tag(inputTag).performTextReplacement(CONNECTOR_EXAMPLE_EXTERNAL_CODE)
        text("Confirm code").clickAndExpect { compose.waitText("Check authorization") }
        text("Cancel").assertIsEnabled().clickAndExpect { compose.waitGoneTag(sheetTag) }
    }

    private fun verifyDismissedReceipt(
        listWidth: Int? = null,
        whilePending: () -> Unit = {},
        afterVerification: () -> Unit,
    ) {
        val clock = TestTimeSource()
        compose.withConnectorHub(
            includeGrantExamples = true,
            listWidth = listWidth,
            clock = clock,
        ) { fixture, model ->
            dismissPendingReceipt(fixture)
            text("Connect").assertIsNotEnabled().assert(!isFocused())
            whilePending()
            fixture.failAccountReads = false
            clock += 30.seconds
            compose.pauseAndResume(model)
            compose.waitText("Verified account")
            compose.awaitNode(hasText("Add account") and isEnabled())
            assertMissing(tag(sheetTag))
            afterVerification()
        }
    }

    private fun waitAndClick(label: String) {
        compose.awaitNode(hasText(label)).performClick()
    }

    private fun SemanticsNodeInteraction.assertSelection(selection: TextRange) =
        assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection))

    private fun SemanticsNodeInteraction.assertError(message: String) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, message))

    private fun assertLongSheetFooter(expectedWidth: Dp, bottomGap: Dp, minHeight: Dp? = null) {
        showLongSheet()
        val panel = tag(sheetTag).assertWidthIsEqualTo(expectedWidth)
        if (minHeight != null) panel.assertHeightIsAtLeast(minHeight)
        val actions = tag("sheet-actions")
        val footer = actions.displayedBounds()
        assertEquals(bottomGap, panel.bounds().bottom - footer.bottom)
        text("Permission 22").scrollAndAssertDisplayed()
        assertEquals(footer, actions.bounds())
    }

    private fun showLongSheet() = compose.setOkouContent {
        SettingsSheet(
            title = "Connector",
            onDismiss = {},
            modifier = Modifier.testTag(sheetTag),
            pinActions = true,
            animateSize = true,
            fullScreenInShortWindow = true,
            actions = {
                Box(Modifier.fillMaxWidth().testTag("sheet-actions")) { ConnectorCloseAction({}) }
            },
        ) {
            repeat(22) { index -> Text("Permission ${index + 1}", Modifier.height(48.dp)) }
        }
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConnectorDetailLoadingTest : ActivityComposeFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun accountPlaceholderStaysVisibleWhenColdStartYieldsToAnAccountRead() {
        val state = mutableStateOf(ConnectorUiState())
        val entry = ConnectorEntry("sample", "Sample", "Sample service", null, null, null)
        val method =
            ConnectorAuthMethod("token", "API token", grantKind = ConnectorAuthGrantKind.Manual)
        val detail = ConnectorServiceDetail(entry, listOf(method), hasPermissions = true)
        compose.withConnectorHost(
            content = { model ->
                val current = state.value
                ConnectorDetails(
                    model = model.takeIf { current.target != null },
                    state = current,
                    preview = null,
                    wide = false,
                    announcements = remember { PaneReadAnnouncements() },
                )
            },
        ) { _, _ ->
            compose.runWithManualClock {
                val placeholder = unmergedTag("connector-account-skeleton")
                advanceAndExpect(ContentReadFeedbackDelayMillis + 32) {
                    placeholder.assertIsDisplayed()
                }
                val reading =
                    ConnectorUiState(
                        target = entry.target,
                        detail = ConnectorRead(detail),
                        accounts = ConnectorRead(startedAt = TestTimeSource().markNow()),
                    )
                fun show(next: ConnectorUiState) {
                    compose.runOnIdle { Snapshot.withMutableSnapshot { state.value = next } }
                    advanceFrame()
                }
                show(reading)
                text("Permissions").assertIsDisplayed()
                placeholder.assertIsDisplayed()
                text("Connect").assertDoesNotExist()
                show(reading.copy(accounts = ConnectorRead(emptyList())))
                placeholder.assertDoesNotExist()
                text("Connect").assertIsDisplayed()
            }
        }
    }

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
