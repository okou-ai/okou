package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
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
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
                var controlsRef: RunControlsModel? = null
                var recoveryRef: AssistantRecoveryModel? = null
                var composerRef: ChatComposerModel? = null
                val provider =
                    ViewModelProvider(
                        owners,
                        viewModelFactory {
                            initializer {
                                RunControlsModel(
                                    api.service,
                                    RunControlOwners(),
                                    api.identity,
                                    activeHistory,
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                AssistantRecoveryModel(
                                    api.service,
                                    activeHistory,
                                    checkNotNull(controlsRef),
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                ChatComposerModel(
                                    api.service,
                                    journalStore,
                                    api.identity,
                                    { true },
                                    {},
                                    {},
                                    checkNotNull(recoveryRef),
                                )
                            }
                            initializer {
                                ConversationActionCards.forTesting {
                                    ConversationActionCardStores(
                                        recovery = checkNotNull(recoveryRef),
                                        composer = checkNotNull(composerRef),
                                    )
                                }
                            }
                        },
                    )
                controlsRef = provider[RunControlsModel::class.java]
                val recovery =
                    provider[AssistantRecoveryModel::class.java].also { recoveryRef = it }
                val composer = provider[ChatComposerModel::class.java].also { composerRef = it }
                val cards = provider[ConversationActionCards::class.java]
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
            compose.runOnUiThread {
                owners.clear()
                history?.close()
                lease?.close()
                scope.cancel()
            }
            runBlocking {
                journalStore.close()
                cacheStore.close()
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
        try {
            block(entered, release)
        } finally {
            release.countDown()
        }
    }

    private inline fun withKeyboardMode(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            block()
        } finally {
            instrumentation.resetInTouchMode()
        }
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
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            compose
                .onNodeWithText(newerMessageCopy, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
            compose.onNode(hasText("Continue") and hasClickAction()).assertDoesNotExist()
            compose.onNode(panelResetButton).assertDoesNotExist()
            assertEquals(1, harness.remote.resets.size)
            assertEquals(0, harness.remote.inputs.size)
        }
    }

    @Test
    fun recoveryCheckOriginalResetRetainsKeyboardFocusWhileChecking() {
        withKeyboardMode {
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
                    val checkingButton =
                        hasText("Checking the original request…") and hasClickAction()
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
                compose.onNodeWithText("Continue").assertDoesNotExist()
                compose.onNodeWithText("Retry").assertDoesNotExist()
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
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        if (request.requestUrl?.encodedPath == "/api/billing/status") {
                            enteredBilling.countDown()
                            check(releaseBilling.await(5, TimeUnit.SECONDS))
                        }
                        previous(request)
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
                val openCredits = compose.onNodeWithText("Open Credits")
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
            compose.onNodeWithText("Open Credits").assertIsDisplayed().assertIsEnabled()
        }
    }

    @Test
    fun initialRecoveryResetRetainsKeyboardFocusWhileResetting() {
        withKeyboardMode {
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
                        compose
                            .onAllNodesWithText("Preparing to continue…")
                            .fetchSemanticsNodes()
                            .size,
                    )
                    compose
                        .onNode(hasText("Continue") and hasClickAction())
                        .assertIsNotEnabled()
                        .assert(isNotFocusable())
                    releaseReset.countDown()
                    awaitIdle { harness.remote.inputs.size == 1 }
                }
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
    fun continueAfterNoCreditHidesStaleNoCreditErrorWhilePreparing() {
        withKeyboardMode {
            withLatchGate { enteredValidate, releaseValidate ->
                var gateValidate = false
                withHarness(
                    setup = { remote ->
                        remote.reset = { jsonResponse("""{"outcome":"noCredit"}""") }
                    },
                    wrapApi = { api ->
                        val previous = api.commandResponse
                        api.commandResponse = { request ->
                            if (
                                gateValidate &&
                                    request.requestUrl?.encodedPath ==
                                        "/api/me/3rd-party-subscriptions"
                            ) {
                                enteredValidate.countDown()
                                check(releaseValidate.await(5, TimeUnit.SECONDS))
                            }
                            previous(request)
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
                    focusAndClick(hasText("Continue") and hasClickAction())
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
    }
}
