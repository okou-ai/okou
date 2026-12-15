package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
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
    fun compactConnectorsDirectoryRevealsOffscreenRowAfterViewportShrink() = withKeyboard {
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
        withKeyboard {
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
        height: () -> androidx.compose.ui.unit.Dp = { 800.dp },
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
                                        throw AssertionError("Unexpected session failure", error)
                                    }
                                }
                            },
                        )[ConnectorModel::class]
                }
                compose.setContent {
                    OkouTheme(false) {
                        Box(Modifier.width(412.dp).height(height())) {
                            WorkspaceHubStandalone(
                                initialType = WorkspaceSearchType.Connectors,
                                connectors = model,
                                listWidth = null,
                                onClose = {},
                            )
                        }
                    }
                }
                exercise(fixture, model)
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    private fun withKeyboard(exercise: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            exercise()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
