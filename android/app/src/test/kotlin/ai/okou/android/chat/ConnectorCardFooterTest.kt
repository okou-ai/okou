package ai.okou.android.chat

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class ConnectorCardFooterTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun button(label: String) = compose.onNode(hasText(label) and hasClickAction())

    private fun withKeyboardFooter(
        id: String,
        @StringRes button: Int,
        appliesInline: Boolean = false,
        block: (MutableState<ConnectorCardPhase>, MutableState<FollowupState>) -> Unit,
    ) =
        compose.withKeyboardInput(recreate = true) {
            val phase = mutableStateOf(ConnectorCardPhase.Ready)
            val followup = mutableStateOf(FollowupState.Idle)
            compose.setContent {
                OkouTheme(dark = false) {
                    ConnectorCardFooter(
                        id = id,
                        phase = phase.value,
                        followup = followup.value,
                        hasDetails = true,
                        applied = R.string.chat_connector_saved,
                        button = button,
                        appliesInline = appliesInline,
                        onClick = {},
                    )
                }
            }
            block(phase, followup)
        }

    @Test
    fun readyPhaseSendingFollowupRetainsSendingButtonAndKeyboardFocus() =
        withKeyboardFooter("footer-ready-sending", UiR.string.conversation_action_continue) {
            _,
            followup ->
            val continueButton = button("Continue")
            continueButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                assertTrue(it())
            }
            continueButton.assertIsFocused()

            compose.runOnIdle { followup.value = FollowupState.Sending }
            button("Sending…")
                .assertIsDisplayed()
                .assertIsNotEnabled()
                .assertIsFocused()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            assertEquals(1, compose.onAllNodesWithText("Sending…").fetchSemanticsNodes().size)
        }

    @Test
    fun applyingPhaseSwapsButtonLabelWithoutDuplicateStatusNote() =
        withKeyboardFooter(
            "footer-applying",
            R.string.chat_connector_allow,
            appliesInline = true,
        ) { phase, _ ->
            val allowButton = button("Allow")
            allowButton.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            allowButton.assertIsFocused()

            compose.runOnIdle { phase.value = ConnectorCardPhase.Applying }
            button("Saving request…").assertIsDisplayed().assertIsNotEnabled().assertIsFocused()
            assertEquals(
                1,
                compose.onAllNodesWithText("Saving request…").fetchSemanticsNodes().size,
            )
            compose.onNodeWithText("Allow").assertDoesNotExist()
        }

    @Test
    fun sheetBackedFooterKeepsReviewButtonIdleAndShowsStatusNoteWhileApplying() =
        withKeyboardFooter("footer-review-applying", R.string.chat_connector_review) { phase, _ ->
            compose.runOnIdle { phase.value = ConnectorCardPhase.Applying }
            compose.onNodeWithText("Saving request…").assertIsDisplayed()
            button("Saving request…").assertDoesNotExist()
            button("Review").assertIsDisplayed().assertIsNotEnabled().assert(isNotFocusable())
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class ConnectorAuthorizationCardStatusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"

    private fun waitText(text: String) = compose.waitUntilAtLeastOneExists(hasText(text), 10_000)

    @Test
    fun unhealthyBuiltinAuthorizationShowsDistinctEmailAndReauthorizationRequired() {
        ConnectorApiFixture().use { fixture ->
            fixture.expiredExactAccountId = CONNECTOR_CALENDAR_PRIMARY
            val block =
                ConversationActionBlock.Connector(
                    "/connectors/$CONNECTOR_CALENDAR/reconnect/$CONNECTOR_CALENDAR_PRIMARY?threadId=$threadId",
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.Authorize(
                            CONNECTOR_CALENDAR,
                            CONNECTOR_CALENDAR_PRIMARY,
                        ),
                    ),
                )
            renderActionCard(fixture.service, block)
            waitText("Reauthorization required")
            compose.onNodeWithText("工作日历").assertIsDisplayed()
            compose.onNodeWithText("calendar@example.com").assertIsDisplayed()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Reauthorization required")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
                .assertTextColor(colors.error)
        }
    }

    @Test
    fun reuseAccountRefreshShowsCheckingRequestWithoutStackingConnected() {
        ConnectorApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val block =
                ConversationActionBlock.Connector(
                    "/connectors/$CONNECTOR_CALENDAR/connect?threadId=$threadId",
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.Authorize(CONNECTOR_CALENDAR, null),
                    ),
                )
            renderActionCard(fixture.service, block, invalidations = changes)
            waitText("Connected")
            val gate = CountDownLatch(1)
            fixture.accountsReplyGate = gate
            releaseLatches(gate) {
                compose.runOnIdle {
                    check(changes.tryEmit(ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR))))
                }
                waitText("Checking request…")
                compose.onNodeWithText("Connected").assertDoesNotExist()
                gate.countDown()
                waitText("Connected")
                compose.onNodeWithText("Checking request…").assertDoesNotExist()
            }
        }
    }

    private fun renderActionCard(
        service: ConnectorService,
        block: ConversationActionBlock.Connector,
        invalidations: Flow<ChatChanges> = emptyFlow(),
    ) {
        val composer = TestChatComposerService()
        compose.setContent {
            val auth = viewModel {
                ConnectorModel(service, authorized = { true }, sessionFailure = { throw it })
            }
            val cards = viewModel {
                val overlays = ConversationCardOverlaySlot()
                val overlay = ConversationConnectorAuthorization(auth, overlays)
                ConversationActionCards.forTesting(invalidations, overlays) { scope ->
                    ConversationActionCardStores(
                        connectors =
                            ConnectorCardStores(
                                service,
                                composer,
                                overlay,
                                {},
                                { throw it },
                                scope,
                            ),
                    )
                }
            }
            CompositionLocalProvider(
                LocalLifecycleOwner provides compose.activity,
                LocalConversationActionCards provides cards,
            ) {
                OkouTheme(dark = false) {
                    ConnectorConversationCard(block, "assistant-message", Modifier)
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }
}
