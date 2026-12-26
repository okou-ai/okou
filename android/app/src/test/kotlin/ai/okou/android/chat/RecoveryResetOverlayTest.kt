package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.httpStatusResponse
import ai.okou.android.politeLiveRegion
import androidx.compose.runtime.*
import androidx.compose.runtime.State
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class RecoveryResetOverlayTest : CodexResetCardFixture() {

    private fun button(label: String) = hasText(label) and hasClickAction()

    private val panelResetButton =
        button("Reset usage and continue") and !hasAnyAncestor(isDialog())
    private val dialogConfirmButton =
        button("Reset usage and continue") and hasAnyAncestor(isDialog())
    private val cardResetDialogButton = button("Reset usage") and hasAnyAncestor(isDialog())
    private val confirmationCopy = "This uses one reset credit for fixture@example.test."
    private val newerMessageCopy = "Usage reset. Sent messages will continue as usual."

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

    private fun awaitTexts(vararg labels: String) = labels.forEach(compose::waitForCardText)

    private fun clickNode(matcher: SemanticsMatcher) {
        awaitNode(matcher)
        node(matcher).performClick()
    }

    private fun openResetDialog() = clickNode(panelResetButton)

    private fun openAndConfirmReset() {
        clickNode(panelResetButton)
        clickNode(dialogConfirmButton)
    }

    private fun focusAndClick(matcher: SemanticsMatcher) {
        awaitNode(matcher and isEnabled())
        node(matcher).focusAndClick()
    }

    private fun awaitDisabledFocused(matcher: SemanticsMatcher) {
        awaitNode(matcher)
        node(matcher).assertIsNotEnabled().assertIsFocused()
    }

    private fun CountDownLatch.awaitRelease(seconds: Long = 5) =
        check(await(seconds, TimeUnit.SECONDS))

    private fun resetResponse(outcome: String = "reset") =
        """{"outcome":"$outcome"}""".toJsonResponse()

    private fun gatedReset(
        entered: CountDownLatch,
        release: CountDownLatch,
        outcome: String = "reset",
    ): () -> MockResponse = {
        entered.signalAndAwait { release.awaitRelease() }
        resetResponse(outcome)
    }

    private fun gateCommand(
        path: String,
        entered: CountDownLatch,
        release: CountDownLatch,
        enabled: () -> Boolean = { true },
    ): (ChatListApiFixture) -> Unit = { api ->
        api.interceptCommand { request ->
            if (enabled() && request.requestUrl?.encodedPath == path) {
                entered.signalAndAwait { release.awaitRelease() }
            }
            null
        }
    }

    private inline fun withLatchGate(
        block: (entered: CountDownLatch, release: CountDownLatch) -> Unit,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        releaseLatches(release) { block(entered, release) }
    }

    private fun withGatedResetFixture(
        block: (ChatListApiFixture, CountDownLatch, CountDownLatch) -> Unit,
    ) = withResetFixture { fixture ->
        withLatchGate { entered, release -> block(fixture, entered, release) }
    }

    private fun changeFlow() = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    @Test
    fun recoveryResetDialogSurvivesPanelUnmountAndConfirmsThroughComposer() {
        val showPanel = mutableStateOf(true)
        withMountedHarness(showPanel = showPanel) { harness ->
            openResetDialog()
            compose.waitForCardText(confirmationCopy)
            onIdle { showPanel.value = false }
            assertMissingThenDisplayed(node(panelResetButton), text(confirmationCopy))
            node(dialogConfirmButton).performClick()
            waitIdle("Recovery reset and continuation submitted") {
                harness.remote.resets.size == 1 &&
                    harness.remote.inputs.size == 1 &&
                    harness.cards.activeOverlay == null
            }
            text(confirmationCopy).assertDoesNotExist()
        }
    }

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
                harness.recovery.uiState.value.data?.account?.subscriptionResetCredits == 1L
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
                harness.recovery.uiState.value.data?.account?.visibleName == null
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
                harness.recovery.uiState.value.data?.account?.id == replacementId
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
                    harness.recovery.uiState.value.data?.account?.visibleName == racedEmail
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
    fun deniedInPlaceRefreshClearsPanelDetailsClosesResetDialogAndRecoversOnSuccess() =
        withMountedHarness { harness ->
            compose.waitForCardText("fixture@example.test")
            openResetDialog()
            compose.waitForCardText(confirmationCopy)

            harness.remote.readStatus = 403
            compose.runOnUiThread { harness.cards.onChatChanges(ChatChanges(runModels = true)) }
            waitIdle("Denied refresh closes reset dialog") { harness.cards.activeOverlay == null }
            compose.waitForCardText("Recovery options are unavailable.")
            text("Recovery options are unavailable.").assertIsDisplayed().assert(politeLiveRegion)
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
    fun confirmedResetWithQueuedMessageShowsNewerMessageNoteAndHidesActions() =
        withMountedHarness(
            setup = { remote ->
                remote.set(
                    RecoveryApi.input(),
                    RecoveryApi.failure(),
                    RecoveryApi.queuedAutomation(),
                )
            },
        ) { harness ->
            openAndConfirmReset()
            compose.waitForCardText(newerMessageCopy)
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            unmergedText(newerMessageCopy)
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
            assertMissing(node(button("Try again")), node(panelResetButton))
            assertEquals(1, harness.remote.resets.size)
            assertEquals(0, harness.remote.inputs.size)
        }

    @Test
    fun recoveryCheckOriginalResetRetainsKeyboardFocusWhileChecking() = compose.withKeyboardInput {
        withLatchGate { enteredRetry, releaseRetry ->
            val retry = gatedReset(enteredRetry, releaseRetry, outcome = "alreadyRedeemed")
            withMountedHarness(
                setup = { remote ->
                    var count = 0
                    remote.reset = {
                        if (++count == 1) errorResponse("UNKNOWN", "Lost", 503) else retry()
                    }
                },
            ) { harness ->
                openAndConfirmReset()
                focusAndClick(button("Check original reset"))
                waitIdle { enteredRetry.count == 0L }
                awaitDisabledFocused(button("Checking the original request…"))
                assertMissing("The original reset is still unconfirmed.")
                compose.onAllNodesWithText("Checking the original request…").assertCountEquals(1)
                releaseRetry.signalAndAwait { waitIdle { harness.remote.inputs.size == 1 } }
            }
        }
    }

    @Test
    fun confirmedResetShowsNewerMessageNoticeAfterForegroundHistoryRefreshes() {
        withLatchGate { enteredReset, releaseReset ->
            val reset = gatedReset(enteredReset, releaseReset)
            withMountedHarness(setup = { it.reset = { reset() } }) { harness ->
                openAndConfirmReset()
                waitIdle { enteredReset.count == 0L }
                harness.remote.set(RecoveryApi.input(), RecoveryApi.failure(), RecoveryApi.input(3))
                compose.runOnUiThread { harness.history.refresh() }
                waitIdle { harness.recovery.uiState.value.selection == null }
                releaseReset.countDown()
                compose.waitUntilAtLeastOneExists(hasText(newerMessageCopy), 10_000)
                assertMissing("Reset usage and continue", "Try again")
                assertEquals(1, harness.remote.resets.size)
                assertTrue(harness.remote.inputs.isEmpty())
                assertNull(harness.recovery.uiState.value.selection)
            }
        }
    }

    @Test
    fun billingRecoveryShowsDelayedSkeletonAndReadFailureWithoutShiftingOpenCredits() {
        var openedCredits = 0
        withLatchGate { enteredBilling, releaseBilling ->
            withMountedHarness(
                failureReason = "insufficient_credits",
                includeOverlay = false,
                onOpenCredits = { openedCredits++ },
                wrapApi = gateCommand("/api/billing/status", enteredBilling, releaseBilling),
            ) {
                waitIdle { enteredBilling.count == 0L }
                waitAny(hasTestTag("assistant_recovery_skeleton"))
                tag("assistant_recovery_skeleton")
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.ContentDescription,
                            listOf("Loading recovery options…"),
                        ),
                    )
                val openCredits = text("Open Credit balance")
                openCredits.assertDisplayedAndEnabled()
                val loadingTop = openCredits.bounds().top
                releaseBilling.signalAndAwait { compose.waitForCardText("Okou credits") }
                assertEquals(loadingTop, openCredits.bounds().top)
                openCredits.clickAndExpect { assertEquals(1, openedCredits) }
            }
        }
        compose.activityRule.scenario.recreate()
        withMountedHarness(
            failureReason = "insufficient_credits",
            includeOverlay = false,
            onOpenCredits = { openedCredits++ },
            setup = { it.readStatus = 503 },
        ) {
            compose.waitForCardText("Recovery options are unavailable.")
            text("Recovery options are unavailable.").assertIsDisplayed().assert(politeLiveRegion)
            text("Open Credit balance").assertDisplayedAndEnabled()
        }
    }

    @Test
    fun initialRecoveryResetRetainsKeyboardFocusWhileResetting() = compose.withKeyboardInput {
        withLatchGate { enteredReset, releaseReset ->
            val reset = gatedReset(enteredReset, releaseReset)
            withMountedHarness(setup = { it.reset = { reset() } }) { harness ->
                focusAndClick(panelResetButton)
                clickNode(dialogConfirmButton)
                waitIdle { enteredReset.count == 0L }
                awaitDisabledFocused(
                    button("Preparing to continue…") and !hasAnyAncestor(isDialog()),
                )
                compose.onAllNodesWithText("Preparing to continue…").assertCountEquals(1)
                node(button("Try again")).assertIsNotEnabled().assert(isNotFocusable())
                releaseReset.signalAndAwait { waitIdle { harness.remote.inputs.size == 1 } }
            }
        }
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

    @Test
    fun continueAfterNoCreditHidesStaleNoCreditErrorWhilePreparing() = compose.withKeyboardInput {
        withLatchGate { enteredValidate, releaseValidate ->
            var gateValidate = false
            withMountedHarness(
                setup = { it.reset = { resetResponse("noCredit") } },
                wrapApi =
                    gateCommand(
                        "/api/me/3rd-party-subscriptions",
                        enteredValidate,
                        releaseValidate,
                        enabled = { gateValidate },
                    ),
            ) { harness ->
                openAndConfirmReset()
                val noCredits = "The previous reset found no available credit."
                compose.waitForCardText(noCredits)
                text(noCredits).assertIsDisplayed()
                gateValidate = true
                focusAndClick(button("Try again"))
                waitIdle { enteredValidate.count == 0L }
                awaitDisabledFocused(button("Preparing to continue…"))
                text(noCredits).assertDoesNotExist()
                releaseValidate.signalAndAwait { waitIdle { harness.remote.inputs.size == 1 } }
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp")
    fun narrowLargeTextResetConfirmsTheExactAccountAndRechecksWithTheOriginalKey(): Unit =
        withGatedResetFixture { fixture, _, releaseRetry ->
            val writes = CopyOnWriteArrayList<Pair<String, String>>()
            val credits = AtomicInteger(1)
            fixture.stubResetApi(onRead = { subscriptionResponse(credits.get()) }) { request ->
                assertEquals("POST", request.method)
                val key = request.jsonBody().str("idempotencyKey")
                writes += checkNotNull(request.path) to key
                credits.set(0)
                if (writes.size == 1) httpStatusResponse(503)
                else {
                    releaseRetry.awaitRelease()
                    resetResponse("alreadyRedeemed")
                }
            }
            val visible = mutableStateOf(true)
            renderResetCard(fixture, fontScale = 2f, showCard = { visible.value })
            openReset()
            compose.waitForCardText(resetIdentity)
            text("Weekly limit").scrollAndAssertDisplayed()
            val reset = hasText("Reset usage") and hasClickAction() and inApprovalSheet
            node(reset).assertIsDisplayed()
            val bounds = node(reset).bounds()
            assertTrue(bounds.right <= 320.dp && bounds.bottom - bounds.top >= 48.dp)
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            onIdle { visible.value = false }
            text(resetIdentity).assertDoesNotExist()
            text("This uses one reset credit for $resetIdentity.").assertIsDisplayed()
            onIdle { visible.value = true }
            compose.tapCardAction("Cancel", fromDialog = true)
            assertTrue(writes.isEmpty())
            tapInReset("Reset usage")
            compose.tapCardAction("Reset usage", fromDialog = true)
            openReset()
            compose.waitForCardText("The original reset is still unconfirmed.")
            compose.assertStatusColor(
                "The original reset is still unconfirmed.",
                resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurfaceVariant,
            )
            compose.onApprovalText(resetIdentity).scrollAndAssertDisplayed()
            tapInReset("Check original reset")
            compose.waitUntil(5_000) { writes.size == 2 }
            compose.waitForCardText("Checking the original request…")
            compose.onApprovalText(resetIdentity).scrollAndAssertDisplayed()
            releaseRetry.signalAndAwait { awaitTexts("This reset link was already redeemed.", "0") }
            compose.onApprovalText(resetIdentity).scrollAndAssertDisplayed()
            val expected =
                List(2) {
                    "/api/me/model-provider-accounts/$resetAccountId/subscription-reset" to resetKey
                }
            assertEquals(expected, writes)
        }

    @Test
    fun resetKeepsAccountVisibleThroughReadFailureAndRecoversOnForeground() =
        withGatedResetFixture { fixture, _, releaseRefresh ->
            val reads = AtomicInteger()
            val replacement = "updated@example.test"
            fixture.stubResetApi({
                when (reads.incrementAndGet()) {
                    1 -> subscriptionResponse(1)
                    2 -> {
                        releaseRefresh.awaitRelease(10)
                        httpStatusResponse(400)
                    }
                    else -> subscriptionResponse(1, replacement)
                }
            })
            renderResetCard(fixture)
            openReset()
            compose.waitForCardText(resetIdentity)
            val account = compose.onApprovalText(resetIdentity)
            val reset = node(hasText("Reset usage") and hasClickAction() and inApprovalSheet)
            reset.assertIsEnabled()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor("Weekly limit", colors.onSurface)
            val weeklyLabelBounds = unmergedText("Weekly limit").bounds()
            assertTrue(unmergedText("62% remaining").bounds().left >= weeklyLabelBounds.right)
            compose.reenterForeground()
            compose.waitUntil(5_000) { reads.get() == 2 }
            account.assertIsDisplayed()
            reset.assertIsNotEnabled()
            releaseRefresh.countDown()
            compose.waitForCardText("Couldn’t check this request.")
            account.assertIsDisplayed()
            reset.assertIsNotEnabled()
            text("Try again").assertDoesNotExist()
            compose.reenterForeground()
            compose.waitForCardText(replacement)
            account.assertDoesNotExist()
            reset.assertIsEnabled()
        }

    @Test
    fun resetAsksForConfirmationAgainWhenTheLiveAccountLabelChanges() =
        withResetFixture { fixture ->
            val email = AtomicReference(resetIdentity)
            val writes = AtomicInteger()
            val changes = changeFlow()
            fixture.stubResetApi(
                onRead = { subscriptionResponse(if (writes.get() == 0) 1 else 0, email.get()) },
            ) {
                writes.incrementAndGet()
                resetResponse()
            }
            renderResetCard(fixture, invalidations = changes)
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            val replacement = "newest@example.test"
            onIdle {
                email.set(replacement)
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilAtLeastOneExists(hasText(replacement, substring = true), 10_000)
            node(cardResetDialogButton).assertIsNotEnabled()
            assertEquals(0, writes.get())
            compose.tapCardAction("Cancel", fromDialog = true)
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for $replacement.")
            node(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            openReset()
            compose.waitForCardText("Subscription usage window reset.")
            compose.waitForCardText("0")
            compose.onApprovalText(replacement).assertIsDisplayed()
            assertEquals(1, writes.get())
        }

    @Test
    fun visibleResetRefreshesCreditsWhenAnotherClientUsesTheAccount() =
        withResetFixture { fixture ->
            val credits = AtomicInteger(1)
            val changes = changeFlow()
            fixture.stubResetApi(onRead = { subscriptionResponse(credits.get()) })
            renderResetCard(fixture, invalidations = changes)
            val reset = hasText("Reset usage") and hasClickAction() and inApprovalSheet
            openReset()
            compose.waitUntilAtLeastOneExists(reset, 5_000)
            onIdle {
                credits.set(0)
                check(changes.tryEmit(Unit))
            }
            compose.waitForCardText("No reset credits remaining.")
            node(reset).assertDoesNotExist()
        }

    @Test
    fun completedResetRefreshesQuotaAndCreditsWithoutLosingTheOutcome() =
        withResetFixture { fixture ->
            val writes = AtomicInteger()
            val credits = AtomicInteger(1)
            val remaining = AtomicInteger(62)
            val changes = changeFlow()
            fixture.stubResetApi(
                onRead = { subscriptionResponse(credits.get(), weeklyRemaining = remaining.get()) },
            ) {
                writes.incrementAndGet()
                credits.set(0)
                remaining.set(100)
                resetResponse()
            }
            renderResetCard(fixture, invalidations = changes)
            tapInReset("Reset usage")
            compose.tapCardAction("Reset usage", fromDialog = true)
            openReset()
            compose.waitForCardText("Subscription usage window reset.")
            compose.waitForCardText("100% remaining")
            compose.waitForCardText("0")
            onIdle {
                credits.set(2)
                remaining.set(97)
                check(changes.tryEmit(Unit))
            }
            compose.waitForCardText("97% remaining")
            compose.waitForCardText("2")
            compose.onApprovalText("Subscription usage window reset.").assertIsDisplayed()
            node(hasText("Reset usage") and hasClickAction() and inApprovalSheet)
                .assertDoesNotExist()
            assertEquals(1, writes.get())
        }

    @Test
    fun nonCodexResetLinkShowsUnsupportedEvenWhenTheAccountReportsCredits() =
        withResetFixture { fixture ->
            fixture.stubResetApi({
                subscriptionResponse(
                    1,
                    type = "claude-code-oauth-token",
                    framework = "claude-code",
                )
            })
            renderResetCard(fixture)
            openReset()
            compose.waitForCardText("This subscription does not support usage resets.")
            text("Action unavailable").assertDoesNotExist()
            node(hasText("Reset usage") and hasClickAction() and inApprovalSheet)
                .assertDoesNotExist()
        }

    @Test
    fun refreshPreservesWarningNoticesAndApplyingKeepsDisabledButton() =
        withGatedResetFixture { fixture, refreshEntered, releaseRefresh ->
            withLatchGate { applyEntered, releaseApply ->
                val credits = AtomicInteger(0)
                val reads = AtomicInteger()
                val changes = changeFlow()
                fixture.stubResetApi(
                    onRead = {
                        if (reads.incrementAndGet() == 2) {
                            refreshEntered.countDown()
                            releaseRefresh.awaitRelease()
                        }
                        subscriptionResponse(credits.get())
                    },
                ) {
                    applyEntered.countDown()
                    releaseApply.awaitRelease()
                    credits.set(0)
                    resetResponse()
                }
                renderResetCard(fixture, invalidations = changes)
                val noCredits = "No reset credits remaining."
                openReset()
                compose.waitForCardText(noCredits)
                val resetButton = hasText("Reset usage") and hasClickAction() and inApprovalSheet
                node(resetButton).assertDoesNotExist()
                credits.set(1)
                onIdle { check(changes.tryEmit(Unit)) }
                assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
                compose.expectAfterIdle { compose.onApprovalText(noCredits).assertIsDisplayed() }
                releaseRefresh.countDown()
                compose.waitUntilAtLeastOneExists(resetButton and isEnabled(), 10_000)
                tapInReset("Reset usage")
                compose.tapCardAction("Reset usage", fromDialog = true)
                assertTrue(applyEntered.await(5, TimeUnit.SECONDS))
                openReset()
                compose.waitForCardText("Resetting usage…")
                node(hasText("Resetting usage…") and hasClickAction() and inApprovalSheet)
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
            }
        }

    @Test
    fun retryResetRetainsKeyboardFocusWhileApplying() = compose.withKeyboardInput {
        withGatedResetFixture { fixture, retryEntered, releaseRetry ->
            val writes = AtomicInteger()
            val retry = gatedReset(retryEntered, releaseRetry, outcome = "alreadyRedeemed")
            fixture.stubResetApi(onRead = { subscriptionResponse(1) }) {
                if (writes.incrementAndGet() == 1) httpStatusResponse(503) else retry()
            }
            releaseLatches(releaseRetry) {
                renderResetCard(fixture)
                tapInReset("Reset usage")
                compose.tapCardAction("Reset usage", fromDialog = true)
                openReset()
                compose.waitForCardText("The original reset is still unconfirmed.")
                focusAndClick(
                    hasText("Check original reset") and hasClickAction() and inApprovalSheet,
                )
                assertTrue(retryEntered.await(5, TimeUnit.SECONDS))
                compose.waitForCardText("Checking the original request…")
                node(
                        hasText("Checking the original request…") and
                            hasClickAction() and
                            inApprovalSheet,
                    )
                    .assertIsNotEnabled()
                    .assertIsFocused()
            }
            compose.waitForCardText("This reset link was already redeemed.")
        }
    }

    @Test
    fun resetCardOmitsAccountFactAndUuidWhenAccountIdentityIsHidden() =
        withResetFixture { fixture ->
            fixture.stubResetApi(onRead = { subscriptionResponse(1, email = null) })
            renderResetCard(fixture)
            openReset()
            compose.waitForCardText("Weekly limit")
            assertMissing(text("Model account"), text(resetAccountId))
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for Model account.")
            compose.onNodeWithText(resetAccountId, substring = true).assertDoesNotExist()
        }

    private fun tapInReset(label: String) {
        val sheet = hasTestTag(ConversationApprovalSheetTag)
        if (compose.onAllNodes(sheet).fetchSemanticsNodes().isEmpty()) openReset()
        val action = hasText(label) and hasClickAction() and isEnabled() and inApprovalSheet
        compose.waitUntilAtLeastOneExists(action, 10_000)
        node(action).performClick()
    }

    private fun recoverySubscription(
        id: String,
        email: String? = null,
        workspaceName: String? = null,
        credits: Int = 2,
    ): String {
        val emailJson = email?.let { """"$it"""" } ?: "null"
        val workspaceJson = workspaceName?.let { """"$it"""" } ?: "null"
        return """{"subscriptions":[{"id":"$id","type":"codex-oauth-token","framework":"codex","isActive":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","accountEmail":$emailJson,"workspaceName":$workspaceJson,"subscriptionResetCredits":$credits,"subscriptionUsage":{"fiveHour":{"usedPercent":100,"remainingPercent":0,"resetAt":"2026-11-18T00:00:00.000Z","windowSeconds":18000},"weekly":null},"needsReconnect":false,"lastRefreshErrorCode":null}]}"""
    }

    private fun subscriptionResponse(
        credits: Int,
        email: String? = resetIdentity,
        type: String = "codex-oauth-token",
        framework: String = "codex",
        weeklyRemaining: Int = 62,
    ): MockResponse {
        val emailJson = email?.let { """"$it"""" } ?: "null"
        return """{"id":"$resetAccountId","type":"$type","framework":"$framework","accountEmail":$emailJson,"createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":$credits,"subscriptionUsage":{"weekly":{"remainingPercent":$weeklyRemaining,"usedPercent":${100 - weeklyRemaining},"resetAt":null,"windowSeconds":604800},"fiveHour":{"remainingPercent":40,"usedPercent":60,"resetAt":null,"windowSeconds":18000}}}"""
            .toJsonResponse()
    }
}

internal abstract class CodexResetCardFixture : ActivityComposeFixture() {
    private val resetThreadId = "10000000-0000-7000-8000-000000000001"
    protected val resetAccountId = "22222222-2222-4222-8222-222222222222"
    protected val resetKey = "33333333-3333-4333-8333-333333333333"
    protected val resetRequest = ConversationWorkspaceRequest.Reset(resetAccountId, resetKey)
    protected val resetIdentity = "codex-team-account@example.test"
    private val resetLink = "/subscriptions/$resetAccountId/reset?idempotencyKey=$resetKey"
    private val activeCardsJob = AtomicReference<Job?>(null)
    protected val activeResetModel = AtomicReference<CodexResetModel?>(null)

    protected fun openReset() = compose.openApproval("conversation_codex_reset")

    protected fun ChatListApiFixture.stubResetApi(
        onRead: () -> MockResponse,
        onReset: ((RecordedRequest) -> MockResponse)? = null,
    ): Unit = interceptCommand { request ->
        when (request.path) {
            "/api/me/subscriptions/$resetAccountId" -> onRead()
            "/api/me/model-provider-accounts/$resetAccountId/subscription-reset" ->
                onReset?.invoke(request)
            else -> null
        }
    }

    protected fun withResetFixture(block: (ChatListApiFixture) -> Unit): Unit =
        ChatListApiFixture().use { fixture ->
            activeCardsJob.set(null)
            activeResetModel.set(null)
            try {
                block(fixture)
            } finally {
                activeResetModel.set(null)
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    activeCardsJob.getAndSet(null)?.let { job ->
                        compose.runOnUiThread { job.cancel() }
                        waitMainIdle("codex reset cards cancellation to complete") {
                            job.isCompleted
                        }
                    }
                }
            }
        }

    protected fun renderResetCard(
        fixture: ChatListApiFixture,
        fontScale: Float? = 1f,
        invalidations: Flow<Unit> = emptyFlow(),
        showCard: () -> Boolean = { true },
    ): Unit =
        compose.renderMarkdownActionCard(
            threadId = resetThreadId,
            markdown = "[Reset usage]($resetLink)",
            invalidations = invalidations.map { ChatChanges(runModels = true) },
            fontScale = fontScale,
            includeOverlayHost = true,
            showCard = showCard,
        ) { scope ->
            activeCardsJob.set(scope.coroutineContext.job)
            val codexResets = CodexResetModel(fixture.service.conversationActions, {}, scope)
            activeResetModel.set(codexResets)
            ConversationActionCardStores(codexResets = codexResets)
        }
}
