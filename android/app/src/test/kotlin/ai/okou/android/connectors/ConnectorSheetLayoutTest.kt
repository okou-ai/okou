package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_EXAMPLE_DEVICE_CODE
import ai.okou.android.CONNECTOR_EXAMPLE_EXTERNAL_CODE
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.SettingsSheet
import ai.okou.android.TestOkouApplication
import ai.okou.android.advance
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.bounds
import ai.okou.android.desc
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.focus
import ai.okou.android.node
import ai.okou.android.press
import ai.okou.android.releaseLatches
import ai.okou.android.runWithManualClock
import ai.okou.android.setOkouContent
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.waitAny
import ai.okou.android.waitGone
import ai.okou.android.waitIdle
import ai.okou.android.waitMainIdle
import ai.okou.android.withCheckedActivities
import ai.okou.android.withTestFontScale
import ai.okou.android.withTouchModeDisabled
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal fun withAccountsGate(fixture: ConnectorApiFixture, block: () -> Unit) {
    val gate = CountDownLatch(1)
    fixture.accountsReplyGate = gate
    try {
        block()
    } finally {
        fixture.accountsReplyGate = null
        gate.countDown()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
internal class ConnectorSheetLayoutTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    private val sheetTag = "connector-sheet"
    private val inputTag = "connector-input"
    private val skeletonTag = "connector-directory-skeleton-row"
    private val refreshFeedback = hasText("Couldn’t refresh. Showing the last loaded connectors.")

    @Test
    @Config(qualifiers = "es-rES-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeTextConnectorScopesKeepFullLabelsAndAllowKeyboardNavigationToCategory() =
        withTouchModeDisabled {
            withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
                compose.withConnectorHub { _, _ ->
                    fun assertFullLabelVisible(label: String) {
                        val labelNode = text(label, useUnmergedTree = true)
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

    @Test
    fun searchSkeletonWaitsForDispatchAndDisappearsWhenTheReadIsRetired() {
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
                    advance(112)
                    skeletons.assertCountEquals(0)
                    fastReply.countDown()
                    waitMainIdle { model.uiState.value.matches?.entries?.data != null }
                    advance(64)
                    node(row).assertIsDisplayed()
                    skeletons.assertCountEquals(0)
                    fixture.discoveryGate = slowReply
                    search.performTextReplacement("no matching service")
                    advance(48)
                    mainLooper.idleFor(250, TimeUnit.MILLISECONDS)
                    val pending = checkNotNull(model.uiState.value.matches)
                    assertEquals("no matching service", pending.filter.keyword)
                    checkNotNull(pending.entries.startedAt)
                    advance(224)
                    skeletons.assertCountEquals(0)
                    advance(64)
                    skeletons.assertCountEquals(3)
                    assertEquals(searchBounds, searchBar.bounds())
                    assertEquals(filterBounds, filter.bounds())
                    compose.runOnUiThread { model.pause() }
                    advance(48)
                    skeletons.assertCountEquals(0)
                }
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
                    advance(288)
                    skeletons.assertCountEquals(3)
                    category.countDown()
                    waitMainIdle { model.uiState.value.matches?.entries?.data != null }
                    advance(64)
                    skeletons.assertCountEquals(3)
                    overview.countDown()
                    waitMainIdle { model.uiState.value.connected.data != null }
                    advance(64)
                    node(row).assertIsDisplayed()
                    skeletons.assertCountEquals(0)
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun directorySkeletonAndConnectedRowsUseNativeListGeometry() {
        val discovery = CountDownLatch(1)
        compose.withConnectorHub(
            configure = {
                it.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                it.discoveryGate = discovery
            },
        ) { _, _ ->
            releaseLatches(discovery) {
                compose.waitTag(skeletonTag)
                val skeleton = compose.onAllNodesWithTag(skeletonTag)[0]
                skeleton.assertHeightIsEqualTo(72.dp)
                val searchBar = tag("chat_search_bar").bounds()
                val skeletonBounds = skeleton.bounds()
                assertEquals(16.dp, skeletonBounds.left)
                assertEquals(searchBar.right, skeletonBounds.right)
                val bars =
                    compose.onAllNodes(
                        hasTestTag("workspace_tool_skeleton_text") and
                            hasAnyAncestor(hasTestTag(skeletonTag)),
                        useUnmergedTree = true,
                    )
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
            tag("connector-new-custom").assertIsDisplayed().assertIsEnabled()
            val newLabelBounds = text("New", useUnmergedTree = true).bounds()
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
            filter.assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Connected only · Meetings",
                ),
            )
            tag("chat_search_query").performTextReplacement("calendar@example.com")
            waitAny(confirmedRow)
            assertMissing(text("查看日程、查找空闲时间和创建会议。", useUnmergedTree = true))
            tag(rowTag).assertHeightIsAtLeast(72.dp).performClick()
            compose.waitText("Add account")
            val addAccount = text("Add account")
            val touchBounds = addAccount.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touchBounds.height >= with(compose.density) { 48.dp.toPx() })
            val action = addAccount.getUnclippedBoundsInRoot()
            val accountRow =
                compose
                    .onNodeWithTag("connector-account-$CONNECTOR_CALENDAR_PRIMARY")
                    .getUnclippedBoundsInRoot()
            val permissions = compose.onNodeWithText("Permissions")
            val permissionsBounds = permissions.getUnclippedBoundsInRoot()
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

    @Test
    fun deviceSetupUsesACurrentChoiceAndWaitsAfterOpeningTheProvider() {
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
            submit.assertIsEnabled().performClick()
            compose.waitText(CONNECTOR_EXAMPLE_DEVICE_CODE)
            assertEquals(1, fixture.deviceStartRequests.get())
            val footer = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            val browserError = "Couldn’t open a browser."
            compose.waitForIdle()
            withCheckedActivities(compose.activity.application) {
                submit.assertIsEnabled().performClick()
                assertDisplayed(
                    node(hasText(browserError) and footer),
                    text(CONNECTOR_EXAMPLE_DEVICE_CODE),
                )
                assertEquals(0, fixture.devicePollRequests.get())
            }
            fixture.devicePollStatus = "denied"
            submit.assertIsEnabled().performClick()
            val denial = "The provider denied authorization."
            compose.waitText(denial)
            assertMissing(text(browserError), text(CONNECTOR_EXAMPLE_DEVICE_CODE))
            compose.onAllNodes(hasText(denial)).assertCountEquals(1)
            node(hasText(denial) and footer)
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            node(hasText("Continue to provider") and footer)
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()
            compose.waitText(CONNECTOR_EXAMPLE_DEVICE_CODE)
            assertMissing(text(denial))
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
                submit.assertIsEnabled().performClick()
                val waiting = "Waiting for authorization…"
                compose.waitText(waiting)
                assertEquals(actionBounds, text(waiting).assertIsNotEnabled().bounds())
                code.assertIsDisplayed()
                text("Cancel").assertIsEnabled()
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(CONNECTOR_AUTHORIZATION_URL, intent.dataString)
                assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
                poll.countDown()
                waitIdle { fixture.deviceAccountReadStarted.count == 0L }
                assertStableChecking(code to codeBounds, checkingBounds = actionBounds)
                text("Cancel").assertIsNotEnabled()
            }
            compose.waitGoneTag(sheetTag)
            compose.waitText("Device account")
            assertEquals(2, fixture.devicePollRequests.get())
        }
    }

    @Test
    fun directAuthorizationKeepsTheFormThroughAccountConfirmation() {
        compose.withConnectorHub(includeGrantExamples = true) { fixture, _ ->
            openServiceConnect("Manual setup", "Manual setup sample")
            compose.waitTag(inputTag)
            val field = compose.onAllNodesWithTag(inputTag)[0]
            val submit = node(hasText("Connect account") and hasAnyAncestor(hasTestTag(sheetTag)))
            submit.assertIsNotEnabled()
            field.performTextReplacement("Example workspace")
            val bounds = submit.bounds()
            val fieldBounds = field.bounds()
            val grant = CountDownLatch(1)
            val account = CountDownLatch(1)
            fixture.manualReplyGate = grant
            fixture.manualAccountReplyGate = account
            releaseLatches(grant, account) {
                submit.assertIsEnabled().performClick()
                compose.waitText("Checking…")
                assertStableChecking(field to fieldBounds, checkingBounds = bounds)
                grant.countDown()
                waitIdle { fixture.manualAccountReadStarted.count == 0L }
                assertStableChecking(field to fieldBounds, checkingBounds = bounds)
                field.assertTextContains("Example workspace")
            }
            compose.waitGoneTag(sheetTag)
            compose.waitText("Example workspace")
            assertEquals(1, fixture.manualRequests.get())
        }
    }

    @Test
    fun externalCodeKeepsTheFieldAndActionsThroughValidationAndReceiptReadback() {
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
            confirm.assertIsEnabled().performClick()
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
                confirm.assertIsEnabled().performClick()
                compose.waitUntil(10_000) { fixture.externalCodeRequests.get() == 2 }
                assertStableChecking(field to fieldBounds, cancel to cancelBounds)
                codeReplyGate.countDown()
                val check = "Check authorization"
                compose.waitText(check)
                text("The outcome is still unconfirmed.").assertIsDisplayed()
                text(check).assertIsEnabled().performClick()
                waitIdle { fixture.externalAccountReadStarted.count == 0L }
                assertStableChecking(field to fieldBounds, cancel to cancelBounds)
            }
            compose.waitGoneTag(sheetTag)
            text("Verified account").assertIsDisplayed()
            assertEquals(3, fixture.externalCodeRequests.get())
        }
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
                check.assertIsEnabled().performClick()
                waitIdle { fixture.externalCodeRequests.get() == 2 }
                compose.waitText(pending)
                fixture.externalCodeStillCompleting = false
                check.assertIsEnabled().performClick()
                waitIdle { fixture.externalAccountReadStarted.count == 0L }
                restoration.emulateSavedInstanceStateRestore()
                compose.waitText("Checking…")
                tag(inputTag).assertIsDisplayed()
                text("Checking…").assertIsNotEnabled()
            }
            compose.waitGoneTag(sheetTag)
            text("Verified account").assertIsDisplayed()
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
            openExternalCodeForm()
            fixture.failAccountReads = true
            fixture.accountRetryAfterSeconds = 30
            tag(inputTag).performTextReplacement(CONNECTOR_EXAMPLE_EXTERNAL_CODE)
            text("Confirm code").performClick()
            compose.waitText("Check authorization")
            text("Cancel").assertIsEnabled().performClick()
            compose.waitGoneTag(sheetTag)
            withAccountsGate(fixture) {
                clock += 30.seconds
                restoration.emulateSavedInstanceStateRestore()
                tag("connector-detail").assertIsDisplayed()
                assertMissing(tag(sheetTag))
                fixture.failAccountReads = false
            }
            compose.waitText("Verified account")
            assertMissing(tag(sheetTag))
            assertEquals(1, fixture.externalCodeRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w760dp-h892dp")
    fun bottomSheetUsesAvailableSpaceAndKeepsActionsBelowTheScrollBody() =
        assertLongSheetFooter(expectedWidth = 640.dp, bottomGap = 22.dp, minHeight = 760.dp)

    @Test
    fun firstAccountReadFailureStaysInTheSectionUntilRecovery() {
        compose.withConnectorHub(
            configure = {
                it.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
                it.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                it.accountRetryAfterSeconds = 0
                it.failAccountReads = true
            },
        ) { fixture, model ->
            waitAndClick("Google Calendar")
            val failure = "Couldn’t load"
            compose.waitText(failure)
            assertDisplayed(text("Google Calendar"), text("Accounts"))
            val permissions = text("Permissions").assertIsEnabled()
            assertMissing(text("Couldn’t load accounts."), text("Connect"))
            fixture.failAccountReads = false
            compose.pauseAndResume(model)
            compose.waitText("Connect")
            text("Connect").assertIsEnabled()
            assertMissing(text(failure))
            permissions.assertIsEnabled()
        }
    }

    @Test
    fun permissionFirstReadFailureUsesThePageIllustrationAndKeepsBack() {
        compose.withConnectorHub(configure = { it.failPermissionReads = true }) { _, _ ->
            openCalendarPermissions()
            val failure = "Couldn’t load"
            compose.waitText(failure)
            val label = text(failure).assertIsDisplayed()
            val illustration =
                tag("content-read-failure-illustration", useUnmergedTree = true)
                    .assertWidthIsEqualTo(OkouControl.emptyStateMark)
            assertEquals(16.dp, label.bounds().top - illustration.bounds().bottom)
            desc("Back").assertIsEnabled().performClick()
            text("Permissions").assertIsDisplayed()
        }
    }

    @Test
    fun permissionRefreshFeedbackKeepsThePageContentInPlace() {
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
            desc("Back").performClick()
            text("Permissions").assertIsDisplayed()
        }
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
            text("Enter an account name.").assertIsDisplayed()
            text("Save").assertIsNotEnabled()
            text("Cancel").performClick()
            val rename = hasText("Rename") and isEnabled()
            val panel = hasAnyAncestor(hasTestTag(sheetTag))
            node(hasText("工作日历") and panel).assertIsDisplayed()
            waitAny(rename)
            node(rename).performClick()
            input.assertTextContains("工作日历").performTextReplacement("  Team calendar  ")
            text("Save").assertIsEnabled().performClick()
            val confirmedName = hasText("Team calendar") and panel
            waitAny(confirmedName)
            node(confirmedName).assertIsDisplayed()
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    fun confirmedReadsAdoptThePristineNameAndPreserveADirtySelection() {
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
    }

    @Test
    fun aLostRenameResponseKeepsTheDraftWithFieldFeedback() {
        compose.withConnectorHub(configure = { it.deferRenameCommit = true }) { fixture, _ ->
            openCalendarRename()
            val input = tag(inputTag).performClick()
            val draft = "Meeting calendar"
            val selection = TextRange(0, 7)
            val save = text("Save")
            val message = "Couldn’t save. Your changes are kept."
            input.performTextReplacement(draft)
            input.performTextInputSelection(selection)
            val saveBounds = save.bounds()
            save.performClick()
            compose.waitText(message)
            input.assertTextContains(draft).assertError(message).assertSelection(selection)
            save.assertIsEnabled()
            assertEquals(saveBounds, save.bounds())
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    fun accountRefreshFeedbackKeepsTheRenameDraftAndDoesNotReplayOnReturn() {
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
            input.performTextReplacement(updatedDraft)
            input.assertTextContains(updatedDraft)
            text("Cancel").performClick()
            node(rename).assertIsDisplayed()
            assertMissing(node(refreshFeedback))
        }
    }

    @Test
    fun cancellingDisconnectDoesNotReplayAccountRefreshFeedback() {
        compose.withConnectorHub { fixture, model ->
            openCalendarAccount()
            val disconnect = hasText("Disconnect account") and isEnabled()
            waitAny(disconnect)
            fixture.accountRetryAfterSeconds = 0
            fixture.failAccountReads = true
            compose.runOnIdle { model.resume() }
            waitAny(refreshFeedback)
            node(refreshFeedback).assertIsDisplayed()
            node(disconnect).performClick()
            text("Disconnect account?").assertIsDisplayed()
            assertMissing(node(refreshFeedback))
            text("Cancel").performClick()
            node(disconnect).assertIsDisplayed()
            assertMissing(node(refreshFeedback))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h440dp")
    fun shortAccountRenameKeepsTheFieldAndFooterReachable() {
        compose.withConnectorHub { fixture, _ ->
            openCalendarRename()
            val rename = hasText("Rename") and isEnabled()
            val panel = tag(sheetTag).assertWidthIsEqualTo(820.dp)
            node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag(sheetTag)))
                .assertIsDisplayed()
            val input = tag(inputTag).assertIsDisplayed().assertHeightIsAtLeast(56.dp)
            val cancel = text("Cancel")
            val footer = cancel.assertIsDisplayed().bounds()
            assertEquals(12.dp, panel.bounds().bottom - footer.bottom)
            val save = text("Save").assertIsNotEnabled()
            input.performTextReplacement("   ")
            save.assertIsNotEnabled()
            input.performTextReplacement("Renamed calendar")
            save.assertIsEnabled()
            assertEquals(footer, cancel.bounds())
            cancel.performClick()
            node(rename).assertIsDisplayed()
            assertEquals(0, fixture.renameRequests.get())
        }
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
        val rename = hasText("Rename") and isEnabled()
        waitAny(rename)
        node(rename).performClick()
    }

    private fun openCalendarAccount() {
        waitAndClick("Google Calendar")
        val account = "connector-account-$CONNECTOR_CALENDAR_PRIMARY"
        compose.waitTag(account)
        tag(account).performClick()
    }

    private fun openCalendarPermissions() {
        waitAndClick("Google Calendar")
        waitAndClick("Permissions")
    }

    private fun openServiceConnect(query: String, service: String) {
        tag("chat_search_query").performTextReplacement(query)
        waitAndClick(service)
        waitAndClick("Connect")
    }

    private fun openExternalCodeForm() {
        openServiceConnect("External code", "External code sample")
        text("Continue to provider").performClick()
        compose.waitTag(inputTag)
    }

    private fun selectConnectedOnlyFilter(): SemanticsNodeInteraction {
        val filter = node(hasContentDescription("Filter connectors"))
        filter.performClick()
        text("Connected only").performClick()
        filter.performClick()
        return filter
    }

    private fun waitAndClick(label: String) {
        compose.waitText(label)
        text(label).performClick()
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
        val footer = actions.assertIsDisplayed().bounds()
        assertEquals(bottomGap, panel.bounds().bottom - footer.bottom)
        text("Permission 22").performScrollTo().assertIsDisplayed()
        assertEquals(footer, actions.bounds())
    }

    private fun showLongSheet() {
        compose.setOkouContent(dark = false) {
            SettingsSheet(
                title = "Connector",
                onDismiss = {},
                modifier = Modifier.testTag(sheetTag),
                pinActions = true,
                animateSize = true,
                fullScreenInShortWindow = true,
                actions = {
                    Box(Modifier.fillMaxWidth().testTag("sheet-actions")) {
                        ConnectorCloseAction({})
                    }
                },
            ) {
                repeat(22) { index -> Text("Permission ${index + 1}", Modifier.height(48.dp)) }
            }
        }
    }
}
