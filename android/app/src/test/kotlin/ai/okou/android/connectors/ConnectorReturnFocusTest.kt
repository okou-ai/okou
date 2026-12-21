package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h840dp", application = TestOkouApplication::class)
class ConnectorReturnFocusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun compactConnectorsDirectoryRevealsOffscreenRowAfterViewportShrink() =
        compose.withKeyboardInput {
            val targetSlug = "communication-collaboration-2"
            val targetTag = "connector-$targetSlug"
            var viewportHeight by mutableStateOf(800.dp)
            withDirectory(height = { viewportHeight }) { _, _ ->
                compose.waitUntilAtLeastOneExists(hasText("Google Calendar"), 10_000)
                compose.onNodeWithTag("chat_search_query").performTextInput("Service")
                compose.waitUntilAtLeastOneExists(hasText("Service 0–0"), 10_000)
                compose.onNodeWithTag("connector-directory").performScrollToKey(targetTag)
                val row = compose.onNodeWithTag(targetTag).assertIsDisplayed()
                row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                row.performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilAtLeastOneExists(hasTestTag("connector-detail"), 10_000)

                compose.runOnIdle { viewportHeight = 280.dp }
                compose.onNodeWithContentDescription("Back").performClick()

                row.assertIsDisplayed().assertIsFocused()
            }
        }

    @Test
    fun connectedDirectoryFallsBackToNearestVisibleConnectorWhenOpeningRowDisappears() =
        compose.withKeyboardInput {
            withDirectory { fixture, model ->
                compose.waitUntilAtLeastOneExists(hasText("Google Calendar"), 10_000)
                compose.onNodeWithTag("connector_filter").performClick()
                compose.onNodeWithText("Connected only").performClick()
                val slack = compose.onNodeWithTag("connector-slack").assertIsDisplayed()
                slack.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                slack.performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilAtLeastOneExists(hasTestTag("connector-detail"), 10_000)
                compose.waitUntil(10_000) {
                    compose.runOnIdle { model.uiState.value.connected.startedAt == null }
                }

                fixture.removeAccount(CONNECTOR_SLACK_ACCOUNT)
                compose.runOnIdle { model.resume() }
                compose.onNodeWithContentDescription("Back").performClick()

                compose.waitUntilDoesNotExist(hasTestTag("connector-slack"), 10_000)
                compose
                    .onNodeWithTag("connector-$CONNECTOR_CALENDAR")
                    .assertIsDisplayed()
                    .assertIsFocused()
            }
        }

    private fun withDirectory(
        height: () -> Dp = { 800.dp },
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        compose.withConnectorHub(
            container = { content -> Box(Modifier.width(412.dp).height(height())) { content() } },
            exercise = exercise,
        )
}
