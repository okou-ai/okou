package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.assertMissing
import ai.okou.android.bounds
import ai.okou.android.historyEventWire
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonBody
import ai.okou.android.jsonResponse
import ai.okou.android.node
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitAny
import ai.okou.android.waitIdle
import ai.okou.android.withKeyboardInput
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.unit.dp
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class RecoveryResetOverlayTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private fun button(label: String) = hasText(label) and hasClickAction()

    private val panelResetButton =
        button("Reset usage and continue") and !hasAnyAncestor(isDialog())
    private val dialogConfirmButton =
        button("Reset usage and continue") and hasAnyAncestor(isDialog())
    private val cardResetButton = button("Reset usage") and !hasAnyAncestor(isDialog())
    private val cardResetDialogButton = button("Reset usage") and hasAnyAncestor(isDialog())
    private val confirmationCopy = "This uses one reset credit for fixture@example.test."
    private val newerMessageCopy = "Usage reset. Sent messages will continue as usual."

    private fun withMountedHarness(
        failureReason: String = "usage_limit",
        showPanel: State<Boolean> = mutableStateOf(true),
        includeOverlay: Boolean = true,
        onOpenModelAccounts: ((Boolean) -> Unit)? = null,
        onOpenCredits: (() -> Unit)? = null,
        setup: (RecoveryApiFixture) -> Unit = {},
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
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalConversationActionCards provides harness.cards) {
                        if (includeOverlay) ConversationCardOverlayHost(harness.cards)
                        if (showPanel.value) {
                            AssistantRecoveryPanel(
                                harness.recovery,
                                harness.composer,
                                harness.target,
                                harness.failure,
                                onOpenModelAccounts = onOpenModelAccounts,
                                onOpenCredits = onOpenCredits,
                            )
                        }
                    }
                }
            }
            block(harness)
        }

    private fun awaitNode(matcher: SemanticsMatcher) {
        compose.waitUntilAtLeastOneExists(matcher, 10_000)
    }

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

    private fun confirmResetCard() {
        compose.tapCardAction("Reset usage")
        compose.tapCardAction("Reset usage", fromDialog = true)
    }

    private fun focusAndClick(matcher: SemanticsMatcher) {
        awaitNode(matcher and isEnabled())
        node(matcher).focusAndClick()
    }

    private fun awaitDisabledFocused(matcher: SemanticsMatcher) {
        awaitNode(matcher)
        node(matcher).assertIsNotEnabled().assertIsFocused()
    }

    private fun CountDownLatch.awaitRelease(seconds: Long = 5) {
        check(await(seconds, TimeUnit.SECONDS))
    }

    private fun resetResponse(outcome: String = "reset") =
        jsonResponse("""{"outcome":"$outcome"}""")

    private fun gatedReset(
        entered: CountDownLatch,
        release: CountDownLatch,
        outcome: String = "reset",
    ): () -> MockResponse = {
        entered.countDown()
        release.awaitRelease()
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
                entered.countDown()
                release.awaitRelease()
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
            compose.runOnIdle { showPanel.value = false }
            node(panelResetButton).assertDoesNotExist()
            text(confirmationCopy).assertIsDisplayed()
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
    fun recoveryResetDialogAutoClosesWhenRecoveryBecomesIneligible() {
        withMountedHarness { harness ->
            openResetDialog()
            compose.waitForCardText(confirmationCopy)
            harness.remote.credits = 0
            compose.runOnUiThread { harness.recovery.refresh() }
            waitIdle("Recovery reset overlay auto-closed") { harness.cards.activeOverlay == null }
            text(confirmationCopy).assertDoesNotExist()
        }
    }

    @Test
    fun confirmedResetWithQueuedMessageShowsNewerMessageNoteAndHidesActions() {
        withMountedHarness(
            setup = { remote ->
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(),
                    historyEventWire(
                        "33333333-3333-4333-8333-333333333333",
                        3,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Queued work"}]}}""",
                        run = null,
                    ),
                )
            },
        ) { harness ->
            openAndConfirmReset()
            compose.waitForCardText(newerMessageCopy)
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText(newerMessageCopy, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
            assertMissing(compose.onNode(button("Try again")), compose.onNode(panelResetButton))
            assertEquals(1, harness.remote.resets.size)
            assertEquals(0, harness.remote.inputs.size)
        }
    }

    @Test
    fun recoveryCheckOriginalResetRetainsKeyboardFocusWhileChecking() = compose.withKeyboardInput {
        withLatchGate { enteredRetry, releaseRetry ->
            val retry = gatedReset(enteredRetry, releaseRetry, outcome = "alreadyRedeemed")
            withMountedHarness(
                setup = { remote ->
                    var count = 0
                    remote.reset = {
                        if (++count == 1) {
                            jsonResponse("""{"error":{"code":"UNKNOWN","message":"Lost"}}""")
                                .setResponseCode(503)
                        } else {
                            retry()
                        }
                    }
                },
            ) { harness ->
                openAndConfirmReset()
                focusAndClick(button("Check original reset"))
                waitIdle { enteredRetry.count == 0L }
                awaitDisabledFocused(button("Checking the original request…"))
                text("The original reset is still unconfirmed.").assertDoesNotExist()
                compose.onAllNodesWithText("Checking the original request…").assertCountEquals(1)
                releaseRetry.countDown()
                waitIdle { harness.remote.inputs.size == 1 }
            }
        }
    }

    @Test
    fun confirmedResetShowsNewerMessageNoticeAfterForegroundHistoryRefreshes() {
        withLatchGate { enteredReset, releaseReset ->
            val reset = gatedReset(enteredReset, releaseReset)
            withMountedHarness(setup = { it.reset = { reset() } }) { harness ->
                openAndConfirmReset()
                awaitIdle { enteredReset.count == 0L }
                harness.remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(),
                    RecoveryApiFixture.input(3),
                )
                compose.runOnUiThread { harness.history.refresh() }
                awaitIdle { harness.recovery.uiState.value.selection == null }
                releaseReset.countDown()
                compose.waitUntilAtLeastOneExists(hasText(newerMessageCopy), 10_000)
                compose.onNodeWithText("Reset usage and continue").assertDoesNotExist()
                compose.onNodeWithText("Try again").assertDoesNotExist()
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
                openCredits.assertIsDisplayed().assertIsEnabled()
                val loadingTop = openCredits.bounds().top
                releaseBilling.countDown()
                compose.waitForCardText("Okou credits")
                assertEquals(loadingTop, openCredits.bounds().top)
                openCredits.performClick()
                assertEquals(1, openedCredits)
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
            text("Recovery options are unavailable.")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            text("Open Credit balance").assertIsDisplayed().assertIsEnabled()
        }
    }

    @Test
    fun initialRecoveryResetRetainsKeyboardFocusWhileResetting() = compose.withKeyboardInput {
        withLatchGate { enteredReset, releaseReset ->
            val reset = gatedReset(enteredReset, releaseReset)
            withMountedHarness(setup = { it.reset = { reset() } }) { harness ->
                focusAndClick(panelResetButton)
                clickNode(dialogConfirmButton)
                awaitIdle { enteredReset.count == 0L }
                awaitDisabledFocused(
                    button("Preparing to continue…") and !hasAnyAncestor(isDialog()),
                )
                compose.onAllNodesWithText("Preparing to continue…").assertCountEquals(1)
                compose.onNode(button("Try again")).assertIsNotEnabled().assert(isNotFocusable())
                releaseReset.countDown()
                awaitIdle { harness.remote.inputs.size == 1 }
            }
        }
    }

    @Test
    fun openModelAccountsGuardsAgainstStaleFailureSelection() {
        val opens = mutableListOf<Boolean>()
        withMountedHarness(
            failureReason = "reconnect_required",
            onOpenModelAccounts = { opens += it },
        ) { harness ->
            val accountsButton = button("Open Subscriptions")
            clickNode(accountsButton)
            assertEquals(1, opens.size)
            val clickAction =
                checkNotNull(
                    node(accountsButton)
                        .fetchSemanticsNode()
                        .config[SemanticsActions.OnClick]
                        .action,
                )
            compose.runOnUiThread {
                harness.history.close()
                clickAction()
            }
            compose.waitForIdle()
            assertEquals(1, opens.size)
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
                compose.onNodeWithText(noCredits).assertIsDisplayed()
                gateValidate = true
                focusAndClick(button("Try again"))
                awaitIdle { enteredValidate.count == 0L }
                awaitDisabledFocused(button("Preparing to continue…"))
                compose.onNodeWithText(noCredits).assertDoesNotExist()
                releaseValidate.countDown()
                awaitIdle { harness.remote.inputs.size == 1 }
            }
        }
    }

    private val resetThreadId = "10000000-0000-7000-8000-000000000001"
    private val resetAccountId = "22222222-2222-4222-8222-222222222222"
    private val resetKey = "33333333-3333-4333-8333-333333333333"
    private val resetIdentity = "codex-team-account@example.test"
    private val resetLink = "/subscriptions/$resetAccountId/reset?idempotencyKey=$resetKey"
    private val activeCardsJob = AtomicReference<Job?>(null)

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp")
    fun narrowLargeTextResetConfirmsTheExactAccountAndRechecksWithTheOriginalKey() {
        withGatedResetFixture { fixture, _, releaseRetry ->
            val writes = CopyOnWriteArrayList<Pair<String, String>>()
            val credits = AtomicInteger(1)
            fixture.stubResetApi(
                onRead = { subscriptionResponse(credits.get()) },
                onReset = { request ->
                    assertEquals("POST", request.method)
                    val key = request.jsonBody().getValue("idempotencyKey").jsonPrimitive.content
                    writes += checkNotNull(request.path) to key
                    credits.set(0)
                    if (writes.size == 1) httpStatusResponse(503)
                    else {
                        releaseRetry.awaitRelease()
                        resetResponse("alreadyRedeemed")
                    }
                },
            )
            val visible = mutableStateOf(true)
            renderResetCard(fixture, fontScale = 2f, showCard = { visible.value })
            openReset()
            compose.waitForCardText(resetIdentity)
            compose.onNodeWithText("Weekly limit").performScrollTo().assertIsDisplayed()
            val reset = hasText("Reset usage") and hasClickAction() and inApprovalSheet
            compose.onNode(reset).assertIsDisplayed()
            val bounds = compose.onNode(reset).getUnclippedBoundsInRoot()
            assertTrue(bounds.right <= 320.dp && bounds.bottom - bounds.top >= 48.dp)
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithText(resetIdentity).assertDoesNotExist()
            compose
                .onNodeWithText("This uses one reset credit for $resetIdentity.")
                .assertIsDisplayed()
            compose.runOnIdle { visible.value = true }
            compose.tapCardAction("Cancel", fromDialog = true)
            assertTrue(writes.isEmpty())
            tapInReset("Reset usage")
            compose.tapCardAction("Reset usage", fromDialog = true)
            openReset()
            compose.waitForCardText("The original reset is still unconfirmed.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor(
                "The original reset is still unconfirmed.",
                colors.onSurfaceVariant,
            )
            compose.onApprovalText(resetIdentity).performScrollTo().assertIsDisplayed()
            tapInReset("Check original reset")
            compose.waitUntil(5_000) { writes.size == 2 }
            compose.waitForCardText("Checking the original request…")
            compose.onApprovalText(resetIdentity).performScrollTo().assertIsDisplayed()
            releaseRetry.countDown()
            awaitTexts("This reset link was already redeemed.", "0")
            compose.onApprovalText(resetIdentity).performScrollTo().assertIsDisplayed()
            assertEquals(
                List(2) {
                    "/api/me/model-provider-accounts/$resetAccountId/subscription-reset" to resetKey
                },
                writes,
            )
        }
    }

    @Test
    fun resetKeepsAccountVisibleThroughReadFailureAndRecoversOnForeground() {
        withGatedResetFixture { fixture, _, releaseRefresh ->
            val reads = AtomicInteger()
            val replacement = "updated@example.test"
            fixture.stubResetApi(
                onRead = {
                    when (reads.incrementAndGet()) {
                        1 -> subscriptionResponse(1)
                        2 -> {
                            releaseRefresh.awaitRelease(10)
                            httpStatusResponse(400)
                        }
                        else -> subscriptionResponse(1, replacement)
                    }
                },
            )
            renderResetCard(fixture)
            openReset()
            compose.waitForCardText(resetIdentity)
            val account = compose.onApprovalText(resetIdentity)
            val reset =
                compose.onNode(hasText("Reset usage") and hasClickAction() and inApprovalSheet)
            reset.assertIsEnabled()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor("Weekly limit", colors.onSurface)
            val weeklyLabelBounds =
                compose.onNodeWithText("Weekly limit", useUnmergedTree = true).bounds()
            val weeklyValueBounds =
                compose.onNodeWithText("62% remaining", useUnmergedTree = true).bounds()
            assertTrue(weeklyValueBounds.left >= weeklyLabelBounds.right)
            compose.reenterForeground()
            compose.waitUntil(5_000) { reads.get() == 2 }
            account.assertIsDisplayed()
            reset.assertIsNotEnabled()
            releaseRefresh.countDown()
            compose.waitForCardText("Couldn’t check this request.")
            account.assertIsDisplayed()
            reset.assertIsNotEnabled()
            compose.onNodeWithText("Try again").assertDoesNotExist()
            compose.reenterForeground()
            compose.waitForCardText(replacement)
            account.assertDoesNotExist()
            reset.assertIsEnabled()
        }
    }

    @Test
    fun resetAsksForConfirmationAgainWhenTheLiveAccountLabelChanges() {
        withResetFixture { fixture ->
            val email = AtomicReference(resetIdentity)
            val writes = AtomicInteger()
            val changes = changeFlow()
            fixture.stubResetApi(
                onRead = { subscriptionResponse(if (writes.get() == 0) 1 else 0, email.get()) },
                onReset = {
                    writes.incrementAndGet()
                    resetResponse()
                },
            )
            renderResetCard(fixture, invalidations = changes)
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            val replacement = "newest@example.test"
            compose.runOnIdle {
                email.set(replacement)
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilAtLeastOneExists(hasText(replacement, substring = true), 10_000)
            compose.onNode(cardResetDialogButton).assertIsNotEnabled()
            assertEquals(0, writes.get())
            compose.tapCardAction("Cancel", fromDialog = true)
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for $replacement.")
            compose
                .onNode(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            openReset()
            compose.waitForCardText("Subscription usage window reset.")
            compose.waitForCardText("0")
            compose.onApprovalText(replacement).assertIsDisplayed()
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun visibleResetRefreshesCreditsWhenAnotherClientUsesTheAccount() {
        withResetFixture { fixture ->
            val credits = AtomicInteger(1)
            val changes = changeFlow()
            fixture.stubResetApi(onRead = { subscriptionResponse(credits.get()) })
            renderResetCard(fixture, "[Reset usage]($resetLink)", invalidations = changes)
            val reset = hasText("Reset usage") and hasClickAction() and inApprovalSheet
            openReset()
            compose.waitUntilAtLeastOneExists(reset, 5_000)
            compose.runOnIdle {
                credits.set(0)
                check(changes.tryEmit(Unit))
            }
            compose.waitForCardText("No reset credits remaining.")
            compose.onNode(reset).assertDoesNotExist()
        }
    }

    @Test
    fun completedResetRefreshesQuotaAndCreditsWithoutLosingTheOutcome() {
        withResetFixture { fixture ->
            val writes = AtomicInteger()
            val credits = AtomicInteger(1)
            val remaining = AtomicInteger(62)
            val changes = changeFlow()
            fixture.stubResetApi(
                onRead = {
                    subscriptionResponse(credits.get(), weeklyRemaining = remaining.get())
                },
                onReset = {
                    writes.incrementAndGet()
                    credits.set(0)
                    remaining.set(100)
                    resetResponse()
                },
            )
            renderResetCard(fixture, "[Reset usage]($resetLink)", invalidations = changes)
            tapInReset("Reset usage")
            compose.tapCardAction("Reset usage", fromDialog = true)
            openReset()
            compose.waitForCardText("Subscription usage window reset.")
            compose.waitForCardText("100% remaining")
            compose.waitForCardText("0")
            compose.runOnIdle {
                credits.set(2)
                remaining.set(97)
                check(changes.tryEmit(Unit))
            }
            compose.waitForCardText("97% remaining")
            compose.waitForCardText("2")
            compose.onApprovalText("Subscription usage window reset.").assertIsDisplayed()
            compose
                .onNode(hasText("Reset usage") and hasClickAction() and inApprovalSheet)
                .assertDoesNotExist()
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun nonCodexResetLinkShowsUnsupportedEvenWhenTheAccountReportsCredits() {
        withResetFixture { fixture ->
            fixture.stubResetApi(
                onRead = {
                    subscriptionResponse(
                        1,
                        type = "claude-code-oauth-token",
                        framework = "claude-code",
                    )
                },
            )
            renderResetCard(fixture, "[Reset usage]($resetLink)")
            openReset()
            compose.waitForCardText("This subscription does not support usage resets.")
            compose.onNodeWithText("Action unavailable").assertDoesNotExist()
            compose
                .onNode(hasText("Reset usage") and hasClickAction() and inApprovalSheet)
                .assertDoesNotExist()
        }
    }

    @Test
    fun refreshPreservesWarningNoticesAndApplyingKeepsDisabledButton() {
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
                    onReset = {
                        applyEntered.countDown()
                        releaseApply.awaitRelease()
                        credits.set(0)
                        resetResponse()
                    },
                )
                renderResetCard(fixture, invalidations = changes)
                val noCredits = "No reset credits remaining."
                openReset()
                compose.waitForCardText(noCredits)
                val resetButton = hasText("Reset usage") and hasClickAction() and inApprovalSheet
                compose.onNode(resetButton).assertDoesNotExist()
                credits.set(1)
                compose.runOnIdle { check(changes.tryEmit(Unit)) }
                assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
                compose.waitForIdle()
                compose.onApprovalText(noCredits).assertIsDisplayed()
                releaseRefresh.countDown()
                compose.waitUntilAtLeastOneExists(resetButton and isEnabled(), 10_000)
                tapInReset("Reset usage")
                compose.tapCardAction("Reset usage", fromDialog = true)
                assertTrue(applyEntered.await(5, TimeUnit.SECONDS))
                openReset()
                compose.waitForCardText("Resetting usage…")
                compose
                    .onNode(hasText("Resetting usage…") and hasClickAction() and inApprovalSheet)
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
            }
        }
    }

    @Test
    fun retryResetRetainsKeyboardFocusWhileApplying() = compose.withKeyboardInput {
        withGatedResetFixture { fixture, retryEntered, releaseRetry ->
            val writes = AtomicInteger()
            val retry = gatedReset(retryEntered, releaseRetry, outcome = "alreadyRedeemed")
            fixture.stubResetApi(
                onRead = { subscriptionResponse(1) },
                onReset = {
                    if (writes.incrementAndGet() == 1) httpStatusResponse(503) else retry()
                },
            )
            releaseLatches(releaseRetry) {
                renderResetCard(fixture, "[Reset usage]($resetLink)")
                tapInReset("Reset usage")
                compose.tapCardAction("Reset usage", fromDialog = true)
                openReset()
                compose.waitForCardText("The original reset is still unconfirmed.")
                focusAndClick(
                    hasText("Check original reset") and hasClickAction() and inApprovalSheet,
                )
                assertTrue(retryEntered.await(5, TimeUnit.SECONDS))
                compose.waitForCardText("Checking the original request…")
                compose
                    .onNode(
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
    fun resetCardOmitsAccountFactAndUuidWhenAccountIdentityIsHidden() {
        withResetFixture { fixture ->
            fixture.stubResetApi(onRead = { subscriptionResponse(1, email = null) })
            renderResetCard(fixture, "[Reset usage]($resetLink)")
            openReset()
            compose.waitForCardText("Weekly limit")
            compose.onNodeWithText("Model account").assertDoesNotExist()
            compose.onNodeWithText(resetAccountId).assertDoesNotExist()
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for Model account.")
            compose.onNodeWithText(resetAccountId, substring = true).assertDoesNotExist()
        }
    }

    private fun openReset() = compose.openApproval("conversation_codex_reset")

    private fun tapInReset(label: String) {
        val sheet = hasTestTag(ConversationApprovalSheetTag)
        if (compose.onAllNodes(sheet).fetchSemanticsNodes().isEmpty()) openReset()
        val action = hasText(label) and hasClickAction() and isEnabled() and inApprovalSheet
        compose.waitUntilAtLeastOneExists(action, 10_000)
        compose.onNode(action).performClick()
    }

    private fun ChatListApiFixture.stubResetApi(
        onRead: () -> MockResponse,
        onReset: ((RecordedRequest) -> MockResponse)? = null,
    ) {
        interceptCommand { request ->
            when (request.path) {
                "/api/me/subscriptions/$resetAccountId" -> onRead()
                "/api/me/model-provider-accounts/$resetAccountId/subscription-reset" ->
                    onReset?.invoke(request)
                else -> null
            }
        }
    }

    private fun withResetFixture(block: (ChatListApiFixture) -> Unit) {
        ChatListApiFixture().use { fixture ->
            activeCardsJob.set(null)
            try {
                block(fixture)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    activeCardsJob.getAndSet(null)?.let { job ->
                        compose.runOnUiThread { job.cancel() }
                        compose.waitUntil("codex reset cards cancellation to complete", 10_000) {
                            shadowOf(Looper.getMainLooper()).idle()
                            job.isCompleted
                        }
                    }
                }
            }
        }
    }

    private fun renderResetCard(
        fixture: ChatListApiFixture,
        markdown: String = "[Reset usage]($resetLink)",
        fontScale: Float = 1f,
        invalidations: Flow<Unit> = emptyFlow(),
        showCard: () -> Boolean = { true },
    ) {
        compose.renderMarkdownActionCard(
            threadId = resetThreadId,
            markdown = markdown,
            invalidations = invalidations.map { ChatChanges(runModels = true) },
            fontScale = fontScale,
            includeOverlayHost = true,
            showCard = showCard,
        ) { scope ->
            activeCardsJob.set(scope.coroutineContext.job)
            ConversationActionCardStores(
                codexResets = CodexResetModel(fixture.service.conversationActions, {}, scope),
            )
        }
    }

    private fun subscriptionResponse(
        credits: Int,
        email: String? = resetIdentity,
        type: String = "codex-oauth-token",
        framework: String = "codex",
        weeklyRemaining: Int = 62,
    ): MockResponse {
        val emailJson = email?.let { """"$it"""" } ?: "null"
        return jsonResponse(
            """{"id":"$resetAccountId","type":"$type","framework":"$framework","accountEmail":$emailJson,"createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":$credits,"subscriptionUsage":{"weekly":{"remainingPercent":$weeklyRemaining,"usedPercent":${100 - weeklyRemaining},"resetAt":null,"windowSeconds":604800},"fiveHour":{"remainingPercent":40,"usedPercent":60,"resetAt":null,"windowSeconds":18000}}}""",
        )
    }

    private fun awaitIdle(description: String? = null, condition: () -> Boolean) {
        if (description != null) {
            compose.waitUntil(description, 10_000) { compose.runOnIdle(condition) }
        } else {
            compose.waitUntil(10_000) { compose.runOnIdle(condition) }
        }
    }
}
