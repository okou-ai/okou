package ai.okou.android.chat

import ai.okou.android.*
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.*
import androidx.lifecycle.compose.*
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
class BankingAccountRefreshTest : BankingActionCardFixture() {
    @Test
    fun liveAccountReorderingKeepsKeyboardFocusWithTheAccountIdentity() =
        withTouchMode(false) {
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
    fun continueAndRevokeAreDisabledWhileTheOpenReviewChecksForRevocation() =
        withHeldSession(granted = true) { api, store, gate ->
            render(api, store)
            openManage()
            text("Continue").assertIsEnabled()
            api.beforeRead = gate::hold
            pushStatus(api) {
                it.copy(grant = it.grant!!.copy(status = BankingGrantStatus.REVOKED))
            }
            compose.waitUntil(5_000) { gate.isEntered() }
            text("Continue").assertIsNotEnabled()
            text("Revoke access").assertIsNotEnabled()
            text("Change").assertIsEnabled()
            gate.open()
            waitForSheetText("Allow selected accounts")
            waitForCard("Select accounts to allow")
            text("Business checking").assertIsOff()
            assertMissing("Continue", "Revoke access")
            assertEquals(0, api.continuation.attempts.get())
        }

    @Test
    fun replacingAccessDisablesTheOpenConfirmationAndRequiresAFreshDecision() =
        withHeldSession(granted = true) { api, store, gate ->
            api.addSecondAccount("Savings")
            render(api, store)
            openManage()
            clickAndWait("Revoke access", "Revoke banking access?")
            api.beforeRead = gate::hold
            pushStatus(api) {
                it.copy(
                    grant =
                        it.grant!!.copy(
                            accountIds = listOf(BANK_REPAIR_ACCOUNT),
                            purpose = "Review savings",
                        ),
                )
            }
            compose.waitUntil(5_000) { gate.isEntered() }
            compose.onAllNodes(hasText("Revoke access") and isNotEnabled()).assertCountEquals(2)
            text("Cancel").assertIsEnabled()
            gate.open()
            waitForSheetText("Allow selected accounts")
            text("Revoke banking access?").assertDoesNotExist()
            assertEquals(BankingGrantStatus.ACTIVE, api.status.grant?.status)
            text("Revoke access").assertIsEnabled().performClick()
            text("Revoke banking access?").assertIsDisplayed()
            assertTrue(api.requests.none { it.method == "POST" })
        }

    @Test
    fun failedVerificationKeepsConfirmationDisabledUntilAccessIsVerifiedAgain() =
        withBankingSession(granted = true) { api, store ->
            render(api, store)
            openManage()
            clickAndWait("Revoke access", "Revoke banking access?")
            api.readStatus = 400
            emitChange()
            waitForSheetText("Couldn’t load banking access.")
            compose.onAllNodes(hasText("Revoke access") and isNotEnabled()).assertCountEquals(2)

            api.readStatus = 200
            emitChange()
            compose.waitUntilNodeCount(hasText("Revoke access") and isEnabled(), 2, 5_000)
            assertTrue(api.requests.none { it.method == "POST" })
            clickLast("Revoke access")
            waitForSheetText("Allow selected accounts")
            assertEquals(BankingGrantStatus.REVOKED, api.status.grant?.status)
            assertEquals(1, api.requests.count { it.method == "POST" })
        }

    @Test
    fun openAccountReviewReturnsToSelectionWhenTheGrantExpiresElsewhere() =
        withBankingSession(granted = true) { api, store ->
            render(api, store)
            openManage()
            text("Revoke access").assertIsDisplayed().performClick()
            text("Revoke banking access?").assertIsDisplayed()
            expireGrant(api)
            waitForText("Access expired")
            text("Revoke banking access?").assertDoesNotExist()
            pushStatus(api) { it.copy(session = bankingStatusFixture(pending = true).session) }
            waitForText("Waiting for bank connection to finish…")
            pushStatus(api) { it.copy(session = null) }
            waitForText("Access expired")
            text("Allow selected accounts").assertIsNotEnabled()
            text("Business checking").assertIsOff().performClick()
            clickAndWait("Allow selected accounts", "Accounts with access: 1")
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
                            .copy(expiresAt = (instant + lifetime).toString()),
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
            text("Allow selected accounts").assertIsNotEnabled()
            text("Savings").assertIsOff().performClick()
            clickAndWait("Allow selected accounts", "Change")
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
            text("Revoke access").assertIsDisplayed().performClick()
            text("Revoke banking access?").assertIsDisplayed()
            // Recreate the sheet host against the same ViewModelStore.
            compose.runOnIdle { showOverlay.value = false }
            compose.waitForIdle()
            text("Revoke banking access?").assertDoesNotExist()
            compose.runOnIdle { showOverlay.value = true }
            compose.waitForIdle()
            text("Revoke banking access?").assertIsDisplayed()
            clickLast("Revoke access")
            waitForText("Allow selected accounts")
            assertTrue(api.requests.any { it.path == "/api/banking/workspace/grant/revoke" })
        }

    @Test
    fun connectBankIsolatesPendingFocusAndSwapToTriggeringCard() = compose.withKeyboardInput {
        withHeldWriteSession(connected = false) { api, store, gate ->
            val key1 = BankingCardKey.forCard(bankingRequest, "message-1", bankingUrl)
            val key2 = BankingCardKey.forCard(bankingRequest, "message-2", bankingUrl)
            renderModel(api, store) { model ->
                Column {
                    val modifier = Modifier.testTag("banking-card-1")
                    BankingActionCard(key1, bankingRequest, model, modifier)
                    BankingActionCard(
                        key2,
                        bankingRequest,
                        model,
                        Modifier.testTag("banking-card-2"),
                    )
                }
            }
            // The caller's tag is outermost, so it names the card.
            val card1 = hasTestTag("banking-card-1")
            val card2 = hasTestTag("banking-card-2")
            val connecting = hasText("Starting bank connection…", substring = true)
            compose.waitUntilAtLeastOneExists(
                card2 and hasText("Connect bank account", substring = true),
                5_000,
            )
            compose.onNode(card1).performClick()
            val connect = sheetButton("Connect bank account")
            compose.waitUntilAtLeastOneExists(connect, 5_000)
            requestFocus(connect)
            compose.onNode(connect).performClick()
            gate.awaitEnteredBlocking()
            val pending = connecting and hasClickAction() and inSheet
            compose.waitUntilAtLeastOneExists(pending, 5_000)
            compose.onNode(pending).assertIsNotEnabled().assertIsFocused()
            assertEquals(1, compose.onAllNodes(connecting and inSheet).fetchSemanticsNodes().size)
            compose.onNode(card1 and connecting).assertExists()
            compose.onNode(card2 and connecting).assertDoesNotExist()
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
    ): Unit =
        BankingTestServer().use { api ->
            api.status = bankingStatusFixture(connected, granted, repair)
            val store = ViewModelStore()
            try {
                block(api, store)
            } finally {
                compose.runOnUiThread { store.clear() }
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
        timeoutSeconds: Long = 5,
        block: (BankingTestServer, ViewModelStore, BankingTestGate) -> Unit,
    ) =
        withHeldSession(connected, granted, timeoutSeconds = timeoutSeconds) { api, store, gate ->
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
    ): Unit =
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
                        if (!card.workspace.disabled && editor != null)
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
                if (showCard()) BankingActionCard(defaultKey, bankingRequest, model)
            }
        }

    internal fun text(label: String) = compose.onNodeWithText(label)

    internal fun clickAndWait(label: String, expected: String) {
        clickText(label)
        waitForText(expected)
    }

    internal fun clickText(label: String) = text(label).performClick()

    internal fun sheetText(label: String) = compose.onNode(hasText(label) and inSheet)

    internal fun sheetButton(label: String) = hasText(label) and hasClickAction() and inSheet

    internal fun waitForSheetText(label: String) =
        compose.waitUntilAtLeastOneExists(hasText(label) and inSheet, 5_000)

    internal fun lastText(label: String) = compose.onAllNodesWithText(label).onLast()

    internal fun clickLast(label: String) = lastText(label).performClick()

    internal fun nextStartedActivity(): Intent? = shadowOf(compose.activity).nextStartedActivity

    internal fun openManage() = openCard("Accounts with access")

    internal fun openSelectAccounts() = openCard("Select accounts to allow")

    internal fun confirmRevoke() {
        clickText("Revoke access")
        clickLast("Revoke access")
    }

    internal fun reopenActivity(beforeResume: () -> Unit) {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        beforeResume()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    internal fun waitForText(text: String) = compose.waitUntilAtLeastOneExists(hasText(text), 5_000)

    internal fun emitChange() = compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }

    internal fun pushStatus(
        api: BankingTestServer,
        update: (BankingWorkspaceSnapshot) -> BankingWorkspaceSnapshot,
    ) {
        api.status = update(api.status)
        emitChange()
    }

    internal fun expireGrant(api: BankingTestServer) =
        pushStatus(api) { it.copy(grant = it.grant!!.copy(status = BankingGrantStatus.EXPIRED)) }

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
            val actual =
                compose
                    .onAllNodes(hasText("Starting bank connection…") and singleStatusScope)
                    .fetchSemanticsNodes()
                    .size
            assertEquals(1, actual)
        }
        compose.onNode(other).assertIsNotEnabled().assert(isNotFocusable())
    }

    internal fun cardText(text: String): SemanticsMatcher =
        hasTestTag("banking-action-card") and hasText(text, substring = true)

    internal fun waitForCard(text: String) =
        compose.waitUntilAtLeastOneExists(cardText(text) and isEnabled(), 5_000)

    /** Opens the card once its status line says [status]. */
    internal fun openCard(status: String) {
        waitForCard(status)
        compose.onNode(cardText(status)).performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("conversation_approval_sheet"), 5_000)
    }

    internal fun closeSheet() {
        compose.onNode(hasContentDescription("Close") and inSheet).performClick()
        compose.waitUntilDoesNotExist(hasTestTag("conversation_approval_sheet"), 5_000)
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
            openCard("Connect bank account")
            clickText("Connect bank account")
            waitForText("Waiting for bank connection to finish…")
            text("Connect bank account").assertIsEnabled()
            assertMissing("Select accounts to allow")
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
            text("Connect bank account").assertIsEnabled()
            assertNull(nextStartedActivity())
            api.readStatus = 200
            api.connectUrl = "https://credential@connect.finicity.com/fixture"
            clickAndWait("Connect bank account", "Couldn’t start bank connection. Try again.")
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
            text("Banking access").assertIsDisplayed()
            compose.onNode(cardText(BANK_REASON)).assertIsDisplayed().assertHasNoClickAction()
            gate.open()
            waitForCard("Select accounts to allow")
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
            text("Allow selected accounts").assertIsNotEnabled()
            text("Business checking").assertIsOff().performClick()
            clickText("Savings")
            text("Savings").assertIsOn()
            clickBeforeNextFrame("Savings", "Allow selected accounts")
            compose.waitUntil(5_000) { gate.isEntered() }
            text("Saving…").assertIsNotEnabled()
            compose.onNode(hasContentDescription("Close") and inSheet).assertIsNotEnabled()
            gate.open()
            val expected =
                SavedGrantPayload(
                    listOf(BANK_ACCOUNT),
                    BankingGrantDuration.VALUE_24H,
                    BANK_REASON,
                )
            assertEquals(expected, api.savedGrant())
            waitForText("Accounts with access: 1")
            assertTrue(api.continuation.inputs.isEmpty())
            waitForText("Continue")
            text("Continue").assertIsEnabled().assertIsDisplayed().performClick()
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
            openCard("Bank connection needs repair.")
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
            clickAndWait("Allow selected accounts", "Change")
            val expected =
                SavedGrantPayload(listOf(savings.id), BankingGrantDuration.VALUE_1H, BANK_REASON)
            assertEquals(expected, api.savedGrant())
        }

    @Test
    fun revokeRequiresTheDestructiveConfirmationAndKeepsHealthyAccountsSeparate() =
        withBankingSession(granted = true, repair = true) { api, store ->
            render(api, store)
            openCard("Bank connection needs repair.")
            text("Other Bank").assertIsDisplayed()
            clickText("Change")
            text("Business checking").assertIsOn()
            clickText("Revoke access")
            compose.waitForIdle()
            text("Revoke banking access?").assertIsDisplayed()
            assertTrue(api.requests.none { it.path?.endsWith("/revoke") == true })
            clickLast("Revoke access")
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Revoke access").fetchSemanticsNodes().isEmpty() &&
                    text("Allow selected accounts").isDisplayed()
            }
            assertEquals(BankingGrantStatus.REVOKED, api.status.grant?.status)
            text("Business checking").assertIsDisplayed().assertIsOff()
            text("Allow selected accounts").assertIsNotEnabled()
            assertMissing("Savings")
            pushStatus(api) {
                val repaired =
                    it.connection!!.accounts.map { account -> account.copy(repairRequired = false) }
                it.copy(connection = bankingStatusFixture().connection!!.copy(accounts = repaired))
            }
            waitForText("Savings")
            text("Savings").assertIsOff().performClick()
            clickAndWait("Allow selected accounts", "Change")
            assertEquals(listOf(BANK_REPAIR_ACCOUNT), api.savedGrant().accountIds)
            assertTrue(api.continuation.inputs.isEmpty())
        }

    @Test
    fun loadFailureRecoversWithoutManualRetryAndDisabledBankingBecomesUnavailable() =
        withBankingSession { api, store ->
            api.readStatus = 400
            render(api, store)
            openCard("Couldn’t load banking access.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Couldn’t load banking access.", useUnmergedTree = true)
                .assertTextColor(colors.onSurfaceVariant)
            assertMissing("Try again")
            clickText("Done")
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
            openSelectAccounts()
            compose.onNode(cardText("Accounts with access")).assertDoesNotExist()
            text("Allow selected accounts").assertIsNotEnabled()
            text("Business checking").assertIsOff().performClick()
            compose.onNode(activeCount and inSheet).assertDoesNotExist()
            compose.onNode(expires and inSheet).assertDoesNotExist()
            clickText("Allow selected accounts")
            waitForSheetText("Continue")
            val polite =
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            compose.onNode(activeCount and inSheet).assertIsDisplayed().assert(polite)
            compose.onNode(expires and inSheet).assertIsDisplayed().assert(polite)
            closeSheet()
            compose.onNode(cardText("Accounts with access: 1")).assertIsDisplayed().assert(polite)
        }

    @Test
    fun transcriptRejectionSettlesFailedSendInCardAndOpenSheet() =
        withBankingSession(granted = true) { api, store ->
            api.continuation.failWithUnavailable()
            render(api, store)
            openManage()
            clickAndWait("Continue", "Couldn’t send the follow-up.")
            text("Continue").assertIsEnabled()
            assertMissing("Check status")
            text("Revoke access").assertIsEnabled()
            compose.runOnIdle {
                api.continuation.record(
                    bankingRequest.threadId,
                    defaultKey.clientEventId,
                    FollowupDelivery.Rejected,
                )
            }
            waitForText("Follow-up rejected")
            waitForCard("Follow-up rejected")
            assertMissing("Check status", "Continue")
            text("Revoke access").assertIsEnabled()
            assertEquals(1, api.continuation.attempts.get())
            assertTrue(api.requests.all { it.method == "GET" })
        }

    @Test
    fun failedFollowupDoesNotMaskWriteFailureOrGrantExpiry() =
        withBankingSession(granted = true) { api, store ->
            api.continuation.failWithUnavailable()
            render(api, store)
            openManage()
            clickText("Continue")
            waitForText("Couldn’t send the follow-up.")
            api.mutationStatus = 400
            confirmRevoke()
            waitForText("Couldn’t revoke banking access. Try again.")
            assertMissing("Couldn’t send the follow-up.", "Allow selected accounts")
            text("Change").assertIsDisplayed()
            text("Continue").assertIsEnabled().performClick()
            waitForText("Couldn’t send the follow-up.")
            assertMissing("Check status")
            expireGrant(api)
            waitForText("Access expired")
            waitForCard("Access expired")
            assertMissing("Couldn’t send the follow-up.")
            api.mutationStatus = 200
            text("Business checking").assertIsOff().performClick()
            clickText("Allow selected accounts")
            waitForText("Continue")
            assertMissing("Couldn’t send the follow-up.", "Access expired")
            api.continuation.failWith = null
            text("Continue").assertIsEnabled().performClick()
            waitForText("Follow-up sent")
            waitForCard("Follow-up sent")
            assertMissing("Continue")
        }

    @Test
    fun disablingBankingClosesOpenReviewSheetWithoutReopeningOnRecovery() =
        withBankingSession { api, store ->
            render(api, store)
            openSelectAccounts()
            waitForText("Allow selected accounts")
            api.mutationStatus = 403
            clickText("Business checking")
            clickAndWait("Allow selected accounts", "Action unavailable")
            assertMissing("Allow selected accounts")
            reopenActivity { api.readStatus = 200 }
            waitForCard("Select accounts to allow")
            assertMissing("Allow selected accounts")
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
        clickBeforeNextFrame("Business checking", "Allow selected accounts")
        text("Allow selected accounts").assertIsNotEnabled()
        text("Business checking").assertIsOff().performClick()
        clickAndWait("Allow selected accounts", "Accounts with access: 1")
        assertEquals(listOf(BANK_ACCOUNT), api.savedGrant().accountIds)
        pushStatus(api) {
            it.copy(grant = it.grant!!.copy(accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT)))
        }
        waitForText("Accounts with access: 2")
        clickText("Change")
        text("Second checking").assertIsOn().performClick()
        text("Second checking").assertIsOff()
        clickText("Allow selected accounts")
        waitForText("Continue")
        text("Accounts with access: 1").assertIsDisplayed()
        assertMissing("Allow selected accounts", "Check status")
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
            val allowAccess = text("Allow selected accounts")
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
            waitForText("Accounts with access: 2")
            waitForCard("Accounts with access: 2")
            allowAccess.assertDoesNotExist()
            text("Change").assertIsDisplayed()
        }

    @Test
    fun sheetRepairAndConnectIsolatePendingFocusAndProgress() =
        withTouchMode(false) {
            val repairOnlyStatus =
                bankingStatusFixture(repair = true).let { base ->
                    val connection = checkNotNull(base.connection)
                    val newAccounts = connection.accounts.filter { it.repairRequired }
                    base.copy(connection = connection.copy(accounts = newAccounts))
                }
            val repairButton = sheetButton("Repair")
            val connectButton = sheetButton("Connect bank account")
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
                    openCard("Bank connection needs repair.")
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

    @Test
    fun sentFollowupKeepsTheAccessReviewAndCountsOnlyHealthyGrantedAccounts() =
        withBankingSession(granted = true, repair = true) { api, store ->
            api.status =
                api.status.copy(
                    grant =
                        api.status.grant!!.copy(
                            accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT),
                            expiresAt = "not-an-iso-instant",
                        ),
                )
            render(api, store)
            openCard("Bank connection needs repair.")
            text("Accounts with access: 1").assertIsDisplayed()
            clickText("Continue")
            waitForText("Follow-up sent")
            text("Change").assertIsDisplayed()
            assertMissing("Continue")
            closeSheet()
            waitForCard("Follow-up sent")
        }

    @Test
    fun settledReviewOffersNoContinueUntilAccessIsChanged() =
        withBankingSession(granted = true) { api, store ->
            render(api, store)
            openManage()
            clickText("Continue")
            waitForText("Follow-up sent")
            assertMissing("Continue", "Allow selected accounts")
            clickText("Change")
            text("Allow selected accounts").assertIsDisplayed()
            closeSheet()
            assertMissing("Allow selected accounts")
            compose.onNode(cardText("Follow-up sent")).assertIsDisplayed()
        }

    @Test
    fun revokeShowsProgressAndContinueRetainsKeyboardFocus() =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            withHeldWriteSession(granted = true) { api, store, gate ->
                render(api, store)
                openManage()
                val sheetRevoke = sheetButton("Revoke access")
                requestFocus(sheetRevoke)
                compose.onNode(sheetRevoke).performClick()
                clickLast("Revoke access")
                gate.awaitEnteredBlocking()
                waitForSheetText("Revoking banking access…")
                compose
                    .onNode(sheetButton("Revoking banking access…"))
                    .assertIsNotEnabled()
                    .assertIsFocused()
            }
            compose.activityRule.scenario.recreate()
            val send = SuspendGate()
            withBankingSession(granted = true) { api, store ->
                api.continuation.onSend = { send.hold() }
                completeOnExit(send.release) {
                    render(api, store)
                    openManage()
                    requestFocus("Continue")
                    clickText("Continue")
                    compose.waitUntil(5_000) { send.started.isCompleted }
                    waitForText("Sending…")
                    text("Sending…").assertIsNotEnabled().assertIsFocused()
                }
            }
        }
}
