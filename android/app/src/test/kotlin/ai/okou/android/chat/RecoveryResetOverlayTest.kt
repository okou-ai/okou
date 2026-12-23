package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.historyEventWire
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonBody
import ai.okou.android.jsonResponse
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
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
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class RecoveryResetOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private class Harness(
        val remote: RecoveryApiFixture,
        val history: ConversationHistoryModel,
        val recovery: AssistantRecoveryModel,
        val composer: ChatComposerModel,
        val cards: ConversationActionCards,
        val target: ComposerTarget,
        val failure: HistoryMessage,
    )

    private fun withHarness(
        failureReason: String = "usage_limit",
        setup: (RecoveryApiFixture) -> Unit = {},
        wrapApi: (ChatListApiFixture) -> Unit = {},
        block: (Harness) -> Unit,
    ) {
        val cacheStore = ChatCacheStore(compose.activity, temporary.newFolder())
        val journalStore = ComposerJournalStore(compose.activity, temporary.newFolder())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val owners = ViewModelStore()
        var lease: ChatCacheStore.Lease? = null
        var history: ConversationHistoryModel? = null
        try {
            ChatListApiFixture().use { api ->
                val remote = RecoveryApiFixture(api)
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(reason = failureReason),
                )
                setup(remote)
                wrapApi(api)
                val activeLease = cacheStore.open(api.identity) { true }.also { lease = it }
                val activeHistory =
                    ConversationHistoryModel(api.service, activeLease, scope, { true }, {}, {})
                        .also { history = it }
                val controls =
                    RunControlsModel(
                            api.service,
                            RunControlOwners(),
                            api.identity,
                            activeHistory,
                            { true },
                            {},
                        )
                        .also { owners.put("controls", it) }
                val recovery =
                    AssistantRecoveryModel(api.service, activeHistory, controls, { true }, {})
                        .also { owners.put("recovery", it) }
                val composer =
                    ChatComposerModel(
                            api.service,
                            journalStore,
                            api.identity,
                            { true },
                            {},
                            {},
                            recovery,
                        )
                        .also { owners.put("composer", it) }
                val cards =
                    ConversationActionCards.forTesting {
                            ConversationActionCardStores(recovery = recovery, composer = composer)
                        }
                        .also { owners.put("cards", it) }
                val thread =
                    Json.decodeFromString<ChatArchive>(
                            """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"selectedModel":"gpt-recovery","serviceTier":"priority"}]}""",
                        )
                        .chatThreads
                        .single()
                val target = ComposerTarget(threadId = CHAT_PERSONAL)
                compose.runOnUiThread {
                    activeHistory.open(thread)
                    composer.open(target)
                }
                val failure =
                    HistoryMessage(
                        id = RecoveryApiFixture.FAILURE,
                        runId = HISTORY_RUN,
                        role = HistoryRole.System,
                        blocks = emptyList(),
                        status = "run.failed",
                        failureReason = failureReason,
                    )
                block(Harness(remote, activeHistory, recovery, composer, cards, target, failure))
            }
        } finally {
            try {
                compose.runOnUiThread {
                    try {
                        owners.clear()
                    } finally {
                        try {
                            history?.close()
                        } finally {
                            try {
                                lease?.close()
                            } finally {
                                scope.cancel()
                            }
                        }
                    }
                }
            } finally {
                runBlocking {
                    try {
                        journalStore.close()
                    } finally {
                        cacheStore.close()
                    }
                }
            }
        }
    }

    private val panelResetButton =
        hasText("Reset usage and continue") and hasClickAction() and !hasAnyAncestor(isDialog())
    private val dialogConfirmButton =
        hasText("Reset usage and continue") and hasClickAction() and hasAnyAncestor(isDialog())
    private val confirmationCopy = "This uses one reset credit for fixture@example.test."
    private val newerMessageCopy = "Usage reset. Sent messages will continue as usual."

    private fun mountRecovery(
        harness: Harness,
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
        compose.onNode(panelResetButton).performClick()
    }

    private fun confirmResetDialog() {
        compose.waitUntilAtLeastOneExists(dialogConfirmButton, 10_000)
        compose.onNode(dialogConfirmButton).performClick()
    }

    private fun focusAndClick(matcher: SemanticsMatcher) {
        compose.waitUntilAtLeastOneExists(matcher and isEnabled(), 10_000)
        compose.onNode(matcher).performSemanticsAction(SemanticsActions.RequestFocus) {
            assertTrue(it())
        }
        compose.onNode(matcher).assertIsFocused().performClick()
    }

    private fun awaitIdle(description: String? = null, condition: () -> Boolean) {
        if (description != null) {
            compose.waitUntil(description, 10_000) { compose.runOnIdle(condition) }
        } else {
            compose.waitUntil(10_000) { compose.runOnIdle(condition) }
        }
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
            compose.onNode(panelResetButton).assertDoesNotExist()
            compose.onNodeWithText(confirmationCopy).assertIsDisplayed()

            compose.onNode(dialogConfirmButton).performClick()

            awaitIdle("Recovery reset and continuation submitted") {
                harness.remote.resets.size == 1 &&
                    harness.remote.inputs.size == 1 &&
                    harness.cards.activeOverlay == null
            }
            compose.onNodeWithText(confirmationCopy).assertDoesNotExist()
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

            awaitIdle("Recovery reset overlay auto-closed") { harness.cards.activeOverlay == null }
            compose.onNodeWithText(confirmationCopy).assertDoesNotExist()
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
            compose
                .onNodeWithText(newerMessageCopy, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
            compose.onNode(hasText("Try again") and hasClickAction()).assertDoesNotExist()
            compose.onNode(panelResetButton).assertDoesNotExist()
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
                awaitIdle { enteredRetry.count == 0L }
                val checkingButton = hasText("Checking the original request…") and hasClickAction()
                compose.waitUntilAtLeastOneExists(checkingButton, 10_000)
                compose.onNode(checkingButton).assertIsNotEnabled().assertIsFocused()
                compose
                    .onNodeWithText("The original reset is still unconfirmed.")
                    .assertDoesNotExist()
                assertEquals(
                    1,
                    compose
                        .onAllNodesWithText("Checking the original request…")
                        .fetchSemanticsNodes()
                        .size,
                )
                releaseRetry.countDown()
                awaitIdle { harness.remote.inputs.size == 1 }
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
                awaitIdle { enteredBilling.count == 0L }
                compose.waitUntil(10_000) {
                    compose
                        .onAllNodesWithTag("assistant_recovery_skeleton")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose
                    .onNodeWithTag("assistant_recovery_skeleton")
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.ContentDescription,
                            listOf("Loading recovery options…"),
                        ),
                    )
                val openCredits = compose.onNodeWithText("Open Credit balance")
                openCredits.assertIsDisplayed().assertIsEnabled()
                val loadingTop = openCredits.getUnclippedBoundsInRoot().top

                releaseBilling.countDown()
                compose.waitUntilAtLeastOneExists(hasText("Okou credits"), 10_000)
                val loadedTop = openCredits.getUnclippedBoundsInRoot().top
                assertEquals(loadingTop, loadedTop)
                openCredits.performClick()
                assertEquals(1, openedCredits)
            }
        }

        compose.activityRule.scenario.recreate()
        withHarness(failureReason = "insufficient_credits", setup = { it.readStatus = 503 }) {
            harness ->
            mountRecovery(harness, includeOverlay = false) { openedCredits++ }
            compose.waitUntilAtLeastOneExists(hasText("Recovery options are unavailable."), 10_000)
            compose
                .onNodeWithText("Recovery options are unavailable.")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNodeWithText("Open Credit balance").assertIsDisplayed().assertIsEnabled()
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

                awaitIdle { enteredReset.count == 0L }
                val workingButton =
                    hasText("Preparing to continue…") and
                        hasClickAction() and
                        !hasAnyAncestor(isDialog())
                compose.waitUntilAtLeastOneExists(workingButton, 10_000)
                compose.onNode(workingButton).assertIsNotEnabled().assertIsFocused()
                assertEquals(
                    1,
                    compose.onAllNodesWithText("Preparing to continue…").fetchSemanticsNodes().size,
                )
                compose
                    .onNode(hasText("Try again") and hasClickAction())
                    .assertIsNotEnabled()
                    .assert(isNotFocusable())
                releaseReset.countDown()
                awaitIdle { harness.remote.inputs.size == 1 }
            }
        }
    }

    @Test
    fun openModelAccountsGuardsAgainstStaleFailureSelection() {
        withHarness(failureReason = "reconnect_required") { harness ->
            val opens = mutableListOf<Boolean>()
            mountRecovery(harness, onOpenModelAccounts = { opens += it })
            val button = hasText("Open Subscriptions") and hasClickAction()
            compose.waitUntilAtLeastOneExists(button, 10_000)

            compose.onNode(button).performClick()
            assertEquals(1, opens.size)

            val clickAction =
                checkNotNull(
                    compose
                        .onNode(button)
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
                compose.onNodeWithText(noCredits).assertIsDisplayed()

                gateValidate = true
                focusAndClick(hasText("Try again") and hasClickAction())
                awaitIdle { enteredValidate.count == 0L }
                val workingButton = hasText("Preparing to continue…") and hasClickAction()
                compose.waitUntilAtLeastOneExists(workingButton, 10_000)
                compose.onNode(workingButton).assertIsNotEnabled().assertIsFocused()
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
            releaseLatches(releaseRetry) {
                tapInReset("Check original reset")
                compose.waitUntil(5_000) { writes.size == 2 }
                compose.waitForCardText("Checking the original request…")
                compose.onApprovalText(resetIdentity).performScrollTo().assertIsDisplayed()
            }
            compose.waitForCardText("This reset link was already redeemed.")
            compose.waitForCardText("0")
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
                openReset()
                compose.waitForCardText(resetIdentity)
                val account = compose.onApprovalText(resetIdentity)
                val reset =
                    compose.onNode(
                        hasText("Reset usage") and hasClickAction() and inApprovalSheet,
                    )
                reset.assertIsEnabled()
                val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
                compose.assertStatusColor("Weekly limit", colors.onSurface)
                val weeklyLabelBounds =
                    compose
                        .onNodeWithText("Weekly limit", useUnmergedTree = true)
                        .getUnclippedBoundsInRoot()
                val weeklyValueBounds =
                    compose
                        .onNodeWithText("62% remaining", useUnmergedTree = true)
                        .getUnclippedBoundsInRoot()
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
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            val replacement = "newest@example.test"
            compose.runOnIdle {
                email.set(replacement)
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilAtLeastOneExists(hasText(replacement, substring = true), 10_000)
            compose
                .onNode(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .assertIsNotEnabled()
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
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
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
                    .onNode(
                        hasText("Resetting usage…") and hasClickAction() and inApprovalSheet,
                    )
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
            }
            compose.waitForCardText("Subscription usage window reset.")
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
}
