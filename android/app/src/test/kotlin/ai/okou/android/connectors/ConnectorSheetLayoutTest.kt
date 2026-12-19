package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_EXAMPLE_DEVICE_CODE
import ai.okou.android.CONNECTOR_EXAMPLE_EXTERNAL_CODE
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.OkouTheme
import ai.okou.android.SettingsSheet
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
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
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalTestApi::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ConnectorSheetLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val sheetTag = "connector-sheet"
    private val inputTag = "connector-input"
    private val skeletonTag = "connector-directory-skeleton-row"
    private val refreshFeedback = hasText("Couldn’t refresh. Showing the last loaded connectors.")

    @Test
    @Config(qualifiers = "es-rES-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeTextConnectorScopesKeepFullLabelsAndAllowKeyboardNavigationToCategory() {
        val originalScale = RuntimeEnvironment.getFontScale()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            withConnectorFixture { _, _ ->
                fun assertFullLabelVisible(label: String) {
                    val text = compose.onNodeWithText(label, useUnmergedTree = true)
                    val layouts = mutableListOf<TextLayoutResult>()
                    text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                        assertTrue(it(layouts))
                    }
                    val layout = layouts.single()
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
                        text.fetchSemanticsNode().boundsInRoot.width,
                        1f,
                    )
                }

                val connectors = compose.onNodeWithTag("search_type_Connectors").assertIsSelected()
                connectors.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                assertFullLabelVisible("Conectores")

                val computers = compose.onNodeWithTag("search_type_Computers")
                val filter = compose.onNode(hasContentDescription("Filtrar conectores"))
                connectors.performKeyInput { pressKey(Key.DirectionRight) }
                computers.assertIsFocused()
                assertFullLabelVisible("Equipos")
                connectors.assertIsSelected()

                computers.performKeyInput { pressKey(Key.DirectionRight) }
                filter.assertIsFocused()
                connectors.assertIsSelected()

                filter.performKeyInput { pressKey(Key.DirectionLeft) }
                connectors.assertIsSelected().assertIsFocused()
            }
        } finally {
            instrumentation.resetInTouchMode()
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun searchSkeletonWaitsForDispatchAndDisappearsWhenTheReadIsRetired() {
        withConnectorFixture(snapshotClock = TestTimeSource()) { fixture, model ->
            val row = hasTestTag("connector-$CONNECTOR_CALENDAR")
            waitMatcher(row)
            val search = compose.onNodeWithTag("chat_search_query")
            val searchBar = compose.onNodeWithTag("chat_search_bar")
            val filter = compose.onNode(hasContentDescription("Filter connectors"))
            val skeletons = compose.onAllNodesWithTag(skeletonTag)
            val searchBounds = searchBar.getUnclippedBoundsInRoot()
            val filterBounds = filter.getUnclippedBoundsInRoot()
            assertEquals(filterBounds.right, compose.onNode(row).getUnclippedBoundsInRoot().right)
            filter
                .assertWidthIsEqualTo(40.dp)
                .assertHeightIsEqualTo(40.dp)
                .assertTouchWidthIsEqualTo(48.dp)
                .assertTouchHeightIsEqualTo(48.dp)
            compose
                .onNodeWithTag("search_type_Connectors")
                .assertHeightIsAtLeast(32.dp)
                .assertTouchHeightIsEqualTo(48.dp)
            val fastReply = CountDownLatch(1)
            val slowReply = CountDownLatch(1)
            val mainLooper = shadowOf(Looper.getMainLooper())
            compose.runOnIdle {
                model.pause()
                fixture.discoveryGate = fastReply
            }
            withManualClock(fastReply, slowReply) {
                search.performTextReplacement("calendar")
                compose.mainClock.advanceTimeBy(320)
                assertEquals("calendar", model.uiState.value.matches?.filter?.keyword)
                skeletons.assertCountEquals(0)

                compose.runOnUiThread { model.resume() }
                mainLooper.idleFor(250, TimeUnit.MILLISECONDS)
                checkNotNull(model.uiState.value.matches?.entries?.startedAt)
                compose.mainClock.advanceTimeBy(112)
                skeletons.assertCountEquals(0)
                fastReply.countDown()
                waitMain { model.uiState.value.matches?.entries?.data != null }
                compose.mainClock.advanceTimeBy(64)
                compose.onNode(row).assertIsDisplayed()
                skeletons.assertCountEquals(0)

                fixture.discoveryGate = slowReply
                search.performTextReplacement("no matching service")
                compose.mainClock.advanceTimeBy(48)
                mainLooper.idleFor(250, TimeUnit.MILLISECONDS)
                val pending = checkNotNull(model.uiState.value.matches)
                assertEquals("no matching service", pending.filter.keyword)
                checkNotNull(pending.entries.startedAt)
                compose.mainClock.advanceTimeBy(224)
                skeletons.assertCountEquals(0)
                compose.mainClock.advanceTimeBy(64)
                skeletons.assertCountEquals(3)
                assertEquals(searchBounds, searchBar.getUnclippedBoundsInRoot())
                assertEquals(filterBounds, filter.getUnclippedBoundsInRoot())

                compose.runOnUiThread { model.pause() }
                compose.mainClock.advanceTimeBy(48)
                skeletons.assertCountEquals(0)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun coldConnectedCategoryWaitsForBothReadsAndKeepsItsSkeleton() {
        val overview = CountDownLatch(1)
        val category = CountDownLatch(1)
        val clock = TestTimeSource()
        withConnectorFixture(
            snapshotClock = clock,
            setup = { it.overviewReplyGate = overview },
        ) { fixture, model ->
            val row = hasTestTag("connector-$CONNECTOR_CALENDAR")
            waitMain { model.uiState.value.browse.data != null }
            clock += 1.seconds
            selectConnectedOnlyFilter()
            val meetings = compose.onNodeWithText("Meetings and scheduling").assertIsDisplayed()
            fixture.discoveryGate = category
            val skeletons = compose.onAllNodesWithTag(skeletonTag)
            withManualClock(overview, category) {
                meetings.performClick()
                compose.mainClock.advanceTimeBy(64)
                checkNotNull(model.uiState.value.matches?.entries?.startedAt)
                skeletons.assertCountEquals(0)
                compose.mainClock.advanceTimeBy(288)
                skeletons.assertCountEquals(3)

                category.countDown()
                waitMain { model.uiState.value.matches?.entries?.data != null }
                compose.mainClock.advanceTimeBy(64)
                skeletons.assertCountEquals(3)

                overview.countDown()
                waitMain { model.uiState.value.connected.data != null }
                compose.mainClock.advanceTimeBy(64)
                compose.onNode(row).assertIsDisplayed()
                skeletons.assertCountEquals(0)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun directorySkeletonAndConnectedRowsUseNativeListGeometry() {
        val discovery = CountDownLatch(1)
        withConnectorFixture(
            setup = {
                it.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                it.discoveryGate = discovery
            },
        ) { _, _ ->
            try {
                waitMatcher(hasTestTag(skeletonTag))
                val skeleton = compose.onAllNodesWithTag(skeletonTag)[0]
                skeleton.assertHeightIsEqualTo(72.dp)
                val searchBar = compose.onNodeWithTag("chat_search_bar").getUnclippedBoundsInRoot()
                val skeletonBounds = skeleton.getUnclippedBoundsInRoot()
                assertEquals(16.dp, skeletonBounds.left)
                assertEquals(searchBar.right, skeletonBounds.right)
                val bars =
                    compose.onAllNodes(
                        hasTestTag("workspace_tool_skeleton_text") and
                            hasAnyAncestor(hasTestTag(skeletonTag)),
                        useUnmergedTree = true,
                    )
                bars.assertCountEquals(6)
                bars[0].assertHeightIsEqualTo(14.dp)
                bars[1].assertHeightIsEqualTo(14.dp)
            } finally {
                discovery.countDown()
            }

            val rowTag = "connector-$CONNECTOR_CALENDAR"
            val connectedRowInitial = compose.onNodeWithTag(rowTag)
            val confirmedRow = hasTestTag(rowTag) and hasText("1 account connected")
            waitMatcher(confirmedRow)
            val connectedBounds = compose.onNodeWithText("Connected").getUnclippedBoundsInRoot()
            val recommendedBounds = compose.onNodeWithText("Recommended").getUnclippedBoundsInRoot()
            val tabTouchBottom =
                with(compose.density) {
                    compose
                        .onNodeWithTag("search_type_Connectors")
                        .fetchSemanticsNode()
                        .touchBoundsInRoot
                        .bottom
                        .toDp()
                }
            val searchBar = compose.onNodeWithTag("chat_search_bar").getUnclippedBoundsInRoot()
            val newAction = compose.onNodeWithTag("connector-new-custom")
            newAction.assertIsDisplayed().assertIsEnabled()
            val newLabelBounds =
                compose.onNodeWithText("New", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals(16.dp, connectedBounds.left)
            assertEquals(searchBar.right, newLabelBounds.right)
            assertTrue(connectedBounds.top > tabTouchBottom)
            assertTrue(connectedRowInitial.getUnclippedBoundsInRoot().top > connectedBounds.bottom)
            assertTrue(
                connectedRowInitial.getUnclippedBoundsInRoot().top - tabTouchBottom >= 48.dp,
            )
            assertTrue(
                recommendedBounds.top > connectedRowInitial.getUnclippedBoundsInRoot().bottom,
            )
            connectedRowInitial.assertHeightIsAtLeast(72.dp)
            compose.onNodeWithTag("connector-gmail").assertHeightIsAtLeast(88.dp)
            val filter = selectConnectedOnlyFilter()
            compose.onNodeWithText("Meetings and scheduling").performClick()
            filter.assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Connected only · Meetings and scheduling",
                ),
            )
            compose
                .onNodeWithTag("chat_search_query")
                .performTextReplacement("calendar@example.com")
            waitMatcher(confirmedRow)
            val connectedRow = compose.onNodeWithTag(rowTag)
            compose.onNodeWithText("查看日程、查找空闲时间和创建会议。", useUnmergedTree = true).assertDoesNotExist()
            connectedRow.assertHeightIsAtLeast(72.dp).performClick()
            waitText("Add account")
            val addAccount = compose.onNodeWithText("Add account")
            val touchBounds = addAccount.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touchBounds.height >= with(compose.density) { 48.dp.toPx() })
            val action = addAccount.getUnclippedBoundsInRoot()
            val accountRow =
                compose
                    .onNodeWithTag("connector-account-$CONNECTOR_CALENDAR_PRIMARY")
                    .getUnclippedBoundsInRoot()
            assertEquals(accountRow.left, action.left)
            assertTrue(action.right < accountRow.right)
            assertEquals(
                accountRow.bottom + 8.dp,
                with(compose.density) { touchBounds.top.toDp() },
            )
            compose.onNodeWithText("Permissions").assertHeightIsAtLeast(56.dp)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun deviceSetupUsesACurrentChoiceAndWaitsAfterOpeningTheProvider() {
        withConnectorFixture(
            includeGrantExamples = true,
            requireDeviceEnvironment = true,
            setup = { it.devicePollInterval = 1 },
        ) { fixture, model ->
            openServiceConnect("Device authorization", "Device authorization sample")
            val submit = compose.onNodeWithText("Continue to provider")
            submit.assertIsNotEnabled()
            compose
                .onNodeWithText("Live workspace")
                .assertHeightIsAtLeast(56.dp)
                .performClick()
                .assertIsSelected()
            submit.assertIsEnabled()

            fixture.offerLiveDeviceEnvironment = false
            compose.runOnIdle { model.resume() }
            waitGone(hasText("Live workspace"))
            submit.assertIsNotEnabled()
            compose.onNodeWithText("Test workspace").performClick().assertIsSelected()
            submit.assertIsEnabled().performClick()
            waitText(CONNECTOR_EXAMPLE_DEVICE_CODE)
            assertEquals(1, fixture.deviceStartRequests.get())

            val footer = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            val browserError = "Couldn’t open a browser."
            val application = shadowOf(compose.activity.application)
            compose.runOnIdle { application.checkActivities(true) }
            try {
                submit.assertIsEnabled().performClick()
                compose.onNode(hasText(browserError) and footer).assertIsDisplayed()
                compose.onNodeWithText(CONNECTOR_EXAMPLE_DEVICE_CODE).assertIsDisplayed()
                assertEquals(0, fixture.devicePollRequests.get())
            } finally {
                compose.runOnIdle { application.checkActivities(false) }
            }

            fixture.devicePollStatus = "denied"
            submit.assertIsEnabled().performClick()
            val denial = "The provider denied authorization."
            waitText(denial)
            compose.onNodeWithText(browserError).assertDoesNotExist()
            compose.onAllNodes(hasText(denial)).assertCountEquals(1)
            compose
                .onNode(hasText(denial) and footer)
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNodeWithText(CONNECTOR_EXAMPLE_DEVICE_CODE).assertDoesNotExist()
            compose
                .onNode(hasText("Continue to provider") and footer)
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()
            waitText(CONNECTOR_EXAMPLE_DEVICE_CODE)
            compose.onNodeWithText(denial).assertDoesNotExist()
            assertEquals(2, fixture.deviceStartRequests.get())
            checkNotNull(shadowOf(compose.activity).nextStartedActivity)

            val touchBounds = submit.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touchBounds.height >= with(compose.density) { 48.dp.toPx() })
            val code = compose.onNodeWithText(CONNECTOR_EXAMPLE_DEVICE_CODE)
            val codeBounds = code.getUnclippedBoundsInRoot()
            val actionBounds = submit.getUnclippedBoundsInRoot()
            val poll = CountDownLatch(1)
            val account = CountDownLatch(1)
            fixture.devicePollStatus = "complete"
            fixture.devicePollReplyGate = poll
            fixture.deviceAccountReplyGate = account
            try {
                submit.assertIsEnabled().performClick()
                val waiting = "Waiting for authorization…"
                waitText(waiting)
                val waitingAction = compose.onNodeWithText(waiting).assertIsNotEnabled()
                assertEquals(actionBounds, waitingAction.getUnclippedBoundsInRoot())
                code.assertIsDisplayed()
                compose.onNodeWithText("Cancel").assertIsEnabled()
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(CONNECTOR_AUTHORIZATION_URL, intent.dataString)
                assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
                poll.countDown()
                waitIdle { fixture.deviceAccountReadStarted.count == 0L }
                val checking = compose.onNodeWithText("Checking…").assertIsNotEnabled()
                assertEquals(actionBounds, checking.getUnclippedBoundsInRoot())
                assertEquals(codeBounds, code.getUnclippedBoundsInRoot())
                compose.onNodeWithText("Cancel").assertIsNotEnabled()
            } finally {
                poll.countDown()
                account.countDown()
            }
            waitGone(hasTestTag(sheetTag))
            waitText("Device account")
            assertEquals(2, fixture.devicePollRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun directAuthorizationKeepsTheFormThroughAccountConfirmation() {
        withConnectorFixture(includeGrantExamples = true) { fixture, _ ->
            openServiceConnect("Manual setup", "Manual setup sample")
            waitMatcher(hasTestTag(inputTag))
            val field = compose.onAllNodesWithTag(inputTag)[0]
            val submit =
                compose.onNode(hasText("Connect account") and hasAnyAncestor(hasTestTag(sheetTag)))
            submit.assertIsNotEnabled()
            field.performTextReplacement("Example workspace")
            val bounds = submit.getUnclippedBoundsInRoot()
            val fieldBounds = field.getUnclippedBoundsInRoot()
            val grant = CountDownLatch(1)
            val account = CountDownLatch(1)
            fixture.manualReplyGate = grant
            fixture.manualAccountReplyGate = account
            try {
                submit.assertIsEnabled().performClick()
                val checking = compose.onNodeWithText("Checking…")
                waitText("Checking…")
                checking.assertIsNotEnabled()
                assertEquals(bounds, checking.getUnclippedBoundsInRoot())
                assertEquals(fieldBounds, field.getUnclippedBoundsInRoot())
                grant.countDown()
                waitIdle { fixture.manualAccountReadStarted.count == 0L }
                checking.assertIsNotEnabled()
                assertEquals(bounds, checking.getUnclippedBoundsInRoot())
                assertEquals(fieldBounds, field.getUnclippedBoundsInRoot())
                field.assertTextContains("Example workspace")
            } finally {
                grant.countDown()
                account.countDown()
            }
            waitGone(hasTestTag(sheetTag))
            waitText("Example workspace")
            assertEquals(1, fixture.manualRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun externalCodeKeepsTheFieldAndActionsThroughValidationAndReceiptReadback() {
        withConnectorFixture(includeGrantExamples = true) { fixture, _ ->
            openExternalCodeForm()

            val field = compose.onNodeWithTag(inputTag)
            val cancel = compose.onNodeWithText("Cancel")
            val confirm = compose.onNodeWithText("Confirm code")
            val cancelBounds = cancel.getUnclippedBoundsInRoot()
            confirm.assertIsNotEnabled()

            field.performTextReplacement(" " + "x".repeat(CONNECTOR_EXTERNAL_CODE_LIMIT) + " ")
            confirm.assertIsEnabled()
            val limitBounds = field.getUnclippedBoundsInRoot()
            field.performTextReplacement("x".repeat(CONNECTOR_EXTERNAL_CODE_LIMIT + 1) + " ")
            field.assertError("Maximum code length is ${CONNECTOR_EXTERNAL_CODE_LIMIT}.")
            confirm.assertIsNotEnabled()
            assertEquals(limitBounds, field.getUnclippedBoundsInRoot())

            field.performTextReplacement("invalid-fixture-code")
            val rejectionBounds = field.getUnclippedBoundsInRoot()
            confirm.assertIsEnabled().performClick()
            val failure = "Code verification failed."
            waitText(failure)
            field.assertError(failure)
            assertEquals(rejectionBounds, field.getUnclippedBoundsInRoot())
            assertEquals(cancelBounds, cancel.getUnclippedBoundsInRoot())

            fixture.loseFirstExternalCodeReply = true
            fixture.externalCodeReplyGate = CountDownLatch(1)
            fixture.externalAccountReplyGate = CountDownLatch(1)
            field.performTextReplacement("  $CONNECTOR_EXAMPLE_EXTERNAL_CODE  ")
            val fieldBounds = field.getUnclippedBoundsInRoot()
            confirm.assertIsEnabled().performClick()
            compose.waitUntil(10_000) { fixture.externalCodeRequests.get() == 2 }
            val checking = compose.onNodeWithText("Checking…")
            checking.assertIsNotEnabled()
            assertEquals(fieldBounds, field.getUnclippedBoundsInRoot())
            assertEquals(cancelBounds, cancel.getUnclippedBoundsInRoot())

            fixture.externalCodeReplyGate?.countDown()
            val check = "Check authorization"
            waitText(check)
            compose.onNodeWithText("The outcome is still unconfirmed.").assertIsDisplayed()
            compose.onNodeWithText(check).assertIsEnabled().performClick()
            waitIdle { fixture.externalAccountReadStarted.count == 0L }
            checking.assertIsNotEnabled()
            assertEquals(fieldBounds, field.getUnclippedBoundsInRoot())
            assertEquals(cancelBounds, cancel.getUnclippedBoundsInRoot())

            fixture.externalAccountReplyGate?.countDown()
            waitGone(hasTestTag(sheetTag))
            compose.onNodeWithText("Verified account").assertIsDisplayed()
            assertEquals(3, fixture.externalCodeRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun externalCodeChecksTheOriginalAttemptAfterTheFormIsRecreated() {
        val restoration = StateRestorationTester(compose)
        withConnectorFixture(includeGrantExamples = true, restoration = restoration) { fixture, _ ->
            openExternalCodeForm()
            fixture.loseFirstExternalCodeReply = true
            fixture.externalCodeStillCompleting = true
            fixture.externalAccountReplyGate = CountDownLatch(1)
            compose.onNodeWithTag(inputTag).performTextReplacement(CONNECTOR_EXAMPLE_EXTERNAL_CODE)
            compose.onNodeWithText("Confirm code").performClick()
            val pending = "The outcome is still unconfirmed."
            waitText(pending)
            restoration.emulateSavedInstanceStateRestore()
            waitText(pending)
            val check = compose.onNodeWithText("Check authorization")
            check.assertIsEnabled().performClick()
            waitIdle { fixture.externalCodeRequests.get() == 2 }
            waitText(pending)
            fixture.externalCodeStillCompleting = false
            check.assertIsEnabled().performClick()
            waitIdle { fixture.externalAccountReadStarted.count == 0L }
            restoration.emulateSavedInstanceStateRestore()
            waitText("Checking…")
            compose.onNodeWithTag(inputTag).assertIsDisplayed()
            compose.onNodeWithText("Checking…").assertIsNotEnabled()
            fixture.externalAccountReplyGate?.countDown()
            waitGone(hasTestTag(sheetTag))
            compose.onNodeWithText("Verified account").assertIsDisplayed()
            assertEquals(3, fixture.externalCodeRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun dismissedExternalReceiptKeepsCheckingWithoutReopeningTheForm() {
        val restoration = StateRestorationTester(compose)
        val clock = TestTimeSource()
        withConnectorFixture(
            includeGrantExamples = true,
            restoration = restoration,
            clock = clock,
        ) { fixture, _ ->
            openExternalCodeForm()
            fixture.failAccountReads = true
            fixture.accountRetryAfterSeconds = 30
            compose.onNodeWithTag(inputTag).performTextReplacement(CONNECTOR_EXAMPLE_EXTERNAL_CODE)
            compose.onNodeWithText("Confirm code").performClick()
            waitText("Check authorization")
            compose.onNodeWithText("Cancel").assertIsEnabled().performClick()
            waitGone(hasTestTag(sheetTag))
            val restoreAccountsGate = CountDownLatch(1)
            fixture.accountsReplyGate = restoreAccountsGate
            try {
                clock += 30.seconds
                restoration.emulateSavedInstanceStateRestore()
                compose.onNodeWithTag("connector-detail").assertIsDisplayed()
                compose.onNodeWithTag(sheetTag).assertDoesNotExist()
                fixture.failAccountReads = false
            } finally {
                fixture.accountsReplyGate = null
                restoreAccountsGate.countDown()
            }
            waitText("Verified account")
            compose.onNodeWithTag(sheetTag).assertDoesNotExist()
            assertEquals(1, fixture.externalCodeRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w760dp-h892dp")
    fun bottomSheetUsesAvailableSpaceAndKeepsActionsBelowTheScrollBody() =
        assertLongSheetFooter(expectedWidth = 640.dp, bottomGap = 22.dp, minHeight = 760.dp)

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun firstAccountReadFailureStaysInTheSectionUntilRecovery() {
        withConnectorFixture(
            setup = {
                it.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
                it.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                it.accountRetryAfterSeconds = 0
                it.failAccountReads = true
            },
        ) { fixture, model ->
            waitAndClick("Google Calendar")
            val failure = "Couldn’t load"
            waitText(failure)
            compose.onNodeWithText("Google Calendar").assertIsDisplayed()
            compose.onNodeWithText("Accounts").assertIsDisplayed()
            val permissions = compose.onNodeWithText("Permissions").assertIsEnabled()
            compose.onNodeWithText("Couldn’t load accounts.").assertDoesNotExist()
            compose.onNodeWithText("Connect account").assertDoesNotExist()

            fixture.failAccountReads = false
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            waitText("Connect account")
            compose.onNodeWithText("Connect account").assertIsEnabled()
            compose.onNodeWithText(failure).assertDoesNotExist()
            permissions.assertIsEnabled()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun permissionFirstReadFailureUsesThePageIllustrationAndKeepsBack() {
        withConnectorFixture(setup = { it.failPermissionReads = true }) { _, _ ->
            openCalendarPermissions()
            val failure = "Couldn’t load"
            waitText(failure)
            val label = compose.onNodeWithText(failure).assertIsDisplayed()
            val illustration =
                compose
                    .onNodeWithTag("content-read-failure-illustration", useUnmergedTree = true)
                    .assertWidthIsEqualTo(160.dp)
            assertEquals(
                16.dp,
                label.getUnclippedBoundsInRoot().top -
                    illustration.getUnclippedBoundsInRoot().bottom,
            )
            compose.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
            compose.onNodeWithText("Permissions").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun permissionRefreshFeedbackKeepsThePageContentInPlace() {
        withConnectorFixture { fixture, model ->
            openCalendarPermissions()
            val ready = "读取日历与日程"
            waitText(ready)
            val apply = compose.onNodeWithText("Apply").assertIsDisplayed()
            val applyBounds = apply.getUnclippedBoundsInRoot()
            val permission = compose.onNodeWithText(ready)
            val permissionBounds = permission.getUnclippedBoundsInRoot()

            fixture.failPermissionReads = true
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            waitMatcher(refreshFeedback)
            assertEquals(applyBounds, apply.getUnclippedBoundsInRoot())
            assertEquals(permissionBounds, permission.getUnclippedBoundsInRoot())
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Permissions").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun restoringTheRenameKeepsInvalidInputAndReturnsToTheSameAccount() {
        val restoration = StateRestorationTester(compose)
        withConnectorFixture(restoration = restoration) { fixture, _ ->
            openCalendarRename()
            val input = compose.onNodeWithTag(inputTag)
            val selection = TextRange(1, 2)
            input.performClick().performTextReplacement("   ")
            input.performTextInputSelection(selection)

            restoration.emulateSavedInstanceStateRestore()

            input.assertSelection(selection)
            compose.onNodeWithText("Enter an account name.").assertIsDisplayed()
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").performClick()
            val rename = hasText("Rename") and isEnabled()
            val panel = hasAnyAncestor(hasTestTag(sheetTag))
            compose.onNode(hasText("工作日历") and panel).assertIsDisplayed()
            waitMatcher(rename)
            compose.onNode(rename).performClick()
            input.assertTextContains("工作日历").performTextReplacement("  Team calendar  ")
            compose.onNodeWithText("Save").assertIsEnabled().performClick()
            val confirmedName = hasText("Team calendar") and panel
            waitMatcher(confirmedName)
            compose.onNode(confirmedName).assertIsDisplayed()
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun confirmedReadsAdoptThePristineNameAndPreserveADirtySelection() {
        withConnectorFixture { fixture, _ ->
            openCalendarRename()
            val input = compose.onNodeWithTag(inputTag).performClick()
            val selection = TextRange(1, 3)
            val save = compose.onNodeWithText("Save")
            fun refreshName(name: String) {
                compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                fixture.setAccountName(CONNECTOR_CALENDAR_PRIMARY, name)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                waitMatcher(
                    hasTestTag("connector-account-$CONNECTOR_CALENDAR_PRIMARY") and hasText(name),
                )
            }

            input.performTextInputSelection(selection)
            refreshName("Shared calendar")
            waitMatcher(hasTestTag(inputTag) and hasText("Shared calendar"))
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
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun aLostRenameResponseKeepsTheDraftWithFieldFeedback() {
        withConnectorFixture(setup = { it.deferRenameCommit = true }) { fixture, _ ->
            openCalendarRename()
            val input = compose.onNodeWithTag(inputTag).performClick()
            val draft = "Meeting calendar"
            val selection = TextRange(0, 7)
            val save = compose.onNodeWithText("Save")
            val message = "Couldn’t save. Your changes are kept."
            input.performTextReplacement(draft)
            input.performTextInputSelection(selection)
            val saveBounds = save.getUnclippedBoundsInRoot()
            save.performClick()
            waitText(message)
            input.assertTextContains(draft).assertError(message).assertSelection(selection)
            save.assertIsEnabled()
            assertEquals(saveBounds, save.getUnclippedBoundsInRoot())
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun accountRefreshFeedbackKeepsTheRenameDraftAndDoesNotReplayOnReturn() {
        withConnectorFixture { fixture, model ->
            openCalendarRename()
            val rename = hasText("Rename") and isEnabled()
            val input = compose.onNodeWithTag(inputTag)
            val save = compose.onNodeWithText("Save")
            val draft = "New calendar name"
            input.performTextReplacement(draft)
            val inputBounds = input.getUnclippedBoundsInRoot()
            val saveBounds = save.assertIsEnabled().getUnclippedBoundsInRoot()

            fixture.accountRetryAfterSeconds = 0
            fixture.failAccountReads = true
            compose.runOnIdle { model.resume() }
            val inPopup = hasAnyAncestor(isPopup())
            waitMatcher(refreshFeedback and inPopup)
            compose.onNode(refreshFeedback and !inPopup).assertDoesNotExist()
            val popup =
                compose.onNode(isPopup() and hasAnyDescendant(refreshFeedback)).fetchSemanticsNode()
            assertTrue(
                popup.positionOnScreen.y + popup.size.height <=
                    input.fetchSemanticsNode().positionOnScreen.y,
            )
            assertEquals(inputBounds, input.getUnclippedBoundsInRoot())
            assertEquals(saveBounds, save.assertIsEnabled().getUnclippedBoundsInRoot())
            input.assertTextContains(draft)
            val updatedDraft = "Updated calendar name"
            input.performTextReplacement(updatedDraft)
            input.assertTextContains(updatedDraft)

            compose.onNodeWithText("Cancel").performClick()
            compose.onNode(rename).assertIsDisplayed()
            compose.onNode(refreshFeedback).assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun cancellingDisconnectDoesNotReplayAccountRefreshFeedback() {
        withConnectorFixture { fixture, model ->
            openCalendarAccount()
            val disconnect = hasText("Disconnect account") and isEnabled()
            waitMatcher(disconnect)

            fixture.accountRetryAfterSeconds = 0
            fixture.failAccountReads = true
            compose.runOnIdle { model.resume() }
            waitMatcher(refreshFeedback)
            compose.onNode(refreshFeedback).assertIsDisplayed()

            compose.onNode(disconnect).performClick()
            compose.onNodeWithText("Disconnect this account?").assertIsDisplayed()
            compose.onNode(refreshFeedback).assertDoesNotExist()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNode(disconnect).assertIsDisplayed()
            compose.onNode(refreshFeedback).assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h440dp")
    fun shortAccountRenameKeepsTheFieldAndFooterReachable() {
        withConnectorFixture { fixture, _ ->
            openCalendarRename()
            val rename = hasText("Rename") and isEnabled()

            val panel = compose.onNodeWithTag(sheetTag).assertWidthIsEqualTo(820.dp)
            compose
                .onNode(hasContentDescription("Back") and hasAnyAncestor(hasTestTag(sheetTag)))
                .assertIsDisplayed()
            val input =
                compose.onNodeWithTag(inputTag).assertIsDisplayed().assertHeightIsAtLeast(56.dp)
            val cancel = compose.onNodeWithText("Cancel")
            val footer = cancel.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(12.dp, panel.getUnclippedBoundsInRoot().bottom - footer.bottom)
            val save = compose.onNodeWithText("Save").assertIsNotEnabled()
            input.performTextReplacement("   ")
            save.assertIsNotEnabled()
            input.performTextReplacement("Renamed calendar")
            save.assertIsEnabled()
            assertEquals(footer, cancel.getUnclippedBoundsInRoot())
            cancel.performClick()
            compose.onNode(rename).assertIsDisplayed()
            assertEquals(0, fixture.renameRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h440dp")
    fun shortAuthorizationUsesFullWidthAndACompactFooter() =
        assertLongSheetFooter(expectedWidth = 820.dp, bottomGap = 12.dp)

    private fun openCalendarRename() {
        openCalendarAccount()
        val rename = hasText("Rename") and isEnabled()
        waitMatcher(rename)
        compose.onNode(rename).performClick()
    }

    private fun openCalendarAccount() {
        waitAndClick("Google Calendar")
        val account = hasTestTag("connector-account-$CONNECTOR_CALENDAR_PRIMARY")
        waitMatcher(account)
        compose.onNode(account).performClick()
    }

    private fun openCalendarPermissions() {
        waitAndClick("Google Calendar")
        waitAndClick("Permissions")
    }

    private fun openServiceConnect(query: String, service: String) {
        compose.onNodeWithTag("chat_search_query").performTextReplacement(query)
        waitAndClick(service)
        waitAndClick("Connect account")
    }

    private fun openExternalCodeForm() {
        openServiceConnect("External code", "External code sample")
        compose.onNodeWithText("Continue to provider").performClick()
        waitMatcher(hasTestTag(inputTag))
    }

    private fun selectConnectedOnlyFilter(): SemanticsNodeInteraction {
        val filter = compose.onNode(hasContentDescription("Filter connectors"))
        filter.performClick()
        compose.onNodeWithText("Connected only").performClick()
        filter.performClick()
        return filter
    }

    private fun withManualClock(vararg gates: CountDownLatch, block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            gates.forEach { it.countDown() }
            compose.mainClock.autoAdvance = true
        }
    }

    private fun waitText(text: String) = waitMatcher(hasText(text))

    private fun waitAndClick(text: String) {
        waitText(text)
        compose.onNodeWithText(text).performClick()
    }

    private fun waitMatcher(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 10_000)

    private fun waitGone(matcher: SemanticsMatcher) = compose.waitUntilDoesNotExist(matcher, 10_000)

    private fun waitMain(condition: () -> Boolean) {
        val mainLooper = shadowOf(Looper.getMainLooper())
        compose.waitUntil(10_000) {
            mainLooper.idle()
            condition()
        }
    }

    private fun waitIdle(condition: () -> Boolean) =
        compose.waitUntil(10_000) { compose.runOnIdle(condition) }

    private fun SemanticsNodeInteraction.assertSelection(selection: TextRange) =
        assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection))

    private fun SemanticsNodeInteraction.assertError(message: String) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, message))

    private fun assertLongSheetFooter(expectedWidth: Dp, bottomGap: Dp, minHeight: Dp? = null) {
        showLongSheet()
        val panel = compose.onNodeWithTag(sheetTag).assertWidthIsEqualTo(expectedWidth)
        if (minHeight != null) panel.assertHeightIsAtLeast(minHeight)
        val actions = compose.onNodeWithTag("sheet-actions")
        val footer = actions.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(bottomGap, panel.getUnclippedBoundsInRoot().bottom - footer.bottom)
        compose.onNodeWithText("Permission 22").performScrollTo().assertIsDisplayed()
        assertEquals(footer, actions.getUnclippedBoundsInRoot())
    }

    private fun withConnectorFixture(
        includeGrantExamples: Boolean = false,
        requireDeviceEnvironment: Boolean = false,
        restoration: StateRestorationTester? = null,
        clock: TimeSource = TimeSource.Monotonic,
        snapshotClock: TimeSource = MemorySnapshotClock,
        setup: (ConnectorApiFixture) -> Unit = {},
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture(includeGrantExamples, requireDeviceEnvironment).use { fixture ->
            setup(fixture)
            val store = ViewModelStore()
            try {
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            store,
                            viewModelFactory {
                                initializer {
                                    ConnectorModel(
                                        fixture.service,
                                        { true },
                                        clock = clock,
                                        snapshotClock = snapshotClock,
                                    ) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ConnectorModel::class]
                }
                val content: @Composable () -> Unit = {
                    OkouTheme(false) {
                        WorkspaceHubStandalone(
                            initialType = WorkspaceSearchType.Connectors,
                            connectors = model,
                            listWidth = null,
                            onClose = {},
                        )
                    }
                }
                if (restoration == null) compose.setContent(content)
                else restoration.setContent(content)
                exercise(fixture, model)
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    private fun showLongSheet() {
        compose.setContent {
            OkouTheme(false) {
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
}
