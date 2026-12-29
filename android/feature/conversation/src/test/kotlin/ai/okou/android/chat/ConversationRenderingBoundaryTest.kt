package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.feature.conversation.R
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationRenderingBoundaryTest : ActivityFileFixture() {
    private val threadId = "10000000-0000-4000-8000-000000000101"
    private val requestId = "30000000-0000-4000-8000-000000000303"

    private class FakeDocumentContinuation : ConversationDocumentContinuation {
        val documentIds = mutableListOf<String>()

        override fun recorded(threadId: String, actionId: String): FollowupDelivery? = null

        override suspend fun send(
            threadId: String,
            actionId: String,
            prompt: String,
            sortEventId: String,
        ): FollowupDelivery {
            return FollowupDelivery.Sent
        }

        override suspend fun sendDocument(
            threadId: String,
            actionId: String,
            prompt: String,
            userMessage: SendRequestVariant1UserMessage,
            sortEventId: String,
        ): FollowupDelivery {
            documentIds += actionId
            return FollowupDelivery.Sent
        }

        override suspend fun observeInput(
            threadId: String,
            eventId: String,
        ): ConversationInputObservation = ConversationInputObservation(threadId, eventId, null)
    }

    private class FakeConfirmationClient(
        private val pendingPayload: McpElicitationPayload,
    ) : ElicitationConfirmationClient {
        var reverifyCount = 0
        var answerCount = 0
        var lastGrant: ElicitationToolGrant? = null
        var lastResponse: ElicitationResponse? = null

        override suspend fun readForm(
            threadId: String,
            requestId: String,
        ): ElicitationConfirmationForm<McpElicitationPayload> =
            ElicitationConfirmationForm.Pending(
                pendingPayload,
                "token-1",
                ElicitationConfirmationSource.Okou,
            )

        override suspend fun reverify() {
            reverifyCount++
        }

        override suspend fun answerForm(
            threadId: String,
            requestId: String,
            token: String,
            response: ElicitationResponse,
            grant: ElicitationToolGrant?,
        ): ElicitationConfirmationCallback {
            answerCount++
            lastGrant = grant
            lastResponse = response
            return ElicitationConfirmationCallback("Confirmed by member", refused = false)
        }
    }

    private fun encodePayload(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))

    private val continuation = FakeDocumentContinuation()
    private lateinit var builtInRef: ConversationBuiltInCards

    private fun setCards(
        confirmations: ElicitationConfirmationClient? = null,
        approval: ConversationApprovalPresentation? = null,
        withOptions: Boolean = false,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        val scope = rememberCoroutineScope()
        val cards =
            remember(scope) {
                val history = MutableStateFlow(ConversationUiState())
                val overlays = ConversationOverlayCoordinator(scope)
                val options =
                    if (withOptions) {
                        OptionsActionModel(continuation, history, {}, { throw it }, scope)
                    } else null
                ConversationBuiltInCards(
                    overlays = overlays,
                    elicitationActions =
                        ElicitationActionModel(
                            continuation,
                            history,
                            {},
                            { throw it },
                            scope,
                            confirmations,
                        ),
                    optionsActions = options,
                    approvalPresentation = approval,
                )
            }
        builtInRef = cards
        CompositionLocalProvider(LocalConversationBuiltInCards provides cards) {
            OkouTheme {
                content()
                ConversationOverlayContentHost(cards.overlays)
            }
        }
    }

    @Test
    fun builtInOptionsAndMemberConfirmationWorkThroughPureBoundaryFakes() {
        val optionsJson =
            """{"title":"Pick cadence","options":[{"id":"daily","label":"Daily","preview":"Run daily"},{"id":"weekly","label":"Weekly","preview":"Run weekly"}],"actions":[{"type":"confirm","label":"Confirm"}]}"""
        val optionsRequest = checkNotNull(parseOptionsFence(optionsJson, threadId, "msg-opt/0", 0))
        val grantJson =
            """{"v":1,"source":"Okou","grant":{"slug":"calendar","toolName":"create_event"},"title":"Allow tool?","message":"Allow calendar to create events?","requestedSchema":{"type":"object","properties":{"duration":{"type":"string","enum":["1h","24h","7d","always"],"default":"1h"}},"required":["duration"]}}"""
        val authoritativePayload =
            parseMemberConfirmationPayload(Json.parseToJsonElement(grantJson).jsonObject)
                .copy(grant = ElicitationToolGrant("calendar", "create_event"))
        val grantPayload =
            encodePayload(
                """{"v":1,"confirmation":"member","grant":{"slug":"calendar","toolName":"create_event"}}""",
            )
        val grantUrl = "$ElicitationPath$requestId?payload=$grantPayload&threadId=$threadId"
        val grantAction =
            classifyBuiltInConversationActionUrl(
                PlatformUrlCandidate(grantUrl),
                ConversationActionContext(threadId),
            )
                as ConversationActionBlock.Elicitation
        val confirmations = FakeConfirmationClient(authoritativePayload)
        val approvalPresentation =
            object : ConversationApprovalPresentation {
                @Composable
                override fun GrantDurationPicker(
                    selectedWireValue: String,
                    enabled: Boolean,
                    onSelect: (String) -> Unit,
                ) {
                    Button(
                        onClick = { onSelect("24h") },
                        enabled = enabled,
                        modifier = Modifier.testTag("fake-duration-picker"),
                    ) {
                        Text("Duration: $selectedWireValue")
                    }
                }

                @Composable
                override fun GmailProviderLogo() {
                    Text("Gmail")
                }
            }

        setCards(confirmations, approvalPresentation, withOptions = true) {
            Column(Modifier.width(360.dp)) {
                OptionsActionCard(optionsRequest)
                ElicitationActionCard(grantAction.request)
            }
        }

        val selector = hasTestTag("options-action-selector") and hasClickAction()
        compose.waitUntil(5_000) { compose.onAllNodes(selector).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(selector).performClick()
        compose.onNode(hasText("Weekly")).assertIsDisplayed().performClick()
        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntil(5_000) { continuation.documentIds.isNotEmpty() }
        assertEquals(optionsRequest.requestId, continuation.documentIds.first())

        val allowLabel = compose.activity.getString(R.string.elicitation_allow)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(allowLabel)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("fake-duration-picker").assertIsDisplayed().performClick()
        compose.onNodeWithText("Duration: 24h").assertIsDisplayed()
        compose.onNodeWithText(allowLabel).performClick()
        compose.waitUntil(5_000) { confirmations.answerCount == 1 }
        assertEquals(1, confirmations.reverifyCount)
        assertEquals(ElicitationToolGrant("calendar", "create_event"), confirmations.lastGrant)
        assertEquals(
            JsonObject(mapOf("duration" to JsonPrimitive("24h"))),
            (confirmations.lastResponse as ElicitationResponse.Accept).content,
        )
    }
}
