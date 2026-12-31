package ai.okou.android.chat

import ai.okou.android.*
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.*
import androidx.lifecycle.compose.*
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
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
    fun revocationDuringChangeRequiresAFreshSelectionBeforeSaving() =
        withHeldSession(granted = true) { api, store, gate ->
            render(api, store)
            openManage()
            clickText("Change")
            val account = text("Business checking")
            val allow = text("Allow selected accounts")
            account.assertIsOn()
            allow.assertIsEnabled()

            api.beforeRead = gate::hold
            pushStatus(api) {
                it.copy(grant = it.grant!!.copy(status = BankingGrantStatus.REVOKED))
            }
            compose.waitUntil(5_000) { gate.isEntered() }
            allow.assertIsNotEnabled()
            gate.open()
            waitForCard("Select accounts to allow")
            account.assertIsOff()
            allow.assertIsNotEnabled()

            account.performClick()
            allow.assertIsEnabled().performClick()
            waitForSheetText("Continue")
            assertEquals(listOf(BANK_ACCOUNT), api.savedGrant().accountIds)
            assertEquals(0, api.continuation.attempts.get())
        }

    @Test
    fun refreshPreservesDeselectionAndExpiryKeepsADeliberateRecheck() =
        withBankingSession(granted = true) { api, store ->
            render(api, store)
            openManage()
            clickText("Change")
            val account = text("Business checking")
            account.assertIsOn().performClick()
            api.addSecondAccount("Savings")
            emitChange()
            waitForSheetText("Savings")
            account.assertIsOff()
            text("Savings").assertIsOff()
            text("Allow selected accounts").assertIsNotEnabled()

            account.performClick()
            expireGrant(api)
            waitForSheetText("Access expired")
            account.assertIsOn()
            text("Allow selected accounts").assertIsEnabled().performClick()
            waitForSheetText("Continue")
            assertEquals(listOf(BANK_ACCOUNT), api.savedGrant().accountIds)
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
