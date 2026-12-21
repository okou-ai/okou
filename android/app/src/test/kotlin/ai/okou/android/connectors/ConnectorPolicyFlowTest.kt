package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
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

private const val POLICY_ERROR = "Couldn’t confirm the access policy change."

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

        policyNode("Access expired").assertIsDisplayed().assertIsEnabled().performClick()
        val choices =
            listOf("Allow for 1 hour", "Allow for 24 hours", "Allow for 7 days", "Allow always")
        val positions = choices.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot().top }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
    }

    @Test
    fun accountPanelShowsOptimisticTimedPolicyAndRollsBackWithPanelSnackbarOnFailure() =
        withCalendarAccount { fixture, _ ->
            policyNode("Allow always").assertIsDisplayed()
            val renameBounds = compose.onNodeWithText("Rename").getUnclippedBoundsInRoot()
            val disconnectBounds =
                compose.onNodeWithText("Disconnect account").getUnclippedBoundsInRoot()

            fixture.rejectPolicyWrite = 400
            withPolicyGate(fixture) {
                policyNode("Allow always").performClick()
                compose
                    .onNode(
                        hasText("Allow always") and hasAnyAncestor(hasTestTag("workspace_popup")),
                    )
                    .assertIsSelected()
                compose.onNodeWithText("Allow for 1 hour").performClick()
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                policyNode("Allowed · 1 hour remaining").assertIsDisplayed().assertIsEnabled()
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
            }

            compose.waitUntilAtLeastOneExists(
                hasText(POLICY_ERROR) and hasAnyAncestor(isPopup()),
                10_000,
            )
            policyNode("Allow always").assertIsDisplayed().assertIsEnabled()
            assertEquals(renameBounds, compose.onNodeWithText("Rename").getUnclippedBoundsInRoot())
            assertEquals(
                disconnectBounds,
                compose.onNodeWithText("Disconnect account").getUnclippedBoundsInRoot(),
            )

            // Closing the account panel while the Snackbar is displayed must not replay it on
            // detail.
            dismissSheet()
            compose.waitUntilDoesNotExist(hasTestTag("connector-sheet"), 10_000)
            compose.onNodeWithText(POLICY_ERROR).assertDoesNotExist()
        }

    @Test
    fun closingAccountPanelBeforeFailureShowsSnackbarOnServiceDetail() =
        withCalendarAccount { fixture, _ ->
            fixture.losePolicyReply = true
            withPolicyGate(fixture) {
                selectPolicy("Allow always", "Deny")
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                policyNode("Deny").assertIsDisplayed()
                dismissSheet()
                compose.waitUntilDoesNotExist(hasTestTag("connector-sheet"), 10_000)
            }

            compose.waitUntilAtLeastOneExists(hasText(POLICY_ERROR), 10_000)
            compose.onNodeWithText(POLICY_ERROR).assertIsDisplayed()
            compose.onNodeWithText("工作日历").performClick()
            compose.waitUntilAtLeastOneExists(policyRow("Deny"), 10_000)
            policyNode("Deny").assertIsDisplayed()
            policyNode("Allow always").assertDoesNotExist()
            // Opening the account panel after the detail Snackbar appeared must not replay it.
            compose.onNodeWithText(POLICY_ERROR).assertDoesNotExist()
        }

    @Test
    fun policyFailureStaysAheadOfLaterRefreshErrorAndClearsOnNextSelection() =
        withCalendarAccount(allowSessionFailures = true) { fixture, model ->
            val refreshError = "Couldn’t refresh. Showing the last loaded connectors."

            fixture.rejectPolicyWrite = 400
            selectPolicy("Allow always", "Deny")
            compose.waitUntilAtLeastOneExists(
                hasText(POLICY_ERROR) and hasAnyAncestor(isPopup()),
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
            compose.onNodeWithText(POLICY_ERROR).assertIsDisplayed()
            compose.onNodeWithText(refreshError).assertDoesNotExist()

            // Starting a new selection on the same account clears its stale policy failure and
            // advances the queued refresh notice.
            fixture.rejectPolicyWrite = null
            withPolicyGate(fixture) {
                selectPolicy("Allow always", "Allow for 1 hour")
                compose.waitUntilDoesNotExist(hasText(POLICY_ERROR), 10_000)
                compose.waitUntilAtLeastOneExists(
                    hasText(refreshError) and hasAnyAncestor(isPopup()),
                    10_000,
                )
            }
        }

    private fun policyRow(summary: String) = hasText("Access policy") and hasText(summary)

    private fun policyNode(summary: String) = compose.onNode(policyRow(summary))

    private fun selectPolicy(currentSummary: String, choice: String) {
        policyNode(currentSummary).performClick()
        compose.onNodeWithText(choice).performClick()
    }

    private fun withPolicyGate(fixture: ConnectorApiFixture, block: () -> Unit) {
        val gate = CountDownLatch(1)
        fixture.policyWriteReplyGate = gate
        try {
            block()
        } finally {
            gate.countDown()
        }
    }

    private fun dismissSheet() {
        compose
            .onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    !hasAnyAncestor(isPopup()),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
    }

    private fun withCalendarAccount(
        allowSessionFailures: Boolean = false,
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        compose.withConnectorHost(
            allowSessionFailures = allowSessionFailures,
            content = { model ->
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Connectors,
                    connectors = model,
                )
            },
        ) { fixture, model ->
            compose.waitUntilAtLeastOneExists(hasText("Google Calendar"), 10_000)
            compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Permission update required"), 10_000)
            compose.onNodeWithText("工作日历").performClick()
            exercise(fixture, model)
        }
}
