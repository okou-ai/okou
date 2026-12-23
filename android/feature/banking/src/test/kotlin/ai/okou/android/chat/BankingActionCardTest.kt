package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.resolvePalette
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
class BankingAccountRefreshTest : BankingActionCardFixture() {

    @Test
    fun liveAccountReorderingKeepsKeyboardFocusWithTheAccountIdentity() = withTouchModeDisabled {
        withBankingSession { api, store ->
            api.addSecondAccount("Second checking")
            render(api, store)
            openSelectAccounts()
            compose.waitForIdle()
            requestFocus("Second checking")
            pushStatus(api) {
                val connection = checkNotNull(it.connection)
                it.copy(connection = connection.copy(accounts = connection.accounts.reversed()))
            }
            compose.waitUntil(5_000) {
                text("Second checking").fetchSemanticsNode().boundsInRoot.top <
                    text("Business checking").fetchSemanticsNode().boundsInRoot.top
            }
            text("Second checking").assertIsFocused()
        }
    }

    @Test
    fun openAccountReviewReturnsToSelectionWhenTheGrantExpiresElsewhere() =
        withBankingSession(granted = true) { api, store ->
            render(api, store)
            openManage()
            text("Revoke").assertIsDisplayed().performClick()
            text("Revoke banking access?").assertIsDisplayed()
            expireGrant(api)
            waitForText("Access expired")
            text("Revoke banking access?").assertDoesNotExist()
            pushStatus(api) { it.copy(session = bankingStatusFixture(pending = true).session) }
            waitForText("Waiting for bank connection…")
            pushStatus(api) { it.copy(session = null) }
            waitForText("Access expired")
            text("Allow access").assertIsNotEnabled()
            text("Business checking").assertIsOff().performClick()
            clickText("Allow access")
            waitForText("Accounts with access: 1")
            text("Revoke banking access?").assertDoesNotExist()
        }

    private class GrantClock : Clock {
        private var instant = Clock.System.now()
        private val lifetime = 30.seconds

        override fun now() = instant

        fun reachDeadline() {
            instant += lifetime
        }

        fun configure(api: BankingTestServer) {
            api.addSecondAccount("Savings")
            api.status =
                api.status.copy(
                    grant =
                        checkNotNull(api.status.grant)
                            .copy(
                                expiresAt = (instant + lifetime).toString(),
                            ),
                )
        }
    }

    @Test
    fun changeAtDeadlineDoesNotCarryExpiredAccountsIntoANewGrant() {
        val clock = GrantClock()
        withBankingSession(granted = true) { api, store ->
            clock.configure(api)
            render(api, store, clock = clock)
            openManage()
            text("Change").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) {
                clock.reachDeadline()
                assertTrue(it())
            }
            waitForText("Access expired")
            text("Business checking").assertIsOff()
            text("Allow access").assertIsNotEnabled()
            text("Savings").assertIsOff().performClick()
            clickText("Allow access")
            waitForText("Change")
            assertEquals(listOf(BANK_REPAIR_ACCOUNT), api.savedGrant().accountIds)
            assertTrue(api.continuation.inputs.isEmpty())
        }
    }

    @Test
    fun revokeConfirmationSurvivesSheetRecreation() =
        withBankingSession(granted = true) { api, store ->
            val showOverlay = mutableStateOf(true)
            render(api, store, showOverlay = { showOverlay.value })
            openManage()
            text("Revoke").assertIsDisplayed().performClick()
            text("Revoke banking access?").assertIsDisplayed()

            // Recreate the sheet host against the same ViewModelStore.
            compose.runOnIdle { showOverlay.value = false }
            compose.waitForIdle()
            text("Revoke banking access?").assertDoesNotExist()
            compose.runOnIdle { showOverlay.value = true }
            compose.waitForIdle()
            text("Revoke banking access?").assertIsDisplayed()

            clickLast("Revoke")
            waitForText("Allow access")
            assertTrue(api.requests.any { it.path == "/api/banking/workspace/grant/revoke" })
        }

    @Test
    fun connectBankIsolatesPendingFocusAndSwapToTriggeringCard() = compose.withKeyboardInput {
        withHeldWriteSession(connected = false) { api, store, gate ->
            val key1 = BankingCardKey.forCard(bankingRequest, "message-1", bankingUrl)
            val key2 = BankingCardKey.forCard(bankingRequest, "message-2", bankingUrl)
            renderModel(api, store) { model ->
                Column {
                    BankingActionCard(
                        key1,
                        bankingRequest,
                        model,
                        Modifier.testTag("banking-card-1"),
                    )
                    BankingActionCard(
                        key2,
                        bankingRequest,
                        model,
                        Modifier.testTag("banking-card-2"),
                    )
                }
            }
            val inCard1 = hasAnyAncestor(hasTestTag("banking-card-1"))
            val inCard2 = hasAnyAncestor(hasTestTag("banking-card-2"))
            val card1Connect = hasText("Connect bank") and hasClickAction() and inCard1
            val card2Connect = hasText("Connect bank") and hasClickAction() and inCard2
            val card1Connecting =
                hasText("Starting bank connection…") and hasClickAction() and inCard1
            compose.waitUntilAtLeastOneExists(card2Connect, 5_000)
            assertIsolatesPendingFocus(
                gate = gate,
                trigger = card1Connect,
                other = card2Connect,
                pendingWait = card1Connecting,
                pendingFocused = card1Connecting,
                singleStatusScope = inCard1,
            )
        }
    }
}

private class BankingHostViewModel(
    changes: Flow<ChatChanges>,
    create: (kotlinx.coroutines.CoroutineScope) -> BankingActionModel,
) : ViewModel() {
    val model: BankingActionModel = create(viewModelScope)

    init {
        viewModelScope.launch { changes.collect(model::onChatChanges) }
    }

    override fun onCleared() {
        model.closeEditor()
    }
}

abstract class BankingActionCardFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    internal val defaultKey = BankingCardKey.forCard(bankingRequest, "message", bankingUrl)
    internal val inSheet: SemanticsMatcher = hasAnyAncestor(isDialog())
    internal val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    internal fun withBankingSession(
        connected: Boolean = true,
        granted: Boolean = false,
        repair: Boolean = false,
        block: (BankingTestServer, ViewModelStore) -> Unit,
    ) {
        BankingTestServer().use { api ->
            api.status = bankingStatusFixture(connected, granted, repair)
            val store = ViewModelStore()
            try {
                block(api, store)
            } finally {
                compose.runOnUiThread { store.clear() }
            }
        }
    }

    internal fun withHeldSession(
        connected: Boolean = true,
        granted: Boolean = false,
        repair: Boolean = false,
        timeoutSeconds: Long = 5,
        block: (BankingTestServer, ViewModelStore, BankingTestGate) -> Unit,
    ) {
        val gate = BankingTestGate(timeoutSeconds = timeoutSeconds)
        withBankingSession(connected, granted, repair) { api, store ->
            try {
                block(api, store, gate)
            } finally {
                gate.open()
            }
        }
    }

    internal fun withHeldWriteSession(
        connected: Boolean = true,
        granted: Boolean = false,
        repair: Boolean = false,
        timeoutSeconds: Long = 5,
        block: (BankingTestServer, ViewModelStore, BankingTestGate) -> Unit,
    ) =
        withHeldSession(connected, granted, repair, timeoutSeconds) { api, store, gate ->
            api.beforeWrite = gate::hold
            block(api, store, gate)
        }

    internal fun renderModel(
        api: BankingTestServer,
        store: ViewModelStore,
        clock: Clock = Clock.System,
        content: @Composable (BankingActionModel) -> Unit,
    ) {
        val owner =
            object : ViewModelStoreOwner {
                override val viewModelStore = store
            }
        compose.setContent {
            val host =
                viewModel(viewModelStoreOwner = owner) {
                    BankingHostViewModel(changes.map { ChatChanges(bankingAccess = true) }) { scope
                        ->
                        BankingActionModel(
                            api.service,
                            api.continuation,
                            {},
                            { throw it },
                            scope,
                            clock = clock,
                        )
                    }
                }
            OkouTheme(dark = false) { content(host.model) }
        }
    }

    internal fun render(
        api: BankingTestServer,
        store: ViewModelStore,
        clock: Clock = Clock.System,
        showCard: () -> Boolean = { true },
        showOverlay: () -> Boolean = { true },
        unavailable: () -> Unit = {},
    ) {
        renderModel(api, store, clock) { model ->
            CompositionLocalProvider(
                LocalLifecycleOwner provides compose.activity,
                LocalConversationBrowserUnavailable provides unavailable,
            ) {
                if (showOverlay()) {
                    val workspaceState by model.state.collectAsStateWithLifecycle()
                    val activeEditor = workspaceState.editor
                    if (activeEditor != null && !workspaceState.disabled) {
                        val card = model.activeCard(activeEditor.key, activeEditor.request)
                        val editor = card.workspace.editor
                        if (!card.workspace.disabled && editor != null) {
                            BankingAccessSheet(
                                model,
                                activeEditor.key,
                                activeEditor.request,
                                card.workspace,
                                editor,
                                card.followup,
                            ) {
                                model.dismissEditor(activeEditor.key)
                            }
                        }
                    }
                }
                if (showCard()) BankingActionCard(defaultKey, bankingRequest, model)
            }
        }
    }

    internal fun text(label: String) = compose.onNodeWithText(label)

    internal fun clickText(label: String) = text(label).performClick()

    internal fun sheetText(label: String) = compose.onNode(hasText(label) and inSheet)

    internal fun sheetButton(label: String) = hasText(label) and hasClickAction() and inSheet

    internal fun waitForSheetText(label: String) =
        compose.waitUntilAtLeastOneExists(hasText(label) and inSheet, 5_000)

    internal fun lastText(label: String) = compose.onAllNodesWithText(label).onLast()

    internal fun clickLast(label: String) = lastText(label).performClick()

    internal fun nextStartedActivity(): Intent? = shadowOf(compose.activity).nextStartedActivity

    internal fun openManage() {
        waitForText("Manage")
        clickText("Manage")
    }

    internal fun openSelectAccounts() {
        waitForText("Select accounts")
        clickText("Select accounts")
    }

    internal fun confirmRevoke() {
        clickText("Revoke")
        clickLast("Revoke")
    }

    internal fun reopenActivity(beforeResume: () -> Unit) {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        beforeResume()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    internal fun waitForText(text: String) = compose.waitUntilAtLeastOneExists(hasText(text), 5_000)

    internal fun waitForTextCount(text: String, count: Int) =
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().size == count
        }

    internal fun emitChange() = compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }

    internal fun pushStatus(
        api: BankingTestServer,
        update: (BankingWorkspaceSnapshot) -> BankingWorkspaceSnapshot,
    ) {
        api.status = update(api.status)
        emitChange()
    }

    internal fun expireGrant(api: BankingTestServer) =
        pushStatus(api) {
            it.copy(grant = it.grant!!.copy(status = BankingGrantStatus.EXPIRED))
        }

    internal fun assertMissing(vararg labels: String) = labels.forEach {
        text(it).assertDoesNotExist()
    }

    internal fun requestFocus(matcher: SemanticsMatcher) {
        compose.onNode(matcher).performSemanticsAction(SemanticsActions.RequestFocus) {
            assertTrue(it())
        }
        compose.onNode(matcher).assertIsFocused()
    }

    internal fun requestFocus(text: String) = requestFocus(hasText(text))

    internal fun assertIsolatesPendingFocus(
        gate: BankingTestGate,
        trigger: SemanticsMatcher,
        other: SemanticsMatcher,
        pendingWait: SemanticsMatcher,
        pendingFocused: SemanticsMatcher,
        singleStatusScope: SemanticsMatcher? = null,
    ) {
        compose.waitUntilAtLeastOneExists(trigger, 5_000)
        requestFocus(trigger)
        compose.onNode(trigger).performClick()
        gate.awaitEnteredBlocking()
        compose.waitUntilAtLeastOneExists(pendingWait, 5_000)
        compose.onNode(pendingFocused).assertIsNotEnabled().assertIsFocused()
        if (singleStatusScope != null) {
            assertEquals(
                1,
                compose
                    .onAllNodes(hasText("Starting bank connection…") and singleStatusScope)
                    .fetchSemanticsNodes()
                    .size,
            )
        }
        compose.onNode(other).assertIsNotEnabled().assert(isNotFocusable())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
class BankingActionCardTest : BankingActionCardFixture() {
    @Test
    fun connectLaunchesOnceAndUnsafeProviderUrlsUseTheConversationFeedback() =
        withBankingSession(connected = false) { api, store ->
            val unavailable = AtomicInteger()
            render(api, store) { unavailable.incrementAndGet() }
            waitForText("Connect bank")
            clickText("Connect bank")
            waitForText("Waiting for bank connection…")
            text("Connect bank").assertIsEnabled()
            assertMissing("Select accounts")
            assertEquals("https://connect.finicity.com/fixture", nextStartedActivity()?.dataString)
            val connectBody =
                api.requests
                    .single { it.path == "/api/banking/workspace/connect-sessions" }
                    .body
                    .clone()
                    .readUtf8()
            assertTrue(connectBody.contains("\"connect\""))
            assertFalse(connectBody.contains("institutionLoginId"))
            assertNull(nextStartedActivity())
            reopenActivity { api.readStatus = 400 }
            waitForText("Couldn’t load banking access.")
            text("Connect bank").assertIsEnabled()
            assertNull(nextStartedActivity())
            api.readStatus = 200
            api.connectUrl = "https://credential@connect.finicity.com/fixture"
            clickText("Connect bank")
            waitForText("Couldn’t start bank connection. Try again.")
            assertEquals(1, unavailable.get())
            assertNull(nextStartedActivity())
        }

    @Test
    fun pendingBankReadLeavesTheNativeCardVisible() =
        withHeldSession(timeoutSeconds = 10) { api, store, gate ->
            api.beforeRead = gate::hold
            render(api, store)
            compose.waitUntil(5_000) { gate.isEntered() }
            compose.onNodeWithTag("banking-action-card").assertIsDisplayed()
            text("Personal banking access").assertIsDisplayed()
            text(BANK_REASON).assertIsDisplayed()
            gate.open()
            waitForText("Select accounts")
            text("Select accounts").assertIsEnabled()
        }

    @Test
    fun accountSelectionDurationAndExplicitContinueUseTheRealTransport() =
        withHeldWriteSession(timeoutSeconds = 10) { api, store, gate ->
            val visible = mutableStateOf(true)
            render(api, store, showCard = { visible.value })
            openSelectAccounts()
            text("Business checking").assertIsOff()
            clickText("7 days")
            clickText("24 hours")
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
            api.addSecondAccount("Savings")
            emitChange()
            waitForText("Savings")
            text("Savings").assertIsOff()
            text("Allow access").assertIsNotEnabled()
            text("Business checking").assertIsOff().performClick()
            clickText("Savings")
            text("Savings").assertIsOn()
            clickBeforeNextFrame("Savings", "Allow access")
            compose.waitUntil(5_000) { gate.isEntered() }
            text("Saving…").assertIsNotEnabled()
            text("Cancel").assertIsNotEnabled()
            gate.open()
            assertEquals(
                SavedGrantPayload(
                    listOf(BANK_ACCOUNT),
                    BankingGrantDuration.VALUE_24H,
                    BANK_REASON,
                ),
                api.savedGrant(),
            )
            waitForText("Accounts with access: 1")
            assertTrue(api.continuation.inputs.isEmpty())
            waitForText("Continue")
            lastText("Continue").assertIsEnabled().assertIsDisplayed().performClick()
            compose.waitForIdle()
            waitForText("Follow-up sent")
            assertTrue(compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isEmpty())
            assertEquals(1, api.continuation.inputs.size)
        }

    private fun clickBeforeNextFrame(vararg labels: String) {
        val clicks = labels.map { label ->
            val node = text(label).assertIsDisplayed().assertIsEnabled().fetchSemanticsNode()
            checkNotNull(node.config[SemanticsActions.OnClick].action)
        }
        compose.runOnIdle { clicks.forEach { assertTrue(it()) } }
    }

    @Test
    fun changingAccessKeepsOnlyContinuouslyHealthyChoicesAcrossGrantChanges() =
        withBankingSession(granted = true, repair = true) { api, store ->
            val initial = api.status
            val connection = initial.connection!!
            val checking = connection.accounts.first()
            val savings = connection.accounts.last().copy(repairRequired = false)
            val grant = initial.grant!!.copy(accountIds = listOf(checking.id, savings.id))
            api.status = initial.copy(grant = grant)
            render(api, store)
            openManage()
            clickText("Change")
            text("Business checking").assertIsOn()
            clickText("7 days")
            clickText("1 hour")

            val repaired =
                bankingStatusFixture().connection!!.copy(accounts = listOf(checking, savings))
            pushStatus(api) { initial.copy(connection = repaired, grant = grant) }
            waitForText("Savings")
            text("Savings").assertIsOff().performClick()
            pushStatus(api) {
                initial.copy(connection = repaired.copy(accounts = listOf(savings)), grant = null)
            }
            compose.waitUntilDoesNotExist(hasText("Business checking"), 5_000)
            text("Savings").assertIsOn()

            pushStatus(api) { initial.copy(connection = repaired, grant = grant) }
            waitForText("Business checking")
            text("Business checking").assertIsOff()
            text("Savings").assertIsOn()
            clickText("Allow access")
            waitForText("Change")
            assertEquals(
                SavedGrantPayload(listOf(savings.id), BankingGrantDuration.VALUE_1H, BANK_REASON),
                api.savedGrant(),
            )
        }

    @Test
    fun revokeRequiresTheDestructiveConfirmationAndKeepsHealthyAccountsSeparate() =
        withBankingSession(granted = true, repair = true) { api, store ->
            render(api, store)
            waitForText("Manage")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Bank connection needs repair.", useUnmergedTree = true)
                .assertTextColor(colors.error)
            clickText("Manage")
            text("Other Bank").assertIsDisplayed()
            clickText("Change")
            text("Business checking").assertIsOn()
            clickText("Revoke")
            compose.waitForIdle()
            text("Revoke banking access?").assertIsDisplayed()
            assertTrue(api.requests.none { it.path?.endsWith("/revoke") == true })
            clickLast("Revoke")
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Revoke").fetchSemanticsNodes().isEmpty() &&
                    text("Allow access").isDisplayed()
            }
            assertEquals(BankingGrantStatus.REVOKED, api.status.grant?.status)
            text("Business checking").assertIsDisplayed().assertIsOff()
            text("Allow access").assertIsNotEnabled()
            assertMissing("Savings")

            pushStatus(api) {
                val repaired =
                    it.connection!!.accounts.map { account ->
                        account.copy(repairRequired = false)
                    }
                it.copy(connection = bankingStatusFixture().connection!!.copy(accounts = repaired))
            }
            waitForText("Savings")
            text("Savings").assertIsOff().performClick()
            clickText("Allow access")
            waitForText("Change")
            assertEquals(listOf(BANK_REPAIR_ACCOUNT), api.savedGrant().accountIds)
            assertTrue(api.continuation.inputs.isEmpty())
        }

    @Test
    fun loadFailureRecoversWithoutManualRetryAndDisabledBankingBecomesUnavailable() =
        withBankingSession { api, store ->
            api.readStatus = 400
            render(api, store)
            waitForText("Couldn’t load banking access.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Couldn’t load banking access.", useUnmergedTree = true)
                .assertTextColor(colors.onSurfaceVariant)
            assertMissing("Try again")
            reopenActivity { api.readStatus = 403 }
            waitForText("Action unavailable")
            compose.onNodeWithTag("conversation_unavailable_action_card").assertIsDisplayed()
        }

    @Test
    fun cardAndSheetShowAccountCountAndExpiryOnlyForTheRequestedPurpose() =
        withBankingSession(granted = true) { api, store ->
            api.status =
                api.status.copy(grant = api.status.grant!!.copy(purpose = "Review tax records"))
            val activeCount = hasText("Accounts with access: 1")
            val expires = hasText("Expires ", substring = true)
            render(api, store)
            waitForText("Select accounts")
            compose.onNode(activeCount).assertDoesNotExist()
            compose.onNode(expires).assertDoesNotExist()
            clickText("Select accounts")
            text("Allow access").assertIsNotEnabled()
            text("Business checking").assertIsOff().performClick()
            compose.onNode(activeCount and inSheet).assertDoesNotExist()
            compose.onNode(expires and inSheet).assertDoesNotExist()

            clickText("Allow access")
            waitForSheetText("Continue")
            val polite =
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            compose.onNode(activeCount and inSheet).assertIsDisplayed().assert(polite)
            compose.onNode(expires and inSheet).assertIsDisplayed().assert(polite)
            clickText("Cancel")
            compose.onNode(activeCount).assertIsDisplayed().assert(polite)
            compose.onNode(expires).assertIsDisplayed().assert(polite)
        }

    @Test
    fun transcriptRejectionSettlesFailedSendInCardAndOpenSheet() =
        withBankingSession(granted = true) { api, store ->
            api.continuation.failWithUnavailable()
            render(api, store)
            waitForText("Continue")
            clickText("Continue")
            waitForText("Couldn’t send the follow-up.")
            text("Continue").assertIsEnabled()
            assertMissing("Check status")
            clickText("Manage")
            waitForText("Revoke")
            compose.runOnIdle {
                api.continuation.record(
                    bankingRequest.threadId,
                    defaultKey.clientEventId,
                    FollowupDelivery.Rejected,
                )
            }
            waitForTextCount("Follow-up rejected", 2)
            assertMissing("Check status", "Continue")
            text("Revoke").assertIsEnabled()
            assertEquals(1, api.continuation.attempts.get())
            assertTrue(api.requests.all { it.method == "GET" })
        }

    @Test
    fun failedFollowupDoesNotMaskWriteFailureOrGrantExpiry() =
        withBankingSession(granted = true) { api, store ->
            api.continuation.failWithUnavailable()
            render(api, store)
            waitForText("Continue")
            clickText("Continue")
            waitForText("Couldn’t send the follow-up.")
            clickText("Manage")
            waitForText("Revoke")

            api.mutationStatus = 400
            confirmRevoke()
            waitForTextCount("Couldn’t revoke banking access. Try again.", 2)
            assertMissing("Couldn’t send the follow-up.", "Allow access")
            text("Change").assertIsDisplayed()

            lastText("Continue").assertIsEnabled().performClick()
            waitForTextCount("Couldn’t send the follow-up.", 2)
            assertMissing("Check status")

            expireGrant(api)
            waitForTextCount("Access expired", 2)
            assertMissing("Couldn’t send the follow-up.")

            api.mutationStatus = 200
            text("Business checking").assertIsOff().performClick()
            clickText("Allow access")
            waitForTextCount("Continue", 2)
            assertMissing("Couldn’t send the follow-up.", "Access expired")

            api.continuation.failWith = null
            lastText("Continue").assertIsEnabled().performClick()
            waitForTextCount("Follow-up sent", 2)
            assertMissing("Continue")
        }

    @Test
    fun disablingBankingClosesOpenReviewSheetWithoutReopeningOnRecovery() =
        withBankingSession { api, store ->
            render(api, store)
            openSelectAccounts()
            waitForText("Allow access")
            api.mutationStatus = 403
            clickText("Business checking")
            clickText("Allow access")
            waitForText("Action unavailable")
            assertMissing("Allow access")
            reopenActivity { api.readStatus = 200 }
            waitForText("Select accounts")
            assertMissing("Allow access")
        }

    @Test
    fun savedSelectionClearsStaleDraftAndReturnsToSummary() = withBankingSession { api, store ->
        api.addSecondAccount("Second checking")
        render(api, store)
        openSelectAccounts()
        text("Second checking").assertIsOff().performClick()
        text("Second checking").assertIsOn()
        clickBeforeNextFrame("Second checking", "Business checking")
        text("Business checking").assertIsOn()
        text("Second checking").assertIsOff()
        clickBeforeNextFrame("Business checking", "Allow access")
        text("Allow access").assertIsNotEnabled()
        text("Business checking").assertIsOff().performClick()
        clickText("Allow access")
        waitForText("Accounts with access: 1")
        assertEquals(listOf(BANK_ACCOUNT), api.savedGrant().accountIds)
        pushStatus(api) {
            it.copy(
                grant = it.grant!!.copy(accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT)),
            )
        }
        waitForText("Accounts with access: 2")
        clickText("Change")
        text("Second checking").assertIsOn().performClick()
        text("Second checking").assertIsOff()
        clickText("Allow access")
        waitForTextCount("Continue", 2)
        lastText("Accounts with access: 1").assertIsDisplayed()
        assertMissing("Allow access", "Check status")
        text("Change").assertIsDisplayed()
    }

    @Test
    fun failedChangePreservesSelectionDraftUntilConfirmedSave() =
        withBankingSession(granted = true) { api, store ->
            api.addSecondAccount("Second checking")
            render(api, store)
            openManage()
            clickText("Change")
            text("Second checking").assertIsOff().performClick()
            text("Second checking").assertIsOn()
            api.mutationStatus = 400
            val allowAccess = text("Allow access")
            allowAccess.performClick()
            val failureInSheet = sheetText("Couldn’t update access. Your selection is kept.")
            // The error can appear while the status read still keeps the save action busy.
            compose.waitUntil("the error and retry action are visible in the sheet", 5_000) {
                failureInSheet.isDisplayed() && allowAccess.isDisplayed()
            }
            allowAccess.assertIsEnabled()
            text("Second checking").assertIsOn()
            api.mutationStatus = 200
            allowAccess.performClick()
            waitForTextCount("Accounts with access: 2", 2)
            allowAccess.assertDoesNotExist()
            text("Change").assertIsDisplayed()
        }

    @Test
    fun settledSummarySheetUsesCloseUntilEditingRestoresCancel() =
        withBankingSession(granted = true) { api, store ->
            render(api, store)
            waitForText("Continue")
            clickText("Continue")
            waitForText("Follow-up sent")
            assertMissing("Select accounts")
            clickText("Manage")
            waitForSheetText("Change")
            sheetText("Close").assertIsDisplayed()
            sheetText("Cancel").assertDoesNotExist()

            sheetText("Change").performClick()
            sheetText("Allow access").assertIsDisplayed()
            sheetText("Cancel").assertIsDisplayed()
            sheetText("Close").assertDoesNotExist()
            sheetText("Cancel").performClick()
            waitForTextCount("Allow access", 0)
        }

    @Test
    fun revokeShowsProgressAndInlineContinueRetainsKeyboardFocus() = withTouchModeDisabled {
        compose.activityRule.scenario.recreate()
        withHeldWriteSession(granted = true) { api, store, gate ->
            render(api, store)
            openManage()
            val sheetRevoke = hasText("Revoke") and inSheet
            requestFocus(sheetRevoke)
            compose.onNode(sheetRevoke).performClick()
            clickLast("Revoke")
            gate.awaitEnteredBlocking()
            waitForSheetText("Revoking banking access…")
            compose
                .onNode(sheetButton("Revoking banking access…"))
                .assertIsNotEnabled()
                .assertIsFocused()
        }

        compose.activityRule.scenario.recreate()
        val sendEntered = CompletableDeferred<Unit>()
        val sendRelease = CompletableDeferred<Unit>()
        withBankingSession(granted = true) { api, store ->
            api.continuation.onSend = {
                sendEntered.complete(Unit)
                sendRelease.await()
            }
            try {
                render(api, store)
                waitForText("Continue")
                requestFocus("Continue")
                clickText("Continue")
                compose.waitUntil(5_000) { sendEntered.isCompleted }
                waitForText("Sending…")
                text("Sending…").assertIsNotEnabled().assertIsFocused()
            } finally {
                sendRelease.complete(Unit)
            }
        }
    }

    @Test
    fun sheetRepairAndConnectIsolatePendingFocusAndProgress() = withTouchModeDisabled {
        val repairOnlyStatus =
            bankingStatusFixture(repair = true).let { base ->
                val connection = checkNotNull(base.connection)
                base.copy(
                    connection =
                        connection.copy(
                            accounts = connection.accounts.filter { it.repairRequired },
                        ),
                )
            }
        val repairButton = sheetButton("Repair")
        val connectButton = sheetButton("Connect bank")
        val connectingButton = sheetButton("Starting bank connection…")

        fun verifyPendingSheetAction(
            trigger: SemanticsMatcher,
            other: SemanticsMatcher,
            pendingWait: SemanticsMatcher,
            pendingFocused: SemanticsMatcher,
            singleStatusScope: SemanticsMatcher? = null,
        ) {
            compose.activityRule.scenario.recreate()
            withHeldWriteSession { api, store, gate ->
                api.status = repairOnlyStatus
                render(api, store)
                openSelectAccounts()
                assertIsolatesPendingFocus(
                    gate,
                    trigger,
                    other,
                    pendingWait,
                    pendingFocused,
                    singleStatusScope,
                )
            }
        }

        verifyPendingSheetAction(
            trigger = repairButton,
            other = connectButton,
            pendingWait = hasText("Starting bank connection…") and inSheet,
            pendingFocused = repairButton,
        )
        verifyPendingSheetAction(
            trigger = connectButton,
            other = repairButton,
            pendingWait = connectingButton,
            pendingFocused = connectingButton,
            singleStatusScope = inSheet,
        )
    }
}
