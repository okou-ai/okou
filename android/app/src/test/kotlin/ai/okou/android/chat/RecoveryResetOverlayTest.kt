package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.hasAny
import ai.okou.android.historyEventWire
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonBody
import ai.okou.android.jsonResponse
import ai.okou.android.node
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitIdle
import ai.okou.android.withKeyboardInput
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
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

    private fun withHarness(
        failureReason: String = "usage_limit",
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
            block = block,
        )

    private val panelResetButton =
        hasText("Reset usage and continue") and hasClickAction() and !hasAnyAncestor(isDialog())
    private val dialogConfirmButton =
        hasText("Reset usage and continue") and hasClickAction() and hasAnyAncestor(isDialog())
    private val confirmationCopy = "This uses one reset credit for fixture@example.test."
    private val newerMessageCopy = "Usage reset. Sent messages will continue as usual."

    private fun mountRecovery(
        harness: RecoveryUiHarness,
        showPanel: State<Boolean> = mutableStateOf(true),
        includeOverlay: Boolean = true,
        onOpenModelAccounts: ((Boolean) -> Unit)? = null,
        onOpenCredits: (() -> Unit)? = null,
    ) {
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
    }

    private fun openResetDialog() {
        compose.waitUntilAtLeastOneExists(panelResetButton, 10_000)
        node(panelResetButton).performClick()
    }

    private fun confirmResetDialog() {
        compose.waitUntilAtLeastOneExists(dialogConfirmButton, 10_000)
        node(dialogConfirmButton).performClick()
    }

    private fun focusAndClick(matcher: SemanticsMatcher) {
        compose.waitUntilAtLeastOneExists(matcher and isEnabled(), 10_000)
        node(matcher).focusAndClick()
    }

    private inline fun withLatchGate(
        block: (entered: CountDownLatch, release: CountDownLatch) -> Unit,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        releaseLatches(release) { block(entered, release) }
    }

    @Test
    fun recoveryResetDialogSurvivesPanelUnmountAndConfirmsThroughComposer() {
        withHarness { harness ->
            val showPanel = mutableStateOf(true)
            mountRecovery(harness, showPanel = showPanel)
            openResetDialog()
            compose.waitUntilAtLeastOneExists(hasText(confirmationCopy), 10_000)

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
            assertEquals(1, harness.remote.resets.size)
            assertEquals(1, harness.remote.inputs.size)
            assertNull(harness.cards.activeOverlay)
        }
    }

    @Test
    fun recoveryResetDialogAutoClosesWhenRecoveryBecomesIneligible() {
        withHarness { harness ->
            mountRecovery(harness)
            openResetDialog()
            compose.waitUntilAtLeastOneExists(hasText(confirmationCopy), 10_000)

            harness.remote.credits = 0
            compose.runOnUiThread { harness.recovery.refresh() }

            waitIdle("Recovery reset overlay auto-closed") { harness.cards.activeOverlay == null }
            text(confirmationCopy).assertDoesNotExist()
            assertNull(harness.cards.activeOverlay)
        }
    }

    @Test
    fun confirmedResetWithQueuedMessageShowsNewerMessageNoteAndHidesActions() {
        withHarness(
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
            mountRecovery(harness)
            openResetDialog()
            confirmResetDialog()

            compose.waitUntilAtLeastOneExists(hasText(newerMessageCopy), 10_000)
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            text(newerMessageCopy, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
            node(hasText("Continue") and hasClickAction()).assertDoesNotExist()
            node(panelResetButton).assertDoesNotExist()
            assertEquals(1, harness.remote.resets.size)
            assertEquals(0, harness.remote.inputs.size)
        }
    }

    @Test
    fun recoveryCheckOriginalResetRetainsKeyboardFocusWhileChecking() = compose.withKeyboardInput {
        withLatchGate { enteredRetry, releaseRetry ->
            withHarness(
                setup = { remote ->
                    var count = 0
                    remote.reset = {
                        if (++count == 1) {
                            jsonResponse("""{"error":{"code":"UNKNOWN","message":"Lost"}}""")
                                .setResponseCode(503)
                        } else {
                            enteredRetry.countDown()
                            check(releaseRetry.await(5, TimeUnit.SECONDS))
                            jsonResponse("""{"outcome":"alreadyRedeemed"}""")
                        }
                    }
                },
            ) { harness ->
                mountRecovery(harness)
                openResetDialog()
                confirmResetDialog()

                val checkResetButton = hasText("Check original reset") and hasClickAction()
                focusAndClick(checkResetButton)
                waitIdle { enteredRetry.count == 0L }
                val checkingButton = hasText("Checking the original request…") and hasClickAction()
                compose.waitUntilAtLeastOneExists(checkingButton, 10_000)
                node(checkingButton).assertIsNotEnabled().assertIsFocused()
                text("The original reset is still unconfirmed.").assertDoesNotExist()
                assertEquals(
                    1,
                    compose
                        .onAllNodesWithText("Checking the original request…")
                        .fetchSemanticsNodes()
                        .size,
                )
                releaseRetry.countDown()
                waitIdle { harness.remote.inputs.size == 1 }
            }
        }
    }

    @Test
    fun confirmedResetShowsNewerMessageNoticeAfterForegroundHistoryRefreshes() {
        withLatchGate { enteredReset, releaseReset ->
            withHarness(
                setup = { remote ->
                    remote.reset = {
                        enteredReset.countDown()
                        check(releaseReset.await(5, TimeUnit.SECONDS))
                        jsonResponse("""{"outcome":"reset"}""")
                    }
                },
            ) { harness ->
                mountRecovery(harness)
                openResetDialog()
                confirmResetDialog()

                waitIdle { enteredReset.count == 0L }
                harness.remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(),
                    RecoveryApiFixture.input(3),
                )
                compose.runOnUiThread { harness.history.refresh() }
                waitIdle { harness.recovery.uiState.value.selection == null }
                releaseReset.countDown()

                compose.waitUntilAtLeastOneExists(hasText(newerMessageCopy), 10_000)
                text("Reset usage and continue").assertDoesNotExist()
                text("Continue").assertDoesNotExist()
                text("Retry").assertDoesNotExist()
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
            withHarness(
                failureReason = "insufficient_credits",
                wrapApi = { api ->
                    api.interceptCommand { request ->
                        if (request.requestUrl?.encodedPath == "/api/billing/status") {
                            enteredBilling.countDown()
                            check(releaseBilling.await(5, TimeUnit.SECONDS))
                        }
                        null
                    }
                },
            ) { harness ->
                mountRecovery(harness, includeOverlay = false) { openedCredits++ }
                waitIdle { enteredBilling.count == 0L }
                compose.waitUntil(10_000) { hasAny(hasTestTag("assistant_recovery_skeleton")) }
                tag("assistant_recovery_skeleton")
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.ContentDescription,
                            listOf("Loading recovery options…"),
                        ),
                    )
                val openCredits = text("Open Credit balance")
                openCredits.assertIsDisplayed().assertIsEnabled()
                val loadingTop = openCredits.getUnclippedBoundsInRoot().top

                releaseBilling.countDown()
                compose.waitUntilAtLeastOneExists(hasText("Okou credits"), 10_000)
                val loadedTop = openCredits.getUnclippedBoundsInRoot().top
                assertEquals(loadingTop.value, loadedTop.value, 1f)
                openCredits.performClick()
                assertEquals(1, openedCredits)
            }
        }

        compose.activityRule.scenario.recreate()
        withHarness(failureReason = "insufficient_credits", setup = { it.readStatus = 503 }) {
            harness ->
            mountRecovery(harness, includeOverlay = false) { openedCredits++ }
            compose.waitUntilAtLeastOneExists(hasText("Recovery options are unavailable."), 10_000)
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
            withHarness(
                setup = { remote ->
                    remote.reset = {
                        enteredReset.countDown()
                        check(releaseReset.await(5, TimeUnit.SECONDS))
                        jsonResponse("""{"outcome":"reset"}""")
                    }
                },
            ) { harness ->
                mountRecovery(harness)
                focusAndClick(panelResetButton)
                confirmResetDialog()

                waitIdle { enteredReset.count == 0L }
                val workingButton =
                    hasText("Preparing to continue…") and
                        hasClickAction() and
                        !hasAnyAncestor(isDialog())
                compose.waitUntilAtLeastOneExists(workingButton, 10_000)
                node(workingButton).assertIsNotEnabled().assertIsFocused()
                assertEquals(
                    1,
                    compose.onAllNodesWithText("Preparing to continue…").fetchSemanticsNodes().size,
                )
                node(hasText("Continue") and hasClickAction())
                    .assertIsNotEnabled()
                    .assert(isNotFocusable())
                releaseReset.countDown()
                waitIdle { harness.remote.inputs.size == 1 }
            }
        }
    }

    @Test
    fun openModelAccountsGuardsAgainstStaleFailureSelection() {
        withHarness(failureReason = "reconnect_required") { harness ->
            val opens = mutableListOf<Boolean>()
            mountRecovery(harness, onOpenModelAccounts = { opens += it })
            val button = hasText("Open Model accounts") and hasClickAction()
            compose.waitUntilAtLeastOneExists(button, 10_000)

            node(button).performClick()
            assertEquals(1, opens.size)

            val clickAction =
                checkNotNull(
                    node(button).fetchSemanticsNode().config[SemanticsActions.OnClick].action,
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
            withHarness(
                setup = { remote ->
                    remote.reset = { jsonResponse("""{"outcome":"noCredit"}""") }
                },
                wrapApi = { api ->
                    api.interceptCommand { request ->
                        if (
                            gateValidate &&
                                request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions"
                        ) {
                            enteredValidate.countDown()
                            check(releaseValidate.await(5, TimeUnit.SECONDS))
                        }
                        null
                    }
                },
            ) { harness ->
                mountRecovery(harness)
                openResetDialog()
                confirmResetDialog()

                val noCredits = "The previous reset found no available credit."
                compose.waitUntilAtLeastOneExists(hasText(noCredits), 10_000)
                text(noCredits).assertIsDisplayed()

                gateValidate = true
                focusAndClick(hasText("Continue") and hasClickAction())
                waitIdle { enteredValidate.count == 0L }
                val workingButton = hasText("Preparing to continue…") and hasClickAction()
                compose.waitUntilAtLeastOneExists(workingButton, 10_000)
                node(workingButton).assertIsNotEnabled().assertIsFocused()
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
        withResetFixture { fixture ->
            val writes = CopyOnWriteArrayList<Pair<String, String>>()
            val credits = AtomicInteger(1)
            val releaseRetry = CountDownLatch(1)
            fixture.stubResetApi(
                onRead = { subscriptionResponse(credits.get()) },
                onReset = { request ->
                    assertEquals("POST", request.method)
                    val key = request.jsonBody().getValue("idempotencyKey").jsonPrimitive.content
                    writes += checkNotNull(request.path) to key
                    credits.set(0)
                    if (writes.size == 1) httpStatusResponse(503)
                    else {
                        check(releaseRetry.await(5, TimeUnit.SECONDS))
                        jsonResponse("""{"outcome":"alreadyRedeemed"}""")
                    }
                },
            )
            val visible = mutableStateOf(true)
            renderResetCard(
                fixture,
                "[Reset usage]($resetLink)",
                fontScale = 2f,
                showCard = { visible.value },
            )
            compose.waitForCardText(resetIdentity)
            text("Weekly quota").performScrollTo().assertIsDisplayed()
            val reset = hasText("Reset usage") and hasClickAction()
            node(reset).performScrollTo().assertIsDisplayed()
            val bounds = node(reset).getUnclippedBoundsInRoot()
            assertTrue(bounds.right <= 320.dp && bounds.bottom - bounds.top >= 48.dp)
            compose.tapCardAction("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            compose.runOnIdle { visible.value = false }
            text(resetIdentity).assertDoesNotExist()
            text("This uses one reset credit for $resetIdentity.").assertIsDisplayed()
            compose.runOnIdle { visible.value = true }
            compose.tapCardAction("Cancel", fromDialog = true)
            assertTrue(writes.isEmpty())
            compose.waitUntilAtLeastOneExists(reset and isEnabled(), 10_000)
            node(reset).performScrollTo()
            compose.tapCardAction("Reset usage")
            compose.tapCardAction("Reset usage", fromDialog = true)
            compose.waitForCardText("The original reset is still unconfirmed.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            assertStatusColor(
                "The original reset is still unconfirmed.",
                colors.onSurfaceVariant,
            )
            text(resetIdentity).performScrollTo().assertIsDisplayed()
            releaseLatches(releaseRetry) {
                compose.tapCardAction("Check original reset")
                compose.waitUntil(5_000) { writes.size == 2 }
                compose.waitForCardText("Checking the original request…")
                text(resetIdentity).performScrollTo().assertIsDisplayed()
            }
            compose.waitForCardText("This reset request has already been redeemed.")
            compose.waitForCardText("0")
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
        withResetFixture { fixture ->
            val reads = AtomicInteger()
            val releaseRefresh = CountDownLatch(1)
            val replacement = "updated@example.test"
            fixture.stubResetApi(
                onRead = {
                    when (reads.incrementAndGet()) {
                        1 -> subscriptionResponse(1)
                        2 -> {
                            check(releaseRefresh.await(10, TimeUnit.SECONDS))
                            httpStatusResponse(400)
                        }
                        else -> subscriptionResponse(1, replacement)
                    }
                },
            )
            releaseLatches(releaseRefresh) {
                renderResetCard(fixture, "[Reset usage]($resetLink)")
                compose.waitForCardText(resetIdentity)
                val account = text(resetIdentity)
                val reset = node(hasText("Reset usage") and hasClickAction())
                reset.assertIsEnabled()
                val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
                assertStatusColor("Weekly quota", colors.onSurface)
                val weeklyLabelBounds =
                    text("Weekly quota", useUnmergedTree = true).getUnclippedBoundsInRoot()
                val weeklyValueBounds =
                    text("62%", useUnmergedTree = true).getUnclippedBoundsInRoot()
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
    }

    @Test
    fun resetAsksForConfirmationAgainWhenTheLiveAccountLabelChanges() {
        withResetFixture { fixture ->
            val email = AtomicReference(resetIdentity)
            val writes = AtomicInteger()
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.stubResetApi(
                onRead = { subscriptionResponse(if (writes.get() == 0) 1 else 0, email.get()) },
                onReset = {
                    writes.incrementAndGet()
                    jsonResponse("""{"outcome":"reset"}""")
                },
            )
            renderResetCard(fixture, "[Reset usage]($resetLink)", invalidations = changes)
            compose.tapCardAction("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            val replacement = "newest@example.test"
            compose.emitUnitChange(changes) { email.set(replacement) }
            compose.waitForCardText(replacement)
            node(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .assertIsNotEnabled()
            assertEquals(0, writes.get())

            compose.tapCardAction("Cancel", fromDialog = true)
            compose.tapCardAction("Reset usage")
            compose.waitForCardText("This uses one reset credit for $replacement.")
            node(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            compose.waitForCardText("Codex usage reset")
            compose.waitForCardText("0")
            text(replacement).assertIsDisplayed()
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun visibleResetRefreshesCreditsWhenAnotherClientUsesTheAccount() {
        withResetFixture { fixture ->
            val credits = AtomicInteger(1)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.stubResetApi(onRead = { subscriptionResponse(credits.get()) })
            renderResetCard(fixture, "[Reset usage]($resetLink)", invalidations = changes)
            val reset = hasText("Reset usage") and hasClickAction()
            compose.waitUntilAtLeastOneExists(reset, 5_000)
            compose.emitUnitChange(changes) { credits.set(0) }
            compose.waitForCardText("There are no reset credits available.")
            node(reset).assertDoesNotExist()
        }
    }

    @Test
    fun completedResetRefreshesQuotaAndCreditsWithoutLosingTheOutcome() {
        withResetFixture { fixture ->
            val writes = AtomicInteger()
            val credits = AtomicInteger(1)
            val remaining = AtomicInteger(62)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.stubResetApi(
                onRead = {
                    subscriptionResponse(credits.get(), weeklyRemaining = remaining.get())
                },
                onReset = {
                    writes.incrementAndGet()
                    credits.set(0)
                    remaining.set(100)
                    jsonResponse("""{"outcome":"reset"}""")
                },
            )
            renderResetCard(fixture, "[Reset usage]($resetLink)", invalidations = changes)
            compose.tapCardAction("Reset usage")
            compose.tapCardAction("Reset usage", fromDialog = true)
            compose.waitForCardText("Codex usage reset")
            compose.waitForCardText("100%")
            compose.waitForCardText("0")
            compose.emitUnitChange(changes) {
                credits.set(2)
                remaining.set(97)
            }
            compose.waitForCardText("97%")
            compose.waitForCardText("2")
            text("Codex usage reset").assertIsDisplayed()
            node(hasText("Reset usage") and hasClickAction()).assertDoesNotExist()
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
            compose.waitForCardText("Usage resets are unavailable for this account.")
            text("Action unavailable").assertDoesNotExist()
            node(hasText("Reset usage") and hasClickAction()).assertDoesNotExist()
        }
    }

    @Test
    fun refreshPreservesWarningNoticesAndApplyingKeepsDisabledButton() {
        withResetFixture { fixture ->
            val credits = AtomicInteger(0)
            val reads = AtomicInteger()
            val refreshEntered = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val applyEntered = CountDownLatch(1)
            val releaseApply = CountDownLatch(1)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.stubResetApi(
                onRead = {
                    if (reads.incrementAndGet() == 2) {
                        refreshEntered.countDown()
                        check(releaseRefresh.await(5, TimeUnit.SECONDS))
                    }
                    subscriptionResponse(credits.get())
                },
                onReset = {
                    applyEntered.countDown()
                    check(releaseApply.await(5, TimeUnit.SECONDS))
                    credits.set(0)
                    jsonResponse("""{"outcome":"reset"}""")
                },
            )
            releaseLatches(releaseRefresh, releaseApply) {
                renderResetCard(fixture, "[Reset usage]($resetLink)", invalidations = changes)
                val noCredits = "There are no reset credits available."
                compose.waitForCardText(noCredits)
                val resetButton =
                    hasText("Reset usage") and hasClickAction() and !hasAnyAncestor(isDialog())
                node(resetButton).assertDoesNotExist()

                compose.emitUnitChange(changes) { credits.set(1) }
                assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
                compose.waitForIdle()
                text(noCredits).assertIsDisplayed()

                releaseRefresh.countDown()
                compose.waitUntilAtLeastOneExists(resetButton and isEnabled(), 10_000)

                compose.tapCardAction("Reset usage")
                compose.tapCardAction("Reset usage", fromDialog = true)
                assertTrue(applyEntered.await(5, TimeUnit.SECONDS))
                compose.waitForCardText("Resetting Codex usage…")
                node(hasText("Resetting Codex usage…") and hasClickAction())
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
            }
            compose.waitForCardText("Codex usage reset")
            compose.waitForCardText("0")
        }
    }

    @Test
    fun retryResetRetainsKeyboardFocusWhileApplying() = compose.withKeyboardInput {
        withResetFixture { fixture ->
            val writes = AtomicInteger()
            val retryEntered = CountDownLatch(1)
            val releaseRetry = CountDownLatch(1)
            fixture.stubResetApi(
                onRead = { subscriptionResponse(1) },
                onReset = {
                    if (writes.incrementAndGet() == 1) httpStatusResponse(503)
                    else {
                        retryEntered.countDown()
                        check(releaseRetry.await(5, TimeUnit.SECONDS))
                        jsonResponse("""{"outcome":"alreadyRedeemed"}""")
                    }
                },
            )
            releaseLatches(releaseRetry) {
                renderResetCard(fixture, "[Reset usage]($resetLink)")
                compose.tapCardAction("Reset usage")
                compose.tapCardAction("Reset usage", fromDialog = true)
                compose.waitForCardText("The original reset is still unconfirmed.")
                focusAndClick(hasText("Check original reset") and hasClickAction())
                assertTrue(retryEntered.await(5, TimeUnit.SECONDS))
                compose.waitForCardText("Checking the original request…")
                node(hasText("Checking the original request…") and hasClickAction())
                    .assertIsNotEnabled()
                    .assertIsFocused()
            }
            compose.waitForCardText("This reset request has already been redeemed.")
        }
    }

    @Test
    fun resetCardOmitsAccountFactAndUuidWhenAccountIdentityIsHidden() {
        withResetFixture { fixture ->
            fixture.stubResetApi(onRead = { subscriptionResponse(1, email = null) })
            renderResetCard(fixture, "[Reset usage]($resetLink)")
            compose.waitForCardText("Weekly quota")
            text("Model account").assertDoesNotExist()
            text(resetAccountId).assertDoesNotExist()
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
        markdown: String,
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

    private fun assertStatusColor(label: String, expected: Color) =
        text(label, useUnmergedTree = true).assertTextColor(expected)
}
