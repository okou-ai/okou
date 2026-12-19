package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class ConnectorPolicyFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun serverConfirmedExpiryOverridesDeviceClock() {
        val policy =
            ConnectorMemberPolicy(
                allowed = true,
                enabled = false,
                expiresAt = Clock.System.now() + 1.hours,
            )
        compose.setContent {
            OkouTheme(false) {
                ConnectorAccountPolicyRow(
                    title = "Access policy",
                    policy = policy,
                    enabled = true,
                    update = {},
                )
            }
        }

        compose
            .onNode(policyRow("Access expired"))
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        val choices =
            listOf("Allow for 1 hour", "Allow for 24 hours", "Allow for 7 days", "Allow always")
        val positions = choices.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot().top }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
    }

    @Test
    fun accountPanelShowsOptimisticTimedPolicyAndRollsBackWithPanelSnackbarOnFailure() =
        withCalendar { fixture, _ ->
            compose.onNodeWithText("工作日历").performClick()
            val allowAlways = policyRow("Allow always")
            val error = "Couldn’t confirm the access policy change."
            compose.onNode(allowAlways).assertIsDisplayed()
            val renameBounds = compose.onNodeWithText("Rename").getUnclippedBoundsInRoot()
            val disconnectBounds =
                compose.onNodeWithText("Disconnect account").getUnclippedBoundsInRoot()

            fixture.rejectPolicyWrite = 400
            val gate = CountDownLatch(1)
            fixture.policyWriteReplyGate = gate
            try {
                compose.onNode(allowAlways).performClick()
                compose
                    .onNode(
                        hasText("Allow always") and hasAnyAncestor(hasTestTag("workspace_popup")),
                    )
                    .assertIsSelected()
                compose.onNodeWithText("Allow for 1 hour").performClick()
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                compose
                    .onNode(policyRow("Allowed · 1 hour remaining"))
                    .assertIsDisplayed()
                    .assertIsEnabled()
                compose.onNodeWithText("Submitting…").assertDoesNotExist()
                compose.onNodeWithText("Rename").assertIsEnabled()
                compose.onNodeWithText("Disconnect account").assertIsEnabled()
                assertEquals(
                    renameBounds,
                    compose.onNodeWithText("Rename").getUnclippedBoundsInRoot(),
                )
                assertEquals(
                    disconnectBounds,
                    compose.onNodeWithText("Disconnect account").getUnclippedBoundsInRoot(),
                )
            } finally {
                gate.countDown()
            }

            compose.waitUntilAtLeastOneExists(hasText(error) and hasAnyAncestor(isPopup()), 10_000)
            compose.onNode(allowAlways).assertIsDisplayed().assertIsEnabled()
            assertEquals(renameBounds, compose.onNodeWithText("Rename").getUnclippedBoundsInRoot())
            assertEquals(
                disconnectBounds,
                compose.onNodeWithText("Disconnect account").getUnclippedBoundsInRoot(),
            )

            // Closing the account panel while the Snackbar is displayed must not replay it on
            // detail.
            dismissSheet()
            compose.waitUntilDoesNotExist(hasTestTag("connector-sheet"), 10_000)
            compose.onNodeWithText(error).assertDoesNotExist()
        }

    @Test
    fun closingAccountPanelBeforeFailureShowsSnackbarOnServiceDetail() =
        withCalendar { fixture, _ ->
            compose.onNodeWithText("工作日历").performClick()
            val allowAlways = policyRow("Allow always")
            val error = "Couldn’t confirm the access policy change."
            fixture.losePolicyReply = true
            val gate = CountDownLatch(1)
            fixture.policyWriteReplyGate = gate
            try {
                compose.onNode(allowAlways).performClick()
                compose.onNodeWithText("Deny").performClick()
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                compose.onNode(policyRow("Deny")).assertIsDisplayed()
                dismissSheet()
                compose.waitUntilDoesNotExist(hasTestTag("connector-sheet"), 10_000)
            } finally {
                gate.countDown()
            }

            compose.waitUntilAtLeastOneExists(hasText(error), 10_000)
            compose.onNodeWithText(error).assertIsDisplayed()
            compose.onNodeWithText("工作日历").performClick()
            compose.waitUntilAtLeastOneExists(policyRow("Deny"), 10_000)
            compose.onNode(policyRow("Deny")).assertIsDisplayed()
            compose.onNode(allowAlways).assertDoesNotExist()
            // Opening the account panel after the detail Snackbar appeared must not replay it.
            compose.onNodeWithText(error).assertDoesNotExist()
        }

    @Test
    fun consecutiveSelectionsInAccountPanelCoalesceToTheLatestPolicy() =
        withCalendar { fixture, model ->
            compose.onNodeWithText("工作日历").performClick()
            val allowAlways = policyRow("Allow always")
            val firstStarted = CountDownLatch(1)
            val firstGate = CountDownLatch(1)
            fixture.onPolicyWriteReply = {
                firstStarted.countDown()
                firstGate.await()
            }
            try {
                compose.onNode(allowAlways).performClick()
                compose.onNodeWithText("Deny").performClick()
                compose.waitUntil(10_000) { firstStarted.count == 0L }
                compose.onNode(policyRow("Deny")).assertIsDisplayed().performClick()
                compose.onNodeWithText("Allow for 1 hour").performClick()
                compose
                    .onNode(policyRow("Allowed · 1 hour remaining"))
                    .assertIsDisplayed()
                    .performClick()
                compose.onNodeWithText("Allow for 7 days").performClick()
                compose.onNode(policyRow("Allowed · 7 days remaining")).assertIsDisplayed()
                fixture.onPolicyWriteReply = null
            } finally {
                firstGate.countDown()
            }
            compose.waitUntil(10_000) {
                compose.runOnIdle { model.memberPolicies.state.value.pendingPolicies.isEmpty() }
            }
            assertEquals(
                listOf(
                    CONNECTOR_CALENDAR_PRIMARY to "deny",
                    CONNECTOR_CALENDAR_PRIMARY to "allow-7d",
                ),
                fixture.policyWriteChoices.toList(),
            )
            compose.onNode(policyRow("Allowed · 7 days remaining")).assertIsDisplayed()
        }

    @Test
    fun policyFailureStaysAheadOfLaterRefreshErrorAndClearsOnNextSelection() =
        withCalendar(allowSessionFailures = true) { fixture, model ->
            compose.onNodeWithText("工作日历").performClick()
            val allowAlways = policyRow("Allow always")
            val policyError = "Couldn’t confirm the access policy change."
            val refreshError = "Couldn’t refresh. Showing the last loaded connectors."

            fixture.rejectPolicyWrite = 400
            compose.onNode(allowAlways).performClick()
            compose.onNodeWithText("Deny").performClick()
            compose.waitUntilAtLeastOneExists(
                hasText(policyError) and hasAnyAncestor(isPopup()),
                10_000,
            )

            // A later warm refresh failure must queue behind the active policy failure, not preempt
            // or drop it.
            fixture.accountRetryAfterSeconds = 0
            fixture.failAccountReads = true
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            compose.waitUntil(10_000) {
                compose.runOnIdle { model.uiState.value.accounts.failureRound != null }
            }
            compose.onNodeWithText(policyError).assertIsDisplayed()
            compose.onNodeWithText(refreshError).assertDoesNotExist()

            // Starting a new selection on the same account clears its stale policy failure and
            // advances the queued refresh notice.
            fixture.rejectPolicyWrite = null
            val gate = CountDownLatch(1)
            fixture.policyWriteReplyGate = gate
            try {
                compose.onNode(allowAlways).performClick()
                compose.onNodeWithText("Allow for 1 hour").performClick()
                compose.waitUntilDoesNotExist(hasText(policyError), 10_000)
                compose.waitUntilAtLeastOneExists(
                    hasText(refreshError) and hasAnyAncestor(isPopup()),
                    10_000,
                )
            } finally {
                gate.countDown()
            }
        }

    private fun policyRow(summary: String) = hasText("Access policy") and hasText(summary)

    private fun dismissSheet() {
        compose
            .onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    !hasAnyAncestor(isPopup()),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
    }

    private fun withCalendar(
        allowSessionFailures: Boolean = false,
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture().use { fixture ->
            val store = ViewModelStore()
            try {
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            store,
                            viewModelFactory {
                                initializer {
                                    ConnectorModel(fixture.service, { true }) { error ->
                                        if (!allowSessionFailures) {
                                            throw AssertionError(
                                                "Unexpected session failure",
                                                error,
                                            )
                                        }
                                    }
                                }
                            },
                        )[ConnectorModel::class]
                }
                compose.setContent {
                    OkouTheme(false) {
                        WorkspaceHubStandalone(
                            initialType = WorkspaceSearchType.Connectors,
                            connectors = model,
                        )
                    }
                }
                compose.waitUntilAtLeastOneExists(hasText("Google Calendar"), 10_000)
                compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Permission update required"), 10_000)
                exercise(fixture, model)
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }
}
