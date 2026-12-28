package ai.okou.android.chat

import ai.okou.android.CONNECTOR_GOOGLE_NATIVE_CODE
import ai.okou.android.CONNECTOR_MANUAL_EXAMPLE
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.SuspendGate
import ai.okou.android.api.httpError
import ai.okou.android.billingConnector
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction as Action
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.FakeGoogleNativeAuthorizer
import ai.okou.android.connectors.GoogleNativeAuthOutcome
import ai.okou.android.connectors.LocalGoogleNativeAuthorizer
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.job
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorAuthorizationRevocationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun customAccountAndFieldsDisappearDuringSubmission() = withCard { api, cards ->
        val connector = billingConnector("20000000-0000-4000-8000-000000000002")
        api.addCustomConnector(connector)
        api.addCustomAccount(
            "30000000-0000-4000-8000-000000000002",
            connector.id,
            reconnectReason = "configuration_incomplete",
            missingRequiredFields = listOf("api_key"),
        )
        open(cards, Action.CustomConnect(connector.slug))
        compose.onNodeWithText("Custom account").assertExists()
        compose.onNodeWithTag("connector-input").performTextInput("fixture-value")
        revokeDuringSubmission(api, cards, "Reconnect")
        assertEquals(1, api.customValuesWrites.size)
    }

    @Test
    fun builtinFieldsDisappearDuringSubmission() = withCard { api, cards ->
        open(cards, Action.Authorize(CONNECTOR_MANUAL_EXAMPLE, null))
        await("manual setup form") {
            val state = cards.authorization.uiState.value
            state.detail.data?.entry?.slug == CONNECTOR_MANUAL_EXAMPLE &&
                state.accounts.data != null
        }
        compose.onAllNodesWithTag("connector-input").onFirst().performTextInput("Example workspace")
        revokeDuringSubmission(api, cards, "Connect account")
        assertEquals(1, api.manualRequests.get())
    }

    @Test
    fun pendingNativeResultStillVerifiesAfterAccessLoss() =
        nativeResultAfterDenial(GoogleNativeAuthOutcome.Authorized(CONNECTOR_GOOGLE_NATIVE_CODE))

    @Test
    fun accessLossPreventsStartingANewBrowserAttempt() =
        nativeResultAfterDenial(GoogleNativeAuthOutcome.FallbackToBrowser)

    private fun nativeResultAfterDenial(result: GoogleNativeAuthOutcome) {
        val gate = SuspendGate()
        val authorizer =
            FakeGoogleNativeAuthorizer(
                onAuthorize = {
                    gate.hold()
                    result
                },
            )
        withCard(authorizer) { api, cards ->
            api.enableAndroidGoogleNative = true
            open(cards, Action.Authorize("gmail", null))
            await("native authorization form") {
                val state = cards.authorization.uiState.value
                state.detail.data?.entry?.slug == "gmail" && state.canChangeAccounts
            }
            try {
                compose.onNode(hasText("Continue to provider") and hasClickAction()).performClick()
                await("Google native handoff") { gate.started.isCompleted }
                api.denyCatalogDetail = true
                compose.runOnIdle { cards.onChatChanges(ChatChanges(resync = true)) }
                await("denied during handoff") {
                    cards.currentEntry("auth")?.phase == Phase.Unavailable
                }
                compose.onNodeWithText("Action unavailable").assertExists()
                compose.onNodeWithText("Gmail", substring = true).assertDoesNotExist()
            } finally {
                gate.release.complete(Unit)
            }
            await("handoff consumed") { cards.authorizing.value == null }
            assertEquals(1, authorizer.authorizeCalls.get())
            assertEquals(listOf("gmail" to "android"), api.oauthStartNativeAuthorizations.toList())
            val authorized = result is GoogleNativeAuthOutcome.Authorized
            assertEquals(if (authorized) 1 else 0, api.googleNativeCallbackRequests.size)
            assertEquals(authorized, api.oauthCompletionRequests.get() > 0)
        }
    }

    private fun open(cards: ConnectorAuthorizationCardStore, action: Action.Authorization) {
        compose.runOnUiThread {
            cards.activate("auth", ConnectorConversationRequest("thread", "Continue", action))
        }
        await("card ready") { cards.currentEntry("auth")?.phase == Phase.Ready }
        compose.runOnIdle {
            assertTrue(cards.openAuthorization("auth", cards.currentEntry("auth")))
        }
    }

    private fun revokeDuringSubmission(
        api: ConnectorApiFixture,
        cards: ConnectorAuthorizationCardStore,
        submit: String,
    ) {
        val gate = SuspendGate()
        api.onToken = { gate.hold() }
        try {
            compose.onNode(hasText(submit) and hasClickAction()).assertIsEnabled().performClick()
            await("submission started") { gate.started.isCompleted }
            api.onToken = { throw httpError(403) }
            compose.runOnIdle { cards.onChatChanges(ChatChanges(resync = true)) }
            await("denied read") { cards.currentEntry("auth")?.phase == Phase.Unavailable }
            assertVerificationOnly(cards)
            api.onToken = null
            compose.runOnIdle { cards.onChatChanges(ChatChanges(resync = true)) }
            await("restored card") { cards.currentEntry("auth")?.phase == Phase.Ready }
            assertVerificationOnly(cards)
        } finally {
            api.onToken = null
            gate.release.complete(Unit)
        }
        await("verified account waiting for confirmation") {
            cards.currentCard("auth").reuseAccount
        }
        compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
        assertEquals(FollowupState.Idle, cards.currentEntry("auth")?.followup)
    }

    private fun assertVerificationOnly(cards: ConnectorAuthorizationCardStore) {
        assertTrue(
            cards.authorization.uiState.value.action?.busy == true ||
                cards.customAuthorization.state.value?.busy == true,
        )
        compose.onNodeWithText("Action unavailable").assertExists()
        compose.onNodeWithText("Custom account").assertDoesNotExist()
        compose.onNodeWithText("Billing API", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Manual setup sample", substring = true).assertDoesNotExist()
        compose.onAllNodesWithTag("connector-input").assertCountEquals(0)
    }

    private fun await(description: String, condition: () -> Boolean) =
        compose.waitUntil(description, 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnIdle(condition)
        }

    private fun withCard(
        authorizer: FakeGoogleNativeAuthorizer = FakeGoogleNativeAuthorizer(available = false),
        block: (ConnectorApiFixture, ConnectorAuthorizationCardStore) -> Unit,
    ) =
        ConnectorApiFixture(includeGrantExamples = true).use { api ->
            val continuation = ConnectorTestContinuation()
            val activity = compose.activity
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        activity.viewModelStore,
                        viewModelFactory {
                            initializer { ConnectorModel(api.service, { true }) { throw it } }
                        },
                    )[ConnectorModel::class]
            }
            val job = model.viewModelScope.coroutineContext.job
            try {
                val cards = compose.runOnUiThread {
                    ConnectorAuthorizationCardStore(
                        api.service,
                        continuation,
                        ConversationConnectorAuthorization(model, ConnectorTestOverlays),
                        onAccepted = { fail("Unexpected follow-up") },
                        onSessionFailure = { throw it },
                        scope = model.viewModelScope,
                    )
                }
                compose.setContent {
                    CompositionLocalProvider(LocalGoogleNativeAuthorizer provides authorizer) {
                        OkouTheme(dark = false) { ConnectorConversationAuthorizationHost(cards) }
                    }
                }
                block(api, cards)
                assertTrue(continuation.accepted.isEmpty())
            } finally {
                compose.activityRule.scenario.close()
                compose.waitUntil("model shutdown", 10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    job.isCompleted
                }
            }
        }
}
