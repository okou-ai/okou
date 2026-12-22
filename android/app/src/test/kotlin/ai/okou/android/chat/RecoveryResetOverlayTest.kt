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
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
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
            text(newerMessageCopy, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
            assertMissing(node(button("Continue")), node(panelResetButton))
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

                waitIdle { enteredReset.count == 0L }
                harness.remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(),
                    RecoveryApiFixture.input(3),
                )
                compose.runOnUiThread { harness.history.refresh() }
                waitIdle { harness.recovery.uiState.value.selection == null }
                releaseReset.countDown()

                compose.waitForCardText(newerMessageCopy)
                assertMissing(
                    text("Reset usage and continue"),
                    text("Continue"),
                    text("Retry"),
                )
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

                waitIdle { enteredReset.count == 0L }
                awaitDisabledFocused(
                    button("Preparing to continue…") and !hasAnyAncestor(isDialog()),
                )
                compose.onAllNodesWithText("Preparing to continue…").assertCountEquals(1)
                node(button("Continue")).assertIsNotEnabled().assert(isNotFocusable())
                releaseReset.countDown()
                waitIdle { harness.remote.inputs.size == 1 }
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
            val accountsButton = button("Open Model accounts")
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
                text(noCredits).assertIsDisplayed()

                gateValidate = true
                focusAndClick(button("Continue"))
                waitIdle { enteredValidate.count == 0L }
                awaitDisabledFocused(button("Preparing to continue…"))
                text(noCredits).assertDoesNotExist()

                releaseValidate.countDown()
                waitIdle { harness.remote.inputs.size == 1 }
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
            compose.waitForCardText(resetIdentity)
            text("Weekly quota").performScrollTo().assertIsDisplayed()
            node(cardResetButton).performScrollTo().assertIsDisplayed()
            val bounds = node(cardResetButton).bounds()
            assertTrue(bounds.right <= 320.dp && bounds.bottom - bounds.top >= 48.dp)
            compose.tapCardAction("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            compose.runOnIdle { visible.value = false }
            text(resetIdentity).assertDoesNotExist()
            text("This uses one reset credit for $resetIdentity.").assertIsDisplayed()
            compose.runOnIdle { visible.value = true }
            compose.tapCardAction("Cancel", fromDialog = true)
            assertTrue(writes.isEmpty())
            awaitNode(cardResetButton and isEnabled())
            node(cardResetButton).performScrollTo()
            confirmResetCard()
            compose.waitForCardText("The original reset is still unconfirmed.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor(
                "The original reset is still unconfirmed.",
                colors.onSurfaceVariant,
            )
            text(resetIdentity).performScrollTo().assertIsDisplayed()
            compose.tapCardAction("Check original reset")
            compose.waitUntil(5_000) { writes.size == 2 }
            compose.waitForCardText("Checking the original request…")
            text(resetIdentity).performScrollTo().assertIsDisplayed()
            releaseRetry.countDown()
            awaitTexts("This reset request has already been redeemed.", "0")
            text(resetIdentity).performScrollTo().assertIsDisplayed()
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
            compose.waitForCardText(resetIdentity)
            val account = text(resetIdentity)
            val reset = node(cardResetButton)
            reset.assertIsEnabled()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor("Weekly quota", colors.onSurface)
            val weeklyLabelBounds = text("Weekly quota", useUnmergedTree = true).bounds()
            val weeklyValueBounds = text("62%", useUnmergedTree = true).bounds()
            assertTrue(weeklyValueBounds.left >= weeklyLabelBounds.right)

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
            compose.tapCardAction("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            val replacement = "newest@example.test"
            compose.emitUnitChange(changes) { email.set(replacement) }
            compose.waitForCardText(replacement)
            node(cardResetDialogButton).assertIsNotEnabled()
            assertEquals(0, writes.get())

            compose.tapCardAction("Cancel", fromDialog = true)
            compose.tapCardAction("Reset usage")
            compose.waitForCardText("This uses one reset credit for $replacement.")
            node(cardResetDialogButton).assertIsEnabled().performSemanticsAction(
                SemanticsActions.OnClick,
            ) {
                assertTrue(it())
            }
            awaitTexts("Codex usage reset", "0")
            text(replacement).assertIsDisplayed()
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun visibleResetRefreshesCreditsWhenAnotherClientUsesTheAccount() {
        withResetFixture { fixture ->
            val credits = AtomicInteger(1)
            val changes = changeFlow()
            fixture.stubResetApi(onRead = { subscriptionResponse(credits.get()) })
            renderResetCard(fixture, invalidations = changes)
            awaitNode(cardResetButton)
            compose.emitUnitChange(changes) { credits.set(0) }
            compose.waitForCardText("There are no reset credits available.")
            node(cardResetButton).assertDoesNotExist()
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
            renderResetCard(fixture, invalidations = changes)
            confirmResetCard()
            awaitTexts("Codex usage reset", "100%", "0")
            compose.emitUnitChange(changes) {
                credits.set(2)
                remaining.set(97)
            }
            awaitTexts("97%", "2")
            text("Codex usage reset").assertIsDisplayed()
            node(cardResetButton).assertDoesNotExist()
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
            renderResetCard(fixture)
            compose.waitForCardText("Usage resets are unavailable for this account.")
            assertMissing(text("Action unavailable"), node(cardResetButton))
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
                val noCredits = "There are no reset credits available."
                compose.waitForCardText(noCredits)
                node(cardResetButton).assertDoesNotExist()

                compose.emitUnitChange(changes) { credits.set(1) }
                refreshEntered.awaitRelease()
                compose.waitForIdle()
                text(noCredits).assertIsDisplayed()

                releaseRefresh.countDown()
                awaitNode(cardResetButton and isEnabled())

                confirmResetCard()
                applyEntered.awaitRelease()
                compose.waitForCardText("Resetting Codex usage…")
                node(button("Resetting Codex usage…")).assertIsDisplayed().assertIsNotEnabled()
                releaseApply.countDown()
                awaitTexts("Codex usage reset", "0")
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
            renderResetCard(fixture)
            confirmResetCard()
            compose.waitForCardText("The original reset is still unconfirmed.")
            focusAndClick(button("Check original reset"))
            retryEntered.awaitRelease()
            awaitDisabledFocused(button("Checking the original request…"))
            releaseRetry.countDown()
            compose.waitForCardText("This reset request has already been redeemed.")
        }
    }

    @Test
    fun resetCardOmitsAccountFactAndUuidWhenAccountIdentityIsHidden() {
        withResetFixture { fixture ->
            fixture.stubResetApi(onRead = { subscriptionResponse(1, email = null) })
            renderResetCard(fixture)
            compose.waitForCardText("Weekly quota")
            assertMissing(text("Model account"), text(resetAccountId))
            compose.tapCardAction("Reset usage")
            compose.waitForCardText("This uses one reset credit for Model account.")
            text(resetAccountId, substring = true).assertDoesNotExist()
        }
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
}
