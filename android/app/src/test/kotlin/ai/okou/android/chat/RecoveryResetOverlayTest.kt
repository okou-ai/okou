package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.politeLiveRegion
import androidx.compose.runtime.*
import androidx.compose.runtime.State
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class RecoveryResetOverlayTest : ActivityComposeFixture() {

    private fun button(label: String) = hasText(label) and hasClickAction()

    private val panelResetButton =
        button("Reset usage and continue") and !hasAnyAncestor(isDialog())
    private val dialogConfirmButton =
        button("Reset usage and continue") and hasAnyAncestor(isDialog())
    private val confirmationCopy = "This uses one reset credit for fixture@example.test."

    private fun withMountedHarness(
        failureReason: String = "usage_limit",
        showPanel: State<Boolean> = mutableStateOf(true),
        includeOverlay: Boolean = true,
        onOpenModelAccounts: (() -> Unit)? = null,
        onOpenCredits: (() -> Unit)? = null,
        setup: (RecoveryApi) -> Unit = {},
        wrapApi: (ChatListApiFixture) -> Unit = {},
        block: (RecoveryUiHarness) -> Unit,
    ) =
        compose.withRecoveryUiHarness(
            serviceTier = ChatArchiveChatThreadsItemServiceTier.PRIORITY,
            failureReason = failureReason,
            defaultEvents = true,
            autoOpen = true,
            setup = setup,
            wrapApi = wrapApi,
        ) { harness ->
            compose.setOkouContent {
                CompositionLocalProvider(*conversationActionCardLocals(harness.cards)) {
                    if (includeOverlay) ConversationCardOverlayHost(harness.cards)
                    if (showPanel.value)
                        AssistantRecoveryPanel(
                            harness.recovery,
                            harness.composer.uiState.collectAsStateWithLifecycle(),
                            harness.composerLink,
                            harness.target,
                            harness.failure,
                            onOpenModelAccounts = onOpenModelAccounts,
                            onOpenCredits = onOpenCredits,
                        )
                }
            }
            block(harness)
        }

    private fun awaitNode(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 10_000)

    private fun clickNode(matcher: SemanticsMatcher) {
        awaitNode(matcher)
        node(matcher).performClick()
    }

    private fun openResetDialog() = clickNode(panelResetButton)

    @Test
    fun recoveryResetDialogAutoClosesWhenRecoveryBecomesIneligible() =
        withMountedHarness { harness ->
            openResetDialog()
            compose.waitForCardText(confirmationCopy)
            harness.remote.credits = 0
            compose.runOnUiThread { harness.recovery.refresh() }
            waitIdle("Recovery reset overlay auto-closed") { harness.cards.activeOverlay == null }
            text(confirmationCopy).assertDoesNotExist()
        }

    @Test
    fun recoveryResetReconfirmsWhenAccountIdentityChangesAndGuardsSubmitRace() {
        val originalId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val replacementId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val updatedEmail = "updated@example.test"
        val workspace = "Acme Workspace"
        val racedEmail = "raced@example.test"
        withMountedHarness { harness ->
            fun triggerInPlaceRefresh() {
                compose.runOnUiThread {
                    harness.cards.onChatChanges(ChatChanges(runModels = true))
                }
            }

            compose.waitForCardText("fixture@example.test")
            openResetDialog()
            compose.waitForCardText(confirmationCopy)

            // Unchanged account details keep the open confirmation actionable.
            harness.remote.subscriptions =
                recoverySubscription(originalId, email = "fixture@example.test", credits = 1)
            triggerInPlaceRefresh()
            waitIdle("Unchanged details refresh completed") {
                harness.recovery.uiState.value.data?.usage?.account?.subscriptionResetCredits == 1L
            }
            text(confirmationCopy).assertIsDisplayed()
            node(dialogConfirmButton).assertIsEnabled()
            assertTrue(harness.remote.resets.isEmpty())

            // Changing the email invalidates the open confirmation with zero writes.
            harness.remote.subscriptions = recoverySubscription(originalId, email = updatedEmail)
            triggerInPlaceRefresh()
            waitIdle("Email change closes recovery reset dialog") {
                harness.cards.activeOverlay == null
            }
            compose.waitForCardText(updatedEmail)
            text(confirmationCopy).assertDoesNotExist()
            assertTrue(harness.remote.resets.isEmpty())

            // Removing visible identity invalidates confirmation and never exposes the UUID.
            openResetDialog()
            compose.waitForCardText("This uses one reset credit for $updatedEmail.")
            harness.remote.subscriptions = recoverySubscription(originalId)
            triggerInPlaceRefresh()
            waitIdle("Hidden identity closes recovery reset dialog") {
                harness.cards.activeOverlay == null
            }
            waitIdle("Hidden identity removes account row") {
                harness.recovery.uiState.value.data?.usage?.account?.visibleName == null
            }
            assertMissing(updatedEmail, "Model account", originalId)
            openResetDialog()
            val hiddenCopy = "This uses one reset credit for Model account."
            compose.waitForCardText(hiddenCopy)
            compose.onNodeWithText(originalId, substring = true).assertDoesNotExist()
            assertTrue(harness.remote.resets.isEmpty())

            // Workspace name applies when email is blank and invalidates hidden confirmation.
            harness.remote.subscriptions =
                recoverySubscription(originalId, email = "   ", workspaceName = workspace)
            triggerInPlaceRefresh()
            waitIdle("Workspace name closes hidden confirmation") {
                harness.cards.activeOverlay == null
            }
            compose.waitForCardText(workspace)
            openResetDialog()
            val workspaceCopy = "This uses one reset credit for $workspace."
            compose.waitForCardText(workspaceCopy)

            // Changing account ID invalidates even when the visible name stays identical.
            harness.remote.subscriptions =
                recoverySubscription(replacementId, workspaceName = workspace)
            triggerInPlaceRefresh()
            waitIdle("Account ID change closes confirmation") {
                harness.cards.activeOverlay == null
            }
            waitIdle("Replacement account loaded") {
                harness.recovery.uiState.value.data?.usage?.account?.id == replacementId
            }
            assertTrue(harness.remote.resets.isEmpty())

            // Submit-time race: server changes details after confirmation opens and before tap.
            openResetDialog()
            compose.waitForCardText(workspaceCopy)
            harness.remote.subscriptions = recoverySubscription(replacementId, email = racedEmail)
            node(dialogConfirmButton).performClick()
            waitIdle("Submit-time race rejected and refreshed") {
                harness.cards.activeOverlay == null &&
                    harness.composer.uiState.value.busy.isEmpty() &&
                    harness.recovery.uiState.value.data?.usage?.account?.visibleName == racedEmail
            }
            compose.waitForCardText(racedEmail)
            assertNull(harness.composer.uiState.value.entry(harness.target).recovery)
            assertTrue(harness.remote.resets.isEmpty())
            assertTrue(harness.remote.inputs.isEmpty())

            // Fresh consent against updated identity performs one reset and one continuation.
            openResetDialog()
            compose.waitForCardText("This uses one reset credit for $racedEmail.")
            node(dialogConfirmButton).performClick()
            waitIdle("Fresh consent submits one reset and continuation") {
                harness.remote.resets.size == 1 &&
                    harness.remote.inputs.size == 1 &&
                    harness.cards.activeOverlay == null
            }
            assertEquals(replacementId, harness.remote.resets.single().first)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun failedContinuationKeepsTheWarningAndRetryVisibleInOneRow() =
        withMountedHarness("execution_timeout") { harness ->
            val retry = button("Continue") and isEnabled()
            awaitNode(retry)
            val card = tag("conversation_failure_card")
            val frame = card.bounds()
            harness.remote.readStatus = 400
            node(retry).performClick()

            val warning = "Couldn’t finish recovery. Check the original operation before retrying."
            compose.waitForCardText(warning)
            val notice = text(warning).assert(politeLiveRegion)
            val action = node(retry)
            assertTrue(notice.displayedBounds().right <= action.displayedBounds().left)
            for ((label, element) in listOf("Warning" to notice, "Continue" to action)) {
                val semantics = element.fetchSemanticsNode()
                assertEquals(
                    "$label should fit without scrolling",
                    semantics.size.height.toFloat(),
                    semantics.boundsInRoot.height,
                    1f,
                )
            }
            assertEquals(frame, card.bounds())
            assertTrue(harness.remote.inputs.isEmpty())
        }

    @Test
    fun deniedInPlaceRefreshClearsPanelDetailsClosesResetDialogAndRecoversOnSuccess() =
        withMountedHarness { harness ->
            compose.waitForCardText("fixture@example.test")
            val card = compose.onNodeWithTag("conversation_failure_card")
            val size = card.getUnclippedBoundsInRoot()
            openResetDialog()
            compose.waitForCardText(confirmationCopy)

            harness.remote.readStatus = 403
            compose.runOnUiThread { harness.cards.onChatChanges(ChatChanges(runModels = true)) }
            waitIdle("Denied refresh closes reset dialog") { harness.cards.activeOverlay == null }
            compose.waitForCardText("Recovery options are unavailable.")
            text("Recovery options are unavailable.").assertIsDisplayed().assert(politeLiveRegion)
            assertEquals(size, card.getUnclippedBoundsInRoot())
            assertMissing(confirmationCopy, "fixture@example.test")
            assertMissing(node(panelResetButton), node(button("Try again")))
            node(button("Switch model")).assertDisplayedAndEnabled()

            harness.remote.readStatus = 200
            compose.runOnUiThread { harness.cards.onChatChanges(ChatChanges(runModels = true)) }
            compose.waitForCardText("fixture@example.test")
            assertMissing("Recovery options are unavailable.")
            node(panelResetButton).assertDisplayedAndEnabled()
            node(button("Try again")).assertDisplayedAndEnabled()
        }

    @Test
    fun openModelAccountsGuardsAgainstStaleFailureSelection() {
        var opens = 0
        withMountedHarness("reconnect_required", onOpenModelAccounts = { opens++ }) { harness ->
            val accountsButton = button("Open Subscriptions")
            clickNode(accountsButton)
            assertEquals(1, opens)
            val clickActionOrNull =
                node(accountsButton).fetchSemanticsNode().config[SemanticsActions.OnClick].action
            val clickAction = checkNotNull(clickActionOrNull)
            compose.runOnUiThread {
                harness.history.close()
                clickAction()
            }
            compose.expectAfterIdle { assertEquals(1, opens) }
        }
    }

    private fun recoverySubscription(
        id: String,
        email: String? = null,
        workspaceName: String? = null,
        credits: Int = 2,
    ): String {
        val emailJson = email?.let { """"$it"""" } ?: "null"
        val workspaceJson = workspaceName?.let { """"$it"""" } ?: "null"
        return """{"modelProviders":[{"id":"$id","type":"codex-oauth-token","framework":"codex","isActive":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","accountEmail":$emailJson,"workspaceName":$workspaceJson,"subscriptionResetCredits":$credits,"subscriptionUsage":{"fiveHour":{"usedPercent":100,"remainingPercent":0,"resetAt":"2026-11-18T00:00:00.000Z","windowSeconds":18000},"weekly":null},"needsReconnect":false,"lastRefreshErrorCode":null}]}"""
    }
}
